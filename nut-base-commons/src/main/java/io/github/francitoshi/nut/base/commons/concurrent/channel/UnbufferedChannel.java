/*
 * Copyright (C) 2026 francitoshi@gmail.com
 * SPDX-License-Identifier: GPL-3.0-or-later
 * See LICENSE file in the project root for full license text.
 */
package io.github.francitoshi.nut.base.commons.concurrent.channel;

import io.github.francitoshi.nut.base.commons.time.JavaTime;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.TimeUnit;

/**
 * Unbuffered (rendezvous) channel: {@code put} and {@code get} are
 * synchronized hand in hand, with no buffer. Direct hand-off between threads
 * (a {@link SynchronousQueue} under the hood) with a lock-free close: no
 * writer tracking, no writer interrupts and no monitor at all. The whole
 * engine is the queue plus the volatile {@code closed} flag of the
 * {@link Channel} base class.
 * <p>
 * <b>Reads.</b> {@link #get()} loops on {@code poll} with a short time slice:
 * a delivered value is returned, the internal {@code POISON} marker yields
 * {@code null} (close signal) and a slice expiry loops back, so the closed
 * flag is re-checked between slices. A reader therefore can never be left
 * parked after a close: either a {@code POISON} lands on it or its own slice
 * expires and it sees {@code closed}. When closed, {@code get} does a single
 * non-blocking {@code poll}: values still parked in the queue by in-flight
 * writers are drained (R14), and once nothing is parked it returns
 * {@code null}.
 * <p>
 * <b>Writes.</b> {@link #put(Object)} loops on {@code offer} with the same
 * time slice and re-checks the closed flag on every retry: after a close the
 * in-flight offer expires within one slice and the put throws
 * {@link IllegalStateException} (R13). The timed variant honors its overall
 * deadline, retrying in slices, and returns {@code false} on timeout (R6).
 * <p>
 * <b>Closing.</b> {@link #close()} marks the channel as closed and hands a
 * {@code POISON} to every reader parked in the queue, one offer per parked
 * reader, stopping at the first offer that finds nobody waiting. The close
 * never interrupts anybody and never waits, so it completes in bounded time
 * without locks. A reader that was not parked at that instant wakes on its
 * own slice expiry and sees the closed flag. The timed {@link #close(long,
 * TimeUnit)} performs the same bounded close; its timeout is unused and the
 * declared {@code InterruptedException} is kept for signature parity but is
 * never thrown.
 * <p>
 * <b>Relaxed drain invariant.</b> A value whose writer was parked in an offer
 * when the close happened is either drained by a post-close reader (the put
 * then returns {@code true}: the value did reach a consumer) or dies with its
 * writer, whose put throws once the offer slice expires. Nothing is
 * guaranteed about <em>when</em> the in-flight writers finish, and a
 * post-close read may still deliver one of their values; a value is never
 * delivered twice and never silently dropped.
 * <p>
 * A writer's or a reader's own interruption aborts its operation (put yields
 * {@code false}, get yields {@code null}) and leaves the channel open: the
 * request is marked and routed to the interruption listener.
 *
 * @param <E> the element type
 */
public final class UnbufferedChannel<E> extends Channel<E>
{
    private static final Object POISON = new Object();

    /**
     * Time slice of the {@code put} offer loop and the {@code get} poll loop.
     * It bounds how long an operation keeps waiting between closed-flag
     * checks: a put notices a close (and throws) within one slice, and a
     * reader missed by the close POISON wakes on its own slice. Delivery
     * latency is unaffected: a parked {@code offer}/{@code poll} is matched
     * the instant the counterpart arrives.
     */
    private static final long SLICE_NANOS = TimeUnit.MILLISECONDS.toNanos(100);

    private final SynchronousQueue<Object> rendez = new SynchronousQueue<>();

    @Override
    public boolean put(E value)
    {
        Objects.requireNonNull(value, "value must not be null");
        // offer() with a timeout in a loop: each retry re-checks the closed
        // flag, so a put never waits behind a close for more than one slice
        for (;;)
        {
            if (closed)
            {
                throw new IllegalStateException("closed");
            }
            try
            {
                if (rendez.offer(value, SLICE_NANOS, TimeUnit.NANOSECONDS))
                {
                    return true;
                }
            }
            catch (InterruptedException ex)
            {
                if (closed)
                {
                    // closed while the interrupted offer was in flight: the
                    // channel is closed for the producer, so the put fails
                    // loudly instead of passing itself off as a mere
                    // interruption
                    throw new IllegalStateException("closed");
                }
                // A writer's own interruption aborts the hand-off without
                // delivering the value: mark the request, route it to the
                // interruption listener and return false. The channel is
                // left open.
                handleInterruptedException(ex);
                return false;
            }
        }
    }

