/*
 * Copyright (C) 2024-2026 francitoshi@gmail.com
 * SPDX-License-Identifier: GPL-3.0-or-later
 * See LICENSE file in the project root for full license text.
 */
package io.github.francitoshi.nut.base.commons.concurrent.actor;

import io.github.francitoshi.nut.base.commons.lang.Saturated;
import java.util.Collection;
import java.util.Collections;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Abstract base for all actor flavors ({@link SynchronousActor},
 * {@link AsyncActor}).
 * <p>
 * Provides common lifecycle state, exception handling, and the
 * {@link Linkable} / {@link ActorLifecycle} contract.
 *
 * <p>
 * <strong>Tried and rejected (2026-12): per-actor dedicated always-running
 * virtual workers.</strong> An experimental package (removed since) replaced
 * the shared pool with permanent/rush workers of {@link AsyncActor} by a
 * private mailbox channel per actor with dedicated virtual workers, ramped
 * lazily (one worker per message, an atomic counter compared against the
 * configured thread count) and never returned to any pool. Benchmarked
 * against this implementation on Java 25 virtual threads (single-worker,
 * cores-parallel, 10-actor forwarding chain, 1000-actor spawn lifecycle and
 * sleep-10ms input/output scenarios, medians of 5), it showed no substantial
 * improvement that would justify the switch: the single-worker hot path
 * measured ~15–19% <em>slower</em>, the concurrent-drain and spawn-lifecycle
 * scenarios were a tie, forwarding chains measured ~13–22% faster, and
 * wait-heavy workloads reached the same workers/sleep ceiling in both
 * designs; with platform threads the always-running workers were ~2x slower
 * on chains. The shared-pool design therefore stays; the experiment is kept
 * in the git history for reference.
 *
 * @param <M> the type of messages this actor processes
 */
public abstract class Actor<M> implements Consumer<M>, Linkable
{
    private static final Logger LOG = Logger.getLogger(Actor.class.getName());

    // All lifecycle / scheduling decisions are made under this lock. It is a
    // ReentrantLock rather than a monitor so that a virtual thread can park in
    // the waits below without pinning its carrier thread (JDK 21+).
    protected final ReentrantLock lock = new ReentrantLock();

    /**
     * Signalled on every lifecycle state change this lock guards: an actor
     * becoming idle, shutting down or terminating. Every waiter below awaits
     * on it and every state change signals all.
     */
    protected final Condition condition = lock.newCondition();

    /** {@code true} once the internal channel has been closed. */
    protected volatile boolean closed;

    /** {@code true} after {@link #terminate()} has run. */
    protected boolean terminated;

    protected volatile Exception ex;
    private volatile Consumer<Exception> onException = EXCEPTION;

    protected final ActorHub actorHub;

    // -----------------------------------------------------------------
    // Constructor
    // -----------------------------------------------------------------

    protected Actor(ActorHub actorHub)
    {
        this.actorHub = actorHub != null ? actorHub : ActorHub.SYNCHRONOUS;
    }

    // -----------------------------------------------------------------
    // Static factory
    // -----------------------------------------------------------------

    /**
     * Creates the appropriate actor flavor for the requested thread count and
     * hub configuration, wiring the given callbacks into its message handling.
     * <p>
     * Selects {@link SynchronousActor} when {@code threads == 0}, the hub is
     * {@code null}, or the hub is synchronous; the async flavor
     * {@link AsyncActor} (one permanent worker plus temporary rush workers)
     * when {@code threads >= 1}.
     * <p>
     * The returned actor is a concrete flavor whose {@link #receive} delegates
     * to {@code onMessage}, {@link #terminate} to {@code onTerminate} (when
     * not {@code null}), and {@link #setOnException} to {@code onException} (when
     * not {@code null}).
     *
     * @param <M>       the message type
     * @param hub       the ActorHub, or {@code null} for synchronous
     * @param threads   the requested thread count
     * @param queueSize the channel queue capacity (0 = rendezvous)
     * @param onMessage the action to perform for each message; must not be
     *                  {@code null}
     * @param onTerminate the action to perform once after the channel is
     *                  closed and drained, or {@code null} for no-op
     * @param onException the action to perform when an unhandled exception
     *                  escapes from receive, or {@code null} for no-op
     * @return a new actor of the selected flavor
     * @throws IllegalArgumentException if {@code threads} or {@code queueSize}
     *                  are negative
     */
    public static <M> Actor<M> create(ActorHub hub, int threads, int queueSize, Consumer<M> onMessage, Runnable onTerminate, Consumer<Exception> onException)
    {
        Objects.requireNonNull(onMessage, "onMessage must not be null");
        if (threads < 0)
        {
            throw new IllegalArgumentException("threads must not be negative");
        }
        if (queueSize < 0)
        {
            throw new IllegalArgumentException("queueSize must not be negative");
        }
        Actor<M> actor;
        if (threads == 0 || hub == null || hub.isSynchronous())
        {
            actor = new SynchronousActor<M>(hub)
            {
                @Override
                protected void receive(M m)
                {
                    onMessage.accept(m);
                }

                @Override
                protected void terminate()
                {
                    if (onTerminate != null)
                    {
                        onTerminate.run();
                    }
                }
            };
        }
        else
        {
            actor = new AsyncActor<M>(hub, threads, queueSize)
            {
                @Override
                protected void receive(M m)
                {
                    onMessage.accept(m);
                }

                @Override
                protected void terminate()
                {
                    if (onTerminate != null)
                    {
                        onTerminate.run();
                    }
                }
            };
        }
        if (onException != null)
        {
            actor.setOnException(onException);
        }
        return actor;
    }

