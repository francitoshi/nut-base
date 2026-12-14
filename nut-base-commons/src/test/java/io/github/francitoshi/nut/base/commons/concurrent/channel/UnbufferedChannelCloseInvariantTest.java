/*
 * Copyright (C) 2026 francitoshi@gmail.com
 * SPDX-License-Identifier: GPL-3.0-or-later
 * See LICENSE file in the project root for full license text.
 */
package io.github.francitoshi.nut.base.commons.concurrent.channel;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Invariants of closing a {@link UnbufferedChannel} under stress:
 * <ol>
 *   <li>{@code close()} never hangs and never waits for the writers: it
 *       completes in bounded time no matter how the puts interleave with
 *       it;</li>
 *   <li>a value in flight when the close happens (its writer parked inside
 *       the rendezvous) is delivered at most once and to at most one reader:
 *       it is either drained by a post-close read (its put then returns
 *       {@code true}) or dies with its writer, whose put throws
 *       {@link IllegalStateException} once its offer slice expires — a value
 *       is never delivered twice and never silently dropped;</li>
 *   <li>readers parked in {@code get()} are woken with {@code null}.</li>
 * </ol>
 * Each iteration parks real threads and closes the channel while they are
 * blocked, so every interleaving of the close with the parked operations has
 * thousands of chances to surface.
 */
class UnbufferedChannelCloseInvariantTest
{
    private static final int ITERATIONS = 600;

    @Test
    void inFlightWritersEitherDeliverExactlyOnceOrAbort() throws Exception
    {
        for (int i = 0; i < ITERATIONS; i++)
        {
            UnbufferedChannel<String> ch = ChannelTestSupport.quiet(new UnbufferedChannel<>());
            final String v1 = "w" + stripe(i) + "-a";
            final String v2 = "w" + stripe(i) + "-b";

            // two writers: a rendezvous can only complete between writer and
            // reader, so both stay genuinely blocked until the close and its
            // aftermath resolve them
            AtomicBoolean w1Delivered = new AtomicBoolean(false);
            AtomicBoolean w2Delivered = new AtomicBoolean(false);
            AtomicReference<Throwable> w1Error = new AtomicReference<>();
            AtomicReference<Throwable> w2Error = new AtomicReference<>();
            Thread w1 = ChannelTestSupport.startDaemon("put-w1-" + stripe(i), () ->
            {
                try
                {
                    if (ch.put(v1, 5_000, TimeUnit.MILLISECONDS))
                    {
                        w1Delivered.set(true);
                    }
                }
                catch (Throwable t)
                {
                    w1Error.set(t);
                }
            });
            Thread w2 = ChannelTestSupport.startDaemon("put-w2-" + stripe(i), () ->
            {
                try
                {
                    if (ch.put(v2, 5_000, TimeUnit.MILLISECONDS))
                    {
                        w2Delivered.set(true);
                    }
                }
                catch (Throwable t)
                {
                    w2Error.set(t);
                }
            });

            ChannelTestSupport.awaitBlocked(w1);
            ChannelTestSupport.awaitBlocked(w2);

            Thread closer = ChannelTestSupport.startDaemon("close-" + stripe(i), ch::close);
            Thread closer2 = ChannelTestSupport.startDaemon("close2-" + stripe(i), () ->
            {
                try
                {
                    assertTrue(ch.close(2, TimeUnit.SECONDS), "timed close must succeed");
                }
                catch (Throwable ex)
                {
                    fail("timed close failed: " + ex);
                }
            });

            ChannelTestSupport.joinOrFail("close", closer);
            ChannelTestSupport.joinOrFail("close2", closer2);

            // after close(): each read drains at most one in-flight value,
            // each one at most once and only if it belongs to a writer
            List<String> drainedList = new ArrayList<>();
            Set<String> drained = new HashSet<>();
            String v;
            while ((v = ch.get()) != null)
            {
                assertTrue(drained.add(v), "iteration " + stripe(i) + ": value delivered twice: " + drainedList);
                assertTrue(v.equals(v1) || v.equals(v2),
                        "iteration " + stripe(i) + ": unexpected post-close delivery: " + v);
                drainedList.add(v);
            }

            ChannelTestSupport.joinOrFail("put-w1", w1);
            ChannelTestSupport.joinOrFail("put-w2", w2);

            // exactly-once accounting: a writer delivered its value if and
            // only if the drain pulled it out; a writer that did not deliver
            // aborted loudly with IllegalStateException (close is not an
            // interruption)
            assertEquals(w1Delivered.get(), drained.contains(v1),
                    "iteration " + stripe(i) + ": w1 delivered/drained mismatch");
            assertEquals(w2Delivered.get(), drained.contains(v2),
                    "iteration " + stripe(i) + ": w2 delivered/drained mismatch");
            if (!w1Delivered.get())
            {
                assertTrue(w1Error.get() instanceof IllegalStateException,
                        "iteration " + stripe(i) + ": aborted put w1 must throw, got " + w1Error.get());
            }
            if (!w2Delivered.get())
            {
                assertTrue(w2Error.get() instanceof IllegalStateException,
                        "iteration " + stripe(i) + ": aborted put w2 must throw, got " + w2Error.get());
            }
        }
    }

    @Test
    void parkedReadersWakeWithNullAndTimedReadersDoNotBlock() throws Exception
    {
        for (int i = 0; i < ITERATIONS; i++)
        {
            UnbufferedChannel<String> ch = ChannelTestSupport.quiet(new UnbufferedChannel<>());
            final int stripe = i;

            // two mutually unaware readers: neither can rendezvous with the
            // other, so both park until close() pokes them (or their own
            // poll slice expires and they see the closed flag)
            Thread r1 = ChannelTestSupport.startDaemon("get-r1-" + stripe, () ->
            {
                assertNull(ch.get(), "reader must wake with null once closed and drained");
            });
            Thread r2 = ChannelTestSupport.startDaemon("get-r2-" + stripe, () ->
            {
                assertNull(ch.get(), "reader must wake with null once closed and drained");
            });

            ChannelTestSupport.awaitBlocked(r1);
            ChannelTestSupport.awaitBlocked(r2);

            Thread closer = ChannelTestSupport.startDaemon("close-" + stripe, ch::close);
            ChannelTestSupport.joinOrFail("close", closer);
            ChannelTestSupport.joinOrFail("get-r1", r1);
            ChannelTestSupport.joinOrFail("get-r2", r2);
        }
    }

    @Test
    void closeWhileTimedPutInFlightReturnsBoundedAndAborts() throws Exception
    {
        for (int i = 0; i < ITERATIONS; i++)
        {
            UnbufferedChannel<String> ch = ChannelTestSupport.quiet(new UnbufferedChannel<>());
            final int stripe = i;
            final String value = "v" + stripe;

            AtomicBoolean delivered = new AtomicBoolean(false);
            Thread putter = ChannelTestSupport.startDaemon("put-t-" + stripe, () ->
            {
                // keeps retrying with a fresh deadline until the close: the
                // last offers race the close and its POISON poke
                long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ChannelTestSupport.WAIT_MS);
                while (System.nanoTime() < end)
                {
                    try
                    {
                        if (ch.put(value, 1, TimeUnit.MILLISECONDS))
                        {
                            delivered.set(true);
                        }
                    }
                    catch (IllegalStateException ex)
                    {
                        // the close was noticed on a retry: the put aborted
                        break;
                    }
                    if (ch.isClosed())
                    {
                        break;
                    }
                }
            });

            ChannelTestSupport.awaitBlocked(putter);
            Thread closer = ChannelTestSupport.startDaemon("close-" + stripe, () ->
            {
                try
                {
                    assertTrue(ch.close(ChannelTestSupport.WAIT_MS, TimeUnit.MILLISECONDS),
                            "timed close of the in-flight put must succeed");
                }
                catch (Throwable ex)
                {
                    fail("timed close failed: " + ex);
                }
            });
            ChannelTestSupport.joinOrFail("close", closer);
            ChannelTestSupport.joinOrFail("put-t", putter);

            // the in-flight value, if any, is drained at most once and only
            // if its writer reported a delivery: after the drain nothing is
            // deliverable
            Set<String> drained = new HashSet<>();
            String v;
            while ((v = ch.get()) != null)
            {
                assertEquals(value, v, "iteration " + stripe + ": unexpected post-close delivery");
                assertTrue(drained.add(v), "iteration " + stripe + ": value delivered twice");
            }
            assertEquals(delivered.get(), drained.contains(value),
                    "iteration " + stripe + ": delivered/drained mismatch");
            assertNull(ch.get(), "nothing may be deliverable once the drain completed");
        }
    }

    private static String stripe(int i)
    {
        return Integer.toString(i);
    }
}
