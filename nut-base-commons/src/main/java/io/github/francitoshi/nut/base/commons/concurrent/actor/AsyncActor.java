/*
 * Copyright (C) 2026 francitoshi@gmail.com
 * SPDX-License-Identifier: GPL-3.0-or-later
 * See LICENSE file in the project root for full license text.
 */
package io.github.francitoshi.nut.base.commons.concurrent.actor;

import io.github.francitoshi.nut.base.commons.concurrent.atomic.AtomicCounterPair;
import io.github.francitoshi.nut.base.commons.concurrent.channel.Channel;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Async actor flavor: one permanent worker that parks on the channel and
 * drains every message it receives, plus temporary "rush" workers that are
 * started on demand (up to the configured thread count) and return to the
 * pool once the channel is drained. With {@code threads == 1} the actor is
 * fully sequenced; with {@code threads >= 2} up to that many messages are
 * processed concurrently. This is the single async flavor of the package:
 * the former {@code SingleActor} / {@code MultiActor} split was removed
 * because the two flavors were literally identical apart from the thread
 * count they passed to this constructor.
 * <p>
 * Thread demand: {@code threads}.
 * <p>
 * Instantiate it as an anonymous or named subclass and implement
 * {@link #receive(Object)} (and optionally {@link #terminate()}), e.g.:
 * <pre>{@code
 * Actor<String> a = new AsyncActor<String>(hub, 4, 0)
 * {
 *     @Override
 *     protected void receive(String m)
 *     {
 *         ...
 *     }
 * };
 * }</pre>
 *
 * @param <M> the message type
 */
public abstract class AsyncActor<M> extends Actor<M>
{
    private static final Logger LOG = Logger.getLogger(AsyncActor.class.getName());

    protected final Channel<M> channel;
    protected final int threads;
    protected final Semaphore workerSlots;

    /**
     * Messages queued in the channel (first) and messages currently being
     * processed (second), packed into a single word so that moving a message
     * from "queued" to "processing" and detecting that both reached zero are
     * single, race-free atomic operations.
     * <p>
     * A single-worker actor ({@code threads == 1}) does not use this pair:
     * with no concurrent processing there is no queued/processing distinction
     * to keep, so one plain {@link AtomicLong} counts the accepted messages
     * not yet finished, and the per-message cost drops from three atomic
     * read-modify-writes (producer increment, worker move, worker decrement)
     * to two (producer increment, worker decrement) — measured at roughly
     * +15% throughput on an empty {@code receive} workload.
     */
    protected final AtomicCounterPair counters = new AtomicCounterPair();

    /**
     * Pending message count of the single-worker fast path; unused when
     * {@link #singleWorker} is {@code false}.
     */
    private final AtomicLong pending = new AtomicLong();

    /** {@code true} when {@code threads == 1}: {@link #pending} replaces the pair. */
    private final boolean singleWorker;

    /**
     * The hub's shared processed-message counter, hoisted into a final field:
     * it is incremented once per message, so the per-message lookup
     * {@code actorHub.processedCount()} (a virtual dispatch through the hub)
     * would be measurable on the drain hot path.
     */
    private final LongAdder processed;

    protected final AtomicInteger activeWorkers = new AtomicInteger();
    /**
     * Volatile so the {@code accept()} hot path can check it without acquiring
     * {@code lock}: it is only ever written while holding {@code lock}, and a
     * stale read (either direction) is harmless — the slow path under the lock
     * re-checks it and a worker that just exited re-arms it there.
     */
    protected volatile boolean permanentWorkerStarted;
    /**
     * Volatile for the same reason: the zero-crossing epilogue of the drain
     * loops checks it without acquiring {@code lock}, so the common case (no
     * deferred shutdown pending) costs one read instead of a lock round trip.
     * A stale {@code false} can only delay the self-close until the next
     * zero-crossing; the hub's cascading close is the backstop either way.
     */
    protected volatile boolean shutdownWhenEmpty;

    /**
     * Registered {@link #waitForIdle()} parkers. The zero-crossing epilogue
     * reads it without the lock: if it is zero, nobody is waiting for idle
     * and the whole lock-plus-{@code signalAll()} round trip is skipped. The
     * count is only ever changed while holding {@code lock}, and the
     * waiter's idleness re-check and park also happen under that lock, so a
     * zero-crossing that follows a park always observes a count above zero
     * and a wake-up cannot be lost; a stale read can only cause one
     * redundant signal.
     */
    private final AtomicInteger idleWaiters = new AtomicInteger();

    /**
     * Slice between drain passes in {@link #workerDone(boolean)} while a
     * message is still in transit (its producer holds a counter entry but the
     * channel does not hold the message yet). A non-blocking pass cannot see
     * such messages, so the previous hot poll loop burned a core for as long
     * as the producer stayed descheduled; this tiny timed slice parks the
     * worker instead, which costs nothing when nothing arrives in time and
     * keeps the message latency bounded well below a scheduling quantum.
     */
    private static final long IN_TRANSIT_SLICE_MILLIS = 2;

    public AsyncActor(ActorHub actorHub, int threads, int queueSize)
    {
        this(actorHub, threads, queueSize, false);
    }

    /**
     * Full constructor for subclasses.
     * <p>
     * The single-worker fast path ({@code threads == 1}) counts pending
     * messages on one plain {@link AtomicLong} instead of the
     * {@link #counters} pair. A subclass that manages the pair by itself
     * (counting accepted/pushed/forwarded on it directly, like
     * {@link BatchActor.BatchDrainer} does) must pass {@code true} so the
     * inherited machinery keeps using the pair: its own bookkeeping and the
     * actor's would otherwise fight over the same word.
     *
     * @param actorHub     the hub the workers run on
     * @param threads      the worker count
     * @param queueSize    the mailbox capacity (0 = rendezvous)
     * @param managesCountersExternally {@code true} when the subclass keeps
     *        its own bookkeeping on {@link #counters} and needs the pair even
     *        though it is single-threaded
     */
    protected AsyncActor(ActorHub actorHub, int threads, int queueSize, boolean managesCountersExternally)
    {
        super(actorHub);
        this.threads = threads;
        if (queueSize == 0)
        {
            this.channel = Channel.unbuffered();
        }
        else
        {
            this.channel = Channel.buffered(queueSize);
        }
        // R8: an interruption raised anywhere in the mailbox machinery —
        // a producer's put or a worker's get — is routed to the hub's
        // interruption listener with the caught interruption and this actor.
        this.channel.setInterruptedExceptionListener(ex -> actorHub.handleException(ex));
        this.workerSlots = new Semaphore(threads);
        this.singleWorker = threads == 1 && !managesCountersExternally;
        this.processed = actorHub.processedCount();
        this.actorHub.registerActor(this);
    }

    @Override
    int threadDemand()
    {
        return threads;
    }

    // -----------------------------------------------------------------
    // Pending-count bookkeeping
    // -----------------------------------------------------------------

    /**
     * Counts one accepted message: the producer's entry in the pending
     * count. On the single-worker fast path this is the whole story — the
     * same counter is decremented once the message is processed.
     */
    private void pendingIncrement()
    {
        if (singleWorker)
        {
            pending.incrementAndGet();
        }
        else
        {
            counters.incrementFirst();
        }
    }

    /** Undoes a producer's entry whose message was never queued. */
    private void pendingDecrement()
    {
        if (singleWorker)
        {
            pending.decrementAndGet();
        }
        else
        {
            counters.decrementFirst();
        }
    }

    /**
     * The pending messages not yet picked up by a worker: the whole counter
     * on the single-worker fast path, the first counter of the pair
     * otherwise.
     */
    private int pendingFirst()
    {
        return singleWorker ? (int) pending.get() : counters.getFirst();
    }

    /**
     * Marks a taken message as being processed. A no-op on the single-worker
     * fast path: the single counter is decremented once the message is done,
     * so there is no second counter to move it into.
     */
    private void moveToProcessing()
    {
        if (!singleWorker)
        {
            counters.addFirstToSecond(1);
        }
    }

    /**
     * Marks the message as finished and reports the zero crossing: the exact
     * primitive that wakes {@link #waitForIdle()} waiters as soon as the last
     * in-flight message completes.
     */
    private boolean finishProcessing()
    {
        return singleWorker
                ? pending.getAndDecrement() == 1L
                : counters.decrementSecondAndAllZero();
    }

    // -----------------------------------------------------------------
    // accept
    // -----------------------------------------------------------------

    @Override
    public void accept(M message)
    {
        if (closed)
        {
            throw new IllegalStateException("closed");
        }
        // The permanent worker is started before the message is accounted
        // for, so a failure here cannot strand it: nothing was delivered yet,
        // and the failure propagates to the caller (the message would
        // otherwise be silently dropped while the caller believes it was
        // accepted).
        try
        {
            initPermanentWorker();
        }
        catch (RuntimeException ex)
        {
            handleException(ex);
            throw ex;
        }
        pendingIncrement();
        boolean queued = false;
        try
        {
            // R1: accept() waits for mailbox room permanently. The blocking
            // put yields false when the writer's thread is interrupted (the
            // request is marked and routed to the hub's onException, R8) and
            // the retry loop keeps waiting — the wait is not abortable by
            // interruption. A put aborted by a close throws
            // IllegalStateException, which is recorded and surfaced below.
            while (!queued)
            {
                try
                {
                    queued = channel.put(message);
                }
                catch (IllegalStateException ex)
                {
                    // Not delivered: the actor or its channel was closed
                    // concurrently. The failure is recorded and surfaced to
                    // the caller instead of letting it believe the message
                    // was accepted.
                    handleException(ex);
                    throw ex;
                }
            }
        }
        finally
        {
            if (!queued)
            {
                pendingDecrement();
            }
        }

        if (threads > 1)
        {
            // The rush-worker start does not take the actor lock: the
            // semaphore already bounds the total worker count at `threads`,
            // and every other field touched here is either atomic
            // (activeWorkers, workerSlots) or written under the lock
            // elsewhere. Producers therefore never serialise against
            // workerDone()/notifyIdle() on the message path.
            //
            // The start is also lazy: `threads` is a ceiling, not a
            // guarantee. The permanent worker is the safety net that always
            // processes messages, so an extra worker is only worth its pool
            // hand-off when work is actually backing up: `first > 1` means
            // at least one queued message besides ours. When the permanent
            // worker keeps up with the arrival rate, no rush worker is ever
            // started — which also avoids the double wake-up of the eager
            // design (channel put wakes the permanent worker, execute()
            // wakes a rush worker, one of the two wake-ups is wasted on a
            // worker that finds the channel already drained). A spurious
            // or missed start is harmless: a spurious one drains and exits,
            // a missed one only delays a message until the permanent worker
            // or a later rush takes it.
            if (pendingFirst() > 1 && workerSlots.tryAcquire())
            {
                try
                {
                    startWorker();
                }
                catch (Exception ex)
                {
                    workerSlots.release();
                    // The message is safely queued: the permanent worker
                    // drains it. A failing rush start must NOT surface as a
                    // failed accept — the caller would believe the message
                    // was rejected and a retry would deliver it twice — and
                    // it is not an actor error either: the lazy rush start is
                    // opportunistic by design (see above), so recording it in
                    // getException() would overwrite a real receive failure
                    // and a SEVERE log would spam under saturation. A FINE
                    // trace keeps it diagnosable without any default cost.
                    LOG.log(Level.FINE, "rush worker start failed; the permanent worker drains the channel", ex);
                }
            }
        }
    }

    // -----------------------------------------------------------------
    // Worker management
    // -----------------------------------------------------------------

    protected void startWorker()
    {
        activeWorkers.incrementAndGet();
        try
        {
            ActorHub h = actorHub;
            if (h != null)
            {
                // R1: the producer never processes. The rush worker is
                // admitted off the caller — offered to a polling pool worker
                // first, then submitted guarded — and if the pool cannot
                // admit it at all, the refusal hook undoes the bookkeeping
                // and the queued message simply waits for the permanent
                // worker (R2: the rush is opportunistic, the permanent
                // worker is the guarantee).
                h.tryExecuteOffCaller(this::workerLoop, () ->
                {
                    activeWorkers.decrementAndGet();
                    workerSlots.release();
                    LOG.log(Level.FINE, "rush worker not admitted; the permanent worker drains the channel");
                });
            }
            else
            {
                activeWorkers.decrementAndGet();
                workerSlots.release();
            }
        }
        catch (Exception ex)
        {
            activeWorkers.decrementAndGet();
            workerSlots.release();
            throw ex;
        }
    }

    protected void initPermanentWorker()
    {
        // Fast path: the permanent worker is already running. The volatile
        // read replaces what used to be a lock acquisition per message; the
        // slow path below re-checks the same condition under the lock, so a
        // racy stale read can only cost one redundant slow-path entry.
        if (permanentWorkerStarted)
        {
            return;
        }
        lock.lock();
        try
        {
            if (permanentWorkerStarted || closed || terminated)
            {
                return;
            }
            permanentWorkerStarted = true;
            if (!workerSlots.tryAcquire())
            {
                permanentWorkerStarted = false;
                return;
            }
            activeWorkers.incrementAndGet();
        }
        finally
        {
            lock.unlock();
        }
        try
        {
            // The permanent worker lives as long as this actor: run it outside
            // the hub's idle tracking so waitForIdle()/isIdle() do not consider
            // an idle actor to be busy forever.
            actorHub.executeUntracked(this::permanentLoop);
        }
        catch (Exception ex)
        {
            lock.lock();
            try
            {
                permanentWorkerStarted = false;
                activeWorkers.decrementAndGet();
                workerSlots.release();
            }
            finally
            {
                lock.unlock();
            }
            throw ex;
        }
    }

    /**
     * Rush worker loop: drain once, then return.
     */
    protected void workerLoop()
    {
        try
        {
            drain(0);
        }
        finally
        {
            workerDone(false);
        }
    }

    /**
     * The permanent worker loop: drains the channel, blocking between
     * messages so a live reader is always parked for (possibly rendezvous)
     * channels, and hands back to {@link #workerDone(boolean)} afterwards.
     * The worker stays parked between messages instead of yielding its
     * thread back to the pool, so the Actor always has a reader ready.
     */
    protected void permanentLoop()
    {
        try
        {
            drainWhileRegistered();
        }
        finally
        {
            workerDone(true);
        }
    }

    // -----------------------------------------------------------------
    // Drain
    // -----------------------------------------------------------------

    protected void drain(long timeoutMillis)
    {
        M m;
        while ((m = channel.get(timeoutMillis, TimeUnit.MILLISECONDS)) != null)
        {
            moveToProcessing();
            processed.increment();
            try
            {
                receive(m);
            }
            catch (Exception ex)
            {
                handleException(ex);
            }
            finally
            {
                boolean allZero = finishProcessing();
                if (allZero)
                {
                    notifyIdle();
                }
            }
        }
    }

    /**
     * The permanent worker drain: reads messages in a loop that blocks
     * indefinitely between messages, so it stays parked as a take-ready reader
     * of (possibly rendezvous) channels for as long as the Actor is registered.
     * Only {@link #closeNow()} (which closes the channel) ends the loop: yielding
     * the thread back to the pool after an idle window is what let a
     * SynchronousQueue hand-off strand, because the just-respawned permanent
     * worker could time out before the matching {@code put} arrived and no other
     * reader would ever come. The permanent worker therefore never abandons the
     * channel between messages; the thread it holds is accounted for by the
     * pool sizing (one core thread per registered non-synchronous Actor).
     */
    protected void drainWhileRegistered()
    {
        while (true)
        {
            M m = channel.get();
            if (m == null)
            {
                // null means closed-and-drained (end of the permanent loop)
                // or a reader interruption (the channel is left open): the
                // interruption is already routed to the hub's onException —
                // the worker keeps draining, no message is stranded.
                if (channel.isClosed())
                {
                    return;
                }
                continue;
            }
            moveToProcessing();
            processed.increment();
            try
            {
                receive(m);
            }
            catch (Exception ex)
            {
                handleException(ex);
            }
            finally
            {
                boolean allZero = finishProcessing();
                if (allZero)
                {
                    if (idleEpilogue())
                    {
                        return;
                    }
                }
            }
        }
    }

    /**
     * Wakes {@link #waitForIdle()} waiters as soon as this actor becomes
     * idle, without waiting for the permanent worker to exit its idle window.
     * Idle notification is on demand: when nobody is waiting the whole
     * lock-plus-signal round trip is skipped (see {@link #idleWaiters}).
     */
    private void notifyIdle()
    {
        if (idleWaiters.get() != 0)
        {
            lock.lock();
            try
            {
                condition.signalAll();
            }
            finally
            {
                lock.unlock();
            }
        }
    }

    /**
     * Shared zero-crossing epilogue of the drain loops: wakes registered
     * idle waiters and honours a pending deferred ({@code onlyWhenEmpty})
     * shutdown by closing the actor now. The whole lock-plus-signal work is
     * skipped when nobody is waiting and no shutdown is pending — the common
     * case on a busy message path. Everything happens under {@code lock}
     * exactly as before, so the observable behaviour is unchanged.
     *
     * @return {@code true} when the actor closed and the caller must leave
     *         its drain loop
     */
    protected boolean idleEpilogue()
    {
        if (shutdownWhenEmpty || idleWaiters.get() != 0)
        {
            lock.lock();
            try
            {
                if (idleWaiters.get() != 0)
                {
                    condition.signalAll();
                }
                if (shutdownWhenEmpty)
                {
                    closeNow();
                    return true;
                }
            }
            finally
            {
                lock.unlock();
            }
        }
        return false;
    }

    // -----------------------------------------------------------------
    // Worker done
    // -----------------------------------------------------------------

    protected void workerDone(boolean permanent)
    {
        while (true)
        {
            while (pendingFirst() > 0)
            {
                drain(0);
                if (pendingFirst() > 0)
                {
                    // Messages still in transit: a producer already holds its
                    // counter entry but has not reached the channel yet (or
                    // its rendezvous put is waiting for this short window to
                    // hand the value over). The previous non-blocking pass
                    // could not see such a message, so re-polling it in a
                    // tight loop burned CPU for as long as the producer
                    // stayed slow (preemption, scheduling, GC pause). A tiny
                    // timed hand-off parks the worker instead of spinning,
                    // which costs nothing when nothing arrives.
                    drain(IN_TRANSIT_SLICE_MILLIS);
                }
            }

            // A close() that raced this drain already ran closeNow(): the
            // actor's closed flag is set and the branch below terminates the
            // workers in order, so no worker can strand here.

            boolean close = false;
            lock.lock();
            try
            {
                if (pendingFirst() > 0)
                {
                    continue;
                }
                boolean last = activeWorkers.decrementAndGet() == 0;
                if (closed)
                {
                    if (last)
                    {
                        doTerminate();
                    }
                    workerSlots.release();
                    condition.signalAll();
                    return;
                }
                if (shutdownWhenEmpty)
                {
                    close = true;
                }
                else
                {
                    if (permanent)
                    {
                        permanentWorkerStarted = false;
                    }
                    workerSlots.release();
                    condition.signalAll();
                    return;
                }
            }
            finally
            {
                lock.unlock();
            }

            if (close)
            {
                closeNow();
                if (permanent)
                {
                    permanentWorkerStarted = false;
                }
                lock.lock();
                try
                {
                    workerSlots.release();
                    condition.signalAll();
                }
                finally
                {
                    lock.unlock();
                }
                return;
            }
        }
    }

    // -----------------------------------------------------------------
    // Close / terminate
    // -----------------------------------------------------------------

    protected void closeNow()
    {
        closed = true;
        channel.close();
        if (activeWorkers.get() == 0)
        {
            drain(0);
            doTerminate();
        }
    }

    protected void doTerminate()
    {
        lock.lock();
        try
        {
            if (terminated)
            {
                return;
            }
            terminated = true;
            unregisterFromActorHub();
            try
            {
                terminate();
            }
            catch (Exception ex)
            {
                handleException(ex);
            }
            condition.signalAll();
        }
        finally
        {
            lock.unlock();
        }
    }

    private void unregisterFromActorHub()
    {
        actorHub.unregisterActor(this);
    }

    // -----------------------------------------------------------------
    // Idle / lifecycle
    // -----------------------------------------------------------------

    @Override
    public int getPendingCount()
    {
        // the pair reports queued (first) plus one entry per live worker; the
        // single-worker counter already includes the message being processed,
        // so only the workers beyond the first are added
        return singleWorker
                ? pendingFirst() + Math.max(activeWorkers.get() - 1, 0)
                : counters.getFirst() + activeWorkers.get();
    }

    @Override
    public boolean isIdle()
    {
        return singleWorker ? pending.get() == 0L : counters.isZero();
    }

    @Override
    public Actor<M> waitForIdle()
    {
        lock.lock();
        try
        {
            // Register as an idle waiter before checking: the zero-crossing
            // epilogue skips its wake-up entirely when this count is zero.
            idleWaiters.incrementAndGet();
            try
            {
                while (!isIdle())
                {
                    try
                    {
                        condition.await();
                    }
                    catch (InterruptedException ex)
                    {
                        // Ignored by contract.
                    }
                }
            }
            finally
            {
                idleWaiters.decrementAndGet();
            }
        }
        finally
        {
            lock.unlock();
        }
        return this;
    }

    @Override
    public Actor<M> shutdown(boolean onlyWhenEmpty)
    {
        lock.lock();
        try
        {
            if (!closed && !terminated)
            {
                if (onlyWhenEmpty)
                {
                    if (isIdle())
                    {
                        closeNow();
                    }
                    else
                    {
                        shutdownWhenEmpty = true;
                    }
                }
                else
                {
                    closeNow();
                }
            }
            condition.signalAll();
        }
        finally
        {
            lock.unlock();
        }
        return this;
    }
}