    // -----------------------------------------------------------------
    // Configuration
    // -----------------------------------------------------------------

    public Exception getException()
    {
        return ex;
    }

    public Actor<M> setOnException(Consumer<Exception> onException)
    {
        this.onException = onException;
        return this;
    }

    public ActorHub getActorHub()
    {
        return actorHub;
    }

    // -----------------------------------------------------------------
    // Message API
    // -----------------------------------------------------------------

    /**
     * Sends a message to this actor for processing.
     * <p>
     * The contract is wait-for-room, delivery-or-throw: the call blocks until
     * the actor's mailbox has room and then the message is queued and will
     * be processed — the wait always terminates, because the actor's
     * permanent worker keeps draining (see
     * {@code doc/actor-rules.txt} R2). The wait is <strong>not abortable
     * by interruption</strong>: the thread's interrupt is consumed and the
     * call keeps waiting. A thrown exception means the message was
     * <em>not</em> delivered and the caller may retry without risking a
     * duplicate — typically an {@link IllegalStateException} when the actor
     * or its channel is closed, or the underlying failure that prevented the
     * actor from running the message at all (e.g. its executor refused to
     * start the worker). The failure is always recorded first
     * ({@link #getException()}, {@link #handleException}).
     *
     * @param message the message to deliver
     * @throws IllegalStateException if the actor or its channel is closed
     */
    @Override
    public abstract void accept(M message);

    /**
     * Called once for each message delivered to this actor.
     */
    protected abstract void receive(M m);

    /**
     * Called once after the channel is closed and drained.
     */
    protected void terminate()
    {
    }

    /**
     * Called when an unhandled exception escapes from receive.
     */
    static private Consumer<Exception> EXCEPTION = (ex) ->
    {
        LOG.log(Level.WARNING, "captured exception", ex);
    };

    // -----------------------------------------------------------------
    // Internal helpers
    // -----------------------------------------------------------------

    protected void handleException(Exception ex)
    {
        onException.accept(ex);
        this.ex = ex;
    }

    protected void countProcessed()
    {
        actorHub.processedCount().increment();
    }

    // -----------------------------------------------------------------
    // Pub/Sub
    // -----------------------------------------------------------------

    @SuppressWarnings("unchecked")
    public Actor<M> sub(String topic)
    {
        this.actorHub.sub(topic, this, (ex)-> {});
        return this;
    }

    // -----------------------------------------------------------------
    // Idle / lifecycle
    // -----------------------------------------------------------------

    public int getPendingCount()
    {
        return 0;
    }

    public boolean isIdle()
    {
        return true;
    }

    @Override
    public Actor<M> waitForIdle()
    {
        return this;
    }

    @Override
    public Actor<M> shutdown()
    {
        return shutdown(false);
    }

    @Override
    public abstract Actor<M> shutdown(boolean onlyWhenEmpty);

    @Override
    public void close()
    {
        close(false);
    }

    public void close(boolean onlyWhenEmpty)
    {
        shutdown(onlyWhenEmpty);
        awaitTermination(Integer.MAX_VALUE);
    }

    public boolean awaitTermination(int millis)
    {
        long deadline = Saturated.saturatedAdd(System.nanoTime(), TimeUnit.MILLISECONDS.toNanos(millis));
        return awaitTerminationUntilNanos(deadline);
    }

    @Override
    public Actor<M> awaitTermination()
    {
        awaitTermination(Integer.MAX_VALUE);
        return this;
    }

    @Override
    public boolean awaitTerminationUntilNanos(long untilNanos)
    {
        lock.lock();
        try
        {
            while (!terminated)
            {
                long remaining = untilNanos - System.nanoTime();
                if (remaining <= 0)
                {
                    return false;
                }
                try
                {
                    condition.await(remaining, TimeUnit.NANOSECONDS);
                }
                catch (InterruptedException ex)
                {
                    // Ignored by contract.
                }
            }
            return true;
        }
        finally
        {
            lock.unlock();
        }
    }

    /**
     * Returns the number of worker threads this actor needs from the pool
     * (used by {@link ActorHub} for pool sizing). Synchronous actors report 0.
     */
    int threadDemand()
    {
        return 0;
    }

    @Override
    public Collection<Consumer<?>> getLinkedTargets()
    {
        return Collections.emptyList();
    }

    @Override
    public boolean isShutdown()
    {
        return closed;
    }

    @Override
    public boolean isTerminated()
    {
        return terminated;
    }
}