    @Override
    public boolean put(E value, long timeout, TimeUnit unit)
    {
        Objects.requireNonNull(value, "value must not be null");
        // a non-positive timeout is a pure non-blocking attempt: no deadline
        // math (the JavaTime.untilNanoTime wrap is kept for t > 0: the
        // SynchronousQueue overflows huge timeout values on its own)
        if (timeout <= 0L)
        {
            if (closed)
            {
                throw new IllegalStateException("closed");
            }
            return rendez.offer(value);
        }
        long deadline = JavaTime.untilNanoTime(timeout, unit);
        // the overall deadline rules the put: each retry offers for at most
        // one slice, so a close is noticed between slices even when the
        // caller asked for minutes
        for (;;)
        {
            if (closed)
            {
                throw new IllegalStateException("closed");
            }
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0L)
            {
                return false;
            }
            try
            {
                if (rendez.offer(value, Math.min(remaining, SLICE_NANOS), TimeUnit.NANOSECONDS))
                {
                    return true;
                }
            }
            catch (InterruptedException ex)
            {
                if (closed)
                {
                    // see the blocking variant
                    throw new IllegalStateException("closed");
                }
                // A writer's own interruption aborts the put without
                // delivering the value: mark the request, route it to the
                // interruption listener and return false. The channel is
                // left open.
                handleInterruptedException(ex);
                return false;
            }
        }
    }

    @Override
    @SuppressWarnings("unchecked")
    public E get()
    {
        // poll() with a timeout in a loop instead of a bare take(): a reader
        // re-checks the closed flag between slices, so no close can ever
        // leave it parked forever
        for (;;)
        {
            if (closed)
            {
                return drainAfterClose();
            }
            try
            {
                Object item = rendez.poll(SLICE_NANOS, TimeUnit.NANOSECONDS);
                if (item == POISON)
                {
                    // woken by close(): end of channel
                    return null;
                }
                if (item != null)
                {
                    return (E) item;
                }
            }
            catch (InterruptedException ex)
            {
                // A reader's own interruption aborts the read: mark the
                // request, route it to the interruption listener and yield
                // null. The channel is left open.
                handleInterruptedException(ex);
                return null;
            }
        }
    }

    @Override
    @SuppressWarnings("unchecked")
    public E get(long timeout, TimeUnit unit)
    {
        // a non-positive timeout is a pure non-blocking attempt: no deadline
        // math (the JavaTime.untilNanoTime wrap is kept for t > 0: the
        // SynchronousQueue overflows huge timeout values on its own)
        if (timeout <= 0L)
        {
            return drainAfterClose();
        }
        long deadline = JavaTime.untilNanoTime(timeout, unit);
        for (;;)
        {
            if (closed)
            {
                return drainAfterClose();
            }
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0L)
            {
                return null;
            }
            try
            {
                Object item = rendez.poll(Math.min(remaining, SLICE_NANOS), TimeUnit.NANOSECONDS);
                if (item == POISON)
                {
                    // woken by close(): end of channel
                    return null;
                }
                if (item != null)
                {
                    return (E) item;
                }
            }
            catch (InterruptedException ex)
            {
                // A reader's own interruption aborts the read: mark the
                // request, route it to the interruption listener and yield
                // null. The channel is left open.
                handleInterruptedException(ex);
                return null;
            }
        }
    }

    @Override
    @SuppressWarnings("unchecked")
    public Optional<E> tryGet()
    {
        Object item = rendez.poll();
        if (item == null || item == POISON)
        {
            return Optional.empty();
        }
        return Optional.of((E) item);
    }

    @Override
    public boolean tryPut(E value)
    {
        Objects.requireNonNull(value, "value must not be null");
        if (closed)
        {
            return false;
        }
        return rendez.offer(value);
    }

    /**
     * Drains the rendezvous after a close with one non-blocking poll: values
     * still parked in the queue by writers that were in flight when the close
     * happened are delivered; once nothing is parked, {@code null}.
     */
    @SuppressWarnings("unchecked")
    private E drainAfterClose()
    {
        Object item = rendez.poll();
        if (item == null || item == POISON)
        {
            return null;
        }
        return (E) item;
    }

    /**
     * Closes the rendezvous channel: marks it closed and wakes the parked
     * readers with a POISON, one hand-off per parked reader. The close never
     * interrupts the writers and never waits for anybody: an in-flight put
     * aborts on its own when its offer slice expires (it then throws), and a
     * reader missed by the POISON wakes on its own poll slice and sees the
     * closed flag. The close is therefore bounded by construction.
     *
     * @param timeout accepted for signature parity with previous releases;
     *        unused, the close never waits
     * @param unit accepted for signature parity; unused
     * @return {@code true}, always: the close took effect
     * @throws InterruptedException kept for signature parity with previous
     *         releases; it is never thrown, the close performs no interruptible
     *         wait
     */
    public boolean close(long timeout, TimeUnit unit) throws InterruptedException
    {
        markClosed();
        // Each successful offer wakes exactly one parked reader; the first
        // offer that finds nobody waiting ends the loop. offer() without a
        // timeout never parks, so this cannot spin or hang.
        while (rendez.offer(POISON))
        {
        }
        return true;
    }

    @Override
    public boolean close()
    {
        try
        {
            return close(0L, TimeUnit.NANOSECONDS);
        }
        catch (InterruptedException ex)
        {
            // unreachable: the close performs no interruptible wait; the
            // catch exists only because the timed signature declares the
            // exception for parity with previous releases
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
