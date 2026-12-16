/*
 * Copyright (C) 2026 francitoshi@gmail.com
 * SPDX-License-Identifier: GPL-3.0-or-later
 * See LICENSE file in the project root for full license text.
 */
package io.github.francitoshi.nut.base.commons.concurrent.actor;

import io.github.francitoshi.nut.base.commons.lang.Saturated;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * A pipeline stage that accumulates individual messages into a pending batch
 * and forwards the entire batch as a single {@code List<T>} message.
 * <p>
 * It is a {@link LinkableActor} whose worker is a single-threaded actor (like
 * an {@link AsyncActor} with {@code threads == 1}): a single thread owns the
 * read loop, and the read loop
 * is the one inherited from the async actor machinery, so it reuses the hub's
 * thread-demand semantics. The thread stays parked between batches, keeping a
 * ready reader on the channel at all times; a timed read only bounds the time
 * a partial batch is held before {@code maxWaitMillis} of inactivity expires.
 * No external scheduler or reordering buffer is needed, because a single
 * thread consumes messages in order.
 * <p>
 * The batch is forwarded when the accumulated count reaches {@code maxSize}
 * or when {@code maxWaitMillis} of inactivity expires, whichever comes first.
 * An explicit {@link #flush()} forces the current partial batch out.
 * <p>
 * The owning hub is never {@code null}: when constructed without a hub, this
 * stage creates (and later closes) its own single-thread hub, so the
 * single worker always has an executor to run on, whether the stage is
 * attached to a hub or used stand-alone.
 *
 * @param <T> the type of individual messages accumulated into batches
 */
public class BatchActor<T> extends LinkableActor<T, List<T>>
{
    private final int maxSize;
    private final long maxWaitMillis;
    private final long maxWaitNanos;
    private final List<T> pending = new ArrayList<>();
    private long batchStartNanos;
    private final ActorHub ownHub;
    private final boolean syncMode;

    /**
     * @param actorHub     the hub the worker runs on, or {@code null} to have
     *                     this stage create its own single-thread hub
     * @param threads      the requested thread count; {@code 0} selects the
     *                     synchronous flavor, any value {@code >= 1} selects a
     *                     single worker thread (unless the hub is synchronous,
     *                     in which case the stage stays synchronous)
     * @param queueSize    the internal queue capacity (0 = rendezvous)
     * @param maxSize      the batch size that triggers an immediate flush
     * @param maxWaitMillis the maximum time a partial batch is held before it
     *                     is flushed, in milliseconds; {@code 0} disables the
     *                     time-based flush
     */
    public BatchActor(ActorHub actorHub, int threads, int queueSize, int maxSize, long maxWaitMillis)
    {
        super(null);
        if (maxSize <= 0)
        {
            throw new IllegalArgumentException("maxSize must be > 0");
        }
        if (maxWaitMillis < 0)
        {
            throw new IllegalArgumentException("maxWaitMillis must not be negative");
        }
        this.maxSize = maxSize;
        this.maxWaitMillis = maxWaitMillis;
        this.maxWaitNanos = TimeUnit.MILLISECONDS.toNanos(maxWaitMillis);

        final boolean synchronous = threads == 0;
        // The owned hub's worker threads are daemon: if the user forgets to
        // close the stage, the parked permanent worker must never keep the
        // JVM alive on its own (an unclosed stage would otherwise hang the
        // process exit forever).
        this.ownHub = synchronous ? null : (actorHub != null ? null : new ActorHub(1, 2, ActorPool.DEFAULT_KEEP_ALIVE_MILLIS, ActorPool.DEFAULT_AVOID_TRACKER, true));
        final ActorHub hubToUse = this.ownHub != null ? this.ownHub : actorHub;
        this.syncMode = synchronous || hubToUse == null || hubToUse.isSynchronous();

        Runnable onTerminate = () ->
        {
            // The synchronous flavor has no read loop to flush on close, so
            // the terminate hook must emit the partial batch: no message can
            // be accepted any more, so this flush is complete and a shutdown
            // never abandons submitted work (the async BatchDrainer flushes
            // from its own read loop instead). In sync mode there is no owned
            // hub to shut down: ownHub is null whenever syncMode is true.
            List<T> batch;
            synchronized (pending)
            {
                batch = pending.isEmpty() ? null : drainLocked();
            }
            if (batch != null)
            {
                forward(batch);
            }
        };

        if (syncMode)
        {
            this.inner = Actor.create(hubToUse, 0, 0,
                    m -> BatchActor.this.accumulate(m), onTerminate, ex -> BatchActor.this.handleException(ex));
        }
        else
        {
            this.inner = new BatchDrainer(hubToUse, queueSize);
        }
    }

    public BatchActor(ActorHub actorHub, int maxSize, long maxWaitMillis)
    {
        this(actorHub, 1, 0, maxSize, maxWaitMillis);
    }

    public BatchActor(int maxSize, long maxWaitMillis)
    {
        this((ActorHub) null, 1, 0, maxSize, maxWaitMillis);
    }

    public int getMaxSize()
    {
        return maxSize;
    }

    public long getMaxWaitMillis()
    {
        return maxWaitMillis;
    }

    /**
     * Returns the number of messages currently accumulated in the pending
     * batch. Exposed solely for tests to inspect the stage in-flight.
     *
     * @return the current pending batch size
     */
    protected int pending()
    {
        synchronized (pending)
        {
            return pending.size();
        }
    }

    /**
     * Forces the current partial batch out immediately, regardless of how
     * many messages it holds and of {@code maxWaitMillis}. Safe to call from
     * any thread; the pending items are moved to the downstream stage.
     * <p>
     * In asynchronous mode the flush first quiesces: every message already
     * accepted (still queued in the internal channel, or in transit between
     * the worker's read and its push into the pending batch) is absorbed into
     * the batch, so a caller that stopped accepting can be sure that flush
     * emits everything it sent. The quiesce is bounded by a deadline so that
     * a stream that keeps accepting cannot block the flush forever.
     */
    public void flush()
    {
        if (!syncMode)
        {
            ((BatchDrainer) inner).quiesceAndFlush();
        }
        else
        {
            List<T> batch;
            synchronized (pending)
            {
                batch = pending.isEmpty() ? null : drainLocked();
            }
            if (batch != null)
            {
                forward(batch);
            }
        }
    }

    // -----------------------------------------------------------------
    // Lifecycle: the private hub is part of this stage
    // -----------------------------------------------------------------

    /**
     * {@inheritDoc}
     * <p>
     * When this stage owns a private hub, this also waits for that hub to
     * terminate. The hub is shut down by its own worker, so the wait happens
     * on the caller's thread and never inside the worker (which would wait for
     * itself).
     */
    @Override
    public boolean awaitTerminationUntilNanos(long untilNanos)
    {
        boolean innerTerminated = inner.awaitTerminationUntilNanos(untilNanos);
        if (ownHub == null)
        {
            return innerTerminated;
        }
        return awaitOwnHub(untilNanos) && innerTerminated;
    }

    @Override
    public boolean awaitTermination(int millis)
    {
        long untilNanos = Saturated.saturatedAdd(System.nanoTime(), TimeUnit.MILLISECONDS.toNanos(millis));
        return awaitTerminationUntilNanos(untilNanos);
    }

    @Override
    public BatchActor<T> awaitTermination()
    {
        awaitTermination(Integer.MAX_VALUE);
        return this;
    }

    @Override
    public void close()
    {
        shutdown();
        awaitTermination();
    }

    /**
     * Waits for the private hub within the given absolute deadline, splitting
     * the wait in chunks because {@link ActorHub#awaitTermination(int)} takes
     * an {@code int} while the deadline is expressed in nanoseconds.
     */
    private boolean awaitOwnHub(long untilNanos)
    {
        while (true)
        {
            long remaining = untilNanos - System.nanoTime();
            if (remaining <= 0)
            {
                return ownHub.isTerminated();
            }
            long millis = TimeUnit.NANOSECONDS.toMillis(remaining);
            int chunk = millis <= 0 ? 1 : (int) Math.min(Integer.MAX_VALUE, millis);
            if (ownHub.awaitTermination(chunk))
            {
                return true;
            }
        }
    }

    // -----------------------------------------------------------------
    // Shared accumulation state
    // -----------------------------------------------------------------

    /**
     * Copies and clears the pending batch; the caller must hold
     * {@code synchronized (pending)}.
     */
    private List<T> drainLocked()
    {
        List<T> batch = new ArrayList<>(pending);
        pending.clear();
        return batch;
    }

    /**
     * Synchronous-flavor accumulation: every {@link SynchronousActor#accept}
     * runs in the calling thread, so there is no read loop and no timer; the
     * batch is forwarded when it reaches {@code maxSize}, or when a new
     * message arrives after {@code maxWaitMillis} have passed since the batch
     * was started.
     */
    private void accumulate(T m)
    {
        List<T> stale = null;
        List<T> full = null;
        synchronized (pending)
        {
            if (pending.isEmpty())
            {
                batchStartNanos = System.nanoTime();
            }
            else if (maxWaitNanos > 0 && System.nanoTime() - batchStartNanos >= maxWaitNanos)
            {
                stale = drainLocked();
                batchStartNanos = System.nanoTime();
            }
            pending.add(m);
            if (pending.size() >= maxSize)
            {
                full = drainLocked();
            }
        }
        if (stale != null)
        {
            forward(stale);
        }
        if (full != null)
        {
            forward(full);
        }
    }

    // -----------------------------------------------------------------
    // Single-threaded batch drainer
    // -----------------------------------------------------------------

    private final class BatchDrainer extends AsyncActor<T>
    {
        /**
         * Park slice for a partial batch when the time-based flush is
         * disabled ({@code maxWaitMillis == 0}). Parking in bounded slices
         * keeps a reader ready for (possibly rendezvous) channels, bounds the
         * latency of a pending {@code shutdown(true)} request to one slice,
         * and costs one cheap locked flag check per slice (a park, not a
         * spin).
         */
        private static final long SHUTDOWN_SLICE_MILLIS = 50;

        BatchDrainer(ActorHub hub, int queueSize)
        {
            // the batch loop counts accepted/pushed/forwarded on the
            // inherited counters pair directly (push moves first→second,
            // flushPending decrements the second and detects the zero
            // crossing), so it needs the pair even though it is
            // single-threaded
            super(hub, 1, queueSize, true);
        }

        /**
         * The regular batch loop reads through {@link #push} (which manages the
         * counters itself), but base drain paths — e.g. {@link #closeNow()}
         * draining leftovers — still route through the standard receive, so it
         * accumulates into the pending batch too.
         */
        @Override
        protected void receive(T m)
        {
            accumulate(m);
        }

        @Override
        protected void terminate()
        {
            if (BatchActor.this.ownHub != null)
            {
                // This runs on a worker thread of ownHub: close(true) would wait
                // for this very thread and deadlock, leaking the hub forever.
                // Shut it down without blocking; awaitTermination()/close() on
                // the stage wait for it from the caller's thread instead.
                BatchActor.this.ownHub.shutdown();
            }
        }

        /**
         * The permanent worker reads messages and accumulates them until the
         * batch reaches {@code maxSize} items or {@code maxWaitMillis} have
         * elapsed since the first item of the batch, then flushes it and does
         * the same for the next batch. It blocks on the channel between batches,
         * so a ready reader is always parked; only the close of the channel ends
         * the loop.
         */
        @Override
        protected void permanentLoop()
        {
            try
            {
                drainBatches();
            }
            finally
            {
                workerDone(true);
            }
        }

        private void drainBatches()
        {
            while (true)
            {
                T m = channel.get();
                if (m == null)
                {
                    if (channel.isClosed())
                    {
                        flushPending();
                    }
                    return;
                }
                int batchSize = push(m);
                if (maxWaitNanos > 0)
                {
                    long deadline;
                    synchronized (pending)
                    {
                        deadline = Saturated.saturatedAdd(batchStartNanos, maxWaitNanos);
                    }
                    while (batchSize < maxSize)
                    {
                        long remaining = deadline - System.nanoTime();
                        if (remaining <= 0)
                        {
                            break;
                        }
                        m = channel.get(Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining) + 1), TimeUnit.MILLISECONDS);
                        if (m == null)
                        {
                            break;
                        }
                        batchSize = push(m);
                    }
                    flushPending();
                }
                else if (batchSize >= maxSize)
                {
                    flushPending();
                }
                else
                {
                    // Partial batch with the time-based flush disabled: the
                    // batch can only grow, and the only shutdownWhenEmpty
                    // readers (flushPending and workerDone) run when a batch
                    // is emitted or the channel closes. An indefinite park on
                    // the channel here would therefore never observe a
                    // pending shutdown(true) request: the partial batch holds
                    // its counter entries, isIdle() stays false, and
                    // awaitTermination()/close() would hang forever. Park in
                    // bounded slices and re-check the request after each
                    // empty read.
                    while (true)
                    {
                        m = channel.get(SHUTDOWN_SLICE_MILLIS, TimeUnit.MILLISECONDS);
                        if (m != null)
                        {
                            batchSize = push(m);
                            if (batchSize >= maxSize)
                            {
                                flushPending();
                                break;
                            }
                            continue;
                        }
                        if (channel.isClosed())
                        {
                            flushPending();
                            return;
                        }
                        boolean stop;
                        lock.lock();
                        try
                        {
                            stop = shutdownWhenEmpty;
                        }
                        finally
                        {
                            lock.unlock();
                        }
                        if (stop)
                        {
                            flushPending();
                            // The channel is closed from here on: the next
                            // outer get() drains any leftover buffered
                            // messages and then returns null, and the
                            // isClosed branch above emits and exits.
                            closeNow();
                            continue;
                        }
                    }
                }
            }
        }

        private int push(T m)
        {
            int size;
            synchronized (pending)
            {
                if (pending.isEmpty())
                {
                    batchStartNanos = System.nanoTime();
                }
                pending.add(m);
                size = pending.size();
            }
            counters.addFirstToSecond(1);
            countProcessed();
            return size;
        }

        /**
         * Park slice between quiesce passes in {@link #quiesceAndFlush()}:
         * the timed read parks the caller instead of spinning (the same
         * pattern as {@link #SHUTDOWN_SLICE_MILLIS}) and absorbs anything
         * that arrives during the slice.
         */
        private static final long FLUSH_SLICE_MILLIS = 2;

        /**
         * Public flush entry point: first absorbs every accepted message that
         * is still queued in the internal channel or in transit between the
         * worker's read and its push into the pending batch, then emits the
         * current batch.
         * <p>
         * {@code counters.first} counts messages accepted but not yet pushed
         * into the pending batch, so once it reaches zero no worker thread can
         * still add a message to the batch. The repeat loop guards against a
         * message accepted while we were polling the channel. The wait is
         * bounded by a deadline so a producer that keeps accepting cannot
         * block this flush forever.
         */
        private void quiesceAndFlush()
        {
            long deadline = Saturated.saturatedAdd(System.nanoTime(),
                    TimeUnit.MILLISECONDS.toNanos(1000L));
            while (true)
            {
                T m;
                while ((m = channel.get(0L, TimeUnit.NANOSECONDS)) != null)
                {
                    push(m);
                }
                if (counters.getFirst() == 0 || System.nanoTime() >= deadline)
                {
                    break;
                }
                // Messages still in transit (a producer holds its counter
                // entry but has not reached the channel yet): the timed read
                // parks the caller for a bounded slice instead of spinning,
                // and anything that arrives during the park is absorbed by
                // the drain below.
                m = channel.get(FLUSH_SLICE_MILLIS, TimeUnit.MILLISECONDS);
                while (m != null)
                {
                    push(m);
                    m = channel.get(0L, TimeUnit.NANOSECONDS);
                }
            }
            flushPending();
        }

        private void flushPending()
        {
            List<T> batch;
            synchronized (pending)
            {
                if (pending.isEmpty())
                {
                    return;
                }
                batch = drainLocked();
            }
            try
            {
                forward(batch);
            }
            catch (Exception ex)
            {
                // the stage survives a failing downstream: record the failure
                // like the receive path does; swallowing it silently would
                // strand the worker thread
                BatchActor.this.handleException(ex);
            }
            finally
            {
                // must always run: if the batch's in-flight counter entries are
                // ever skipped, counters never reach zero again and
                // waitForIdle()/shutdown(onlyWhenEmpty) hang forever
                for (int i = 0; i < batch.size(); i++)
                {
                    counters.decrementSecond();
                }
            }
            if (counters.isZero())
            {
                // Same zero-crossing epilogue as the plain drain loops:
                // skipped entirely when nobody waits for idle and no
                // deferred shutdown is pending.
                idleEpilogue();
            }
        }
    }

}