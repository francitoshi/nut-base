/*
 * Copyright (C) 2026 francitoshi@gmail.com
 * SPDX-License-Identifier: GPL-3.0-or-later
 * See LICENSE file in the project root for full license text.
 */
package io.github.francitoshi.nut.base.commons.concurrent.channel;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Scenario where close() is invoked while a put() is still blocked (rendezvous:
 * no get() is waiting, so the put() blocks inside the SynchronousQueue).
 * The close never interrupts anybody: it marks the channel closed, and the
 * blocked put() notices it on its own offer retry (within one slice) and
 * fails loudly, so close() completes in bounded time without requiring a
 * consumer.
 */
class UnbufferedChannelCloseTest
{
    private ExecutorService executor;

    @AfterEach
    void tearDown()
    {
        if (executor != null)
        {
            executor.shutdownNow();
        }
    }

    @Test
    void close_abortsBlockedPut_andReturnsNullAfterwards() throws Exception
    {
        executor = Executors.newFixedThreadPool(2);

        UnbufferedChannel<String> channel = ChannelTestSupport.quiet(new UnbufferedChannel<>());

        // No get() is waiting yet, so this put() blocks inside the
        // SynchronousQueue until some get() rendezvous with it.
        CountDownLatch putStarted = new CountDownLatch(1);
        AtomicReference<Throwable> putError = new AtomicReference<>();
        AtomicBoolean putReturned = new AtomicBoolean(false);
        Future<?> blockedPut = executor.submit(() ->
        {
            putStarted.countDown();
            try
            {
                channel.put("handshake");
                putReturned.set(true);
            }
            catch (Throwable t)
            {
                putError.set(t);
            }
        });

        assertTrue(putStarted.await(2, TimeUnit.SECONDS), "put() thread did not start in time");
        Thread.sleep(200); // give it a moment to actually reach rendez.offer() and block

        // close() completes in bounded time even though no consumer will
        // ever rendezvous with the producer: the blocked put() self-aborts
        // on its next offer retry.
        assertTrue(channel.close(), "close() must succeed without a consumer");
        assertTrue(channel.isClosed());

        // the pending put() aborts and fails loudly: a blocking put() must
        // either deliver its value or throw, never return as if it had
        // delivered it (the producer's bookkeeping depends on it). A close is
        // not an interruption, so the channel is not marked interrupted.
        blockedPut.get(2, TimeUnit.SECONDS);
        assertTrue(putError.get() instanceof IllegalStateException, "blocked put() must abort with IllegalStateException, got " + putError.get());
        assertFalse(putReturned.get(), "blocked put() must not report a delivered value");
        assertFalse(channel.isInterrupted(), "a close() abort is not an interruption");

        // Channel is closed and empty: get() must return null, not block.
        assertNull(channel.get());

        // puts after close are rejected.
        assertThrows(IllegalStateException.class, () -> channel.put("later"));
    }

    @Test
    void close_isIdempotent_andReturnsTrueOnSubsequentCalls_whenNothingIsBlocked() throws Exception
    {
        UnbufferedChannel<String> channel = new UnbufferedChannel<>();

        assertTrue(channel.close(), "first close() with nothing blocked must succeed");
        assertTrue(channel.close(), "close() must be idempotent and keep returning true");
        assertTrue(channel.isClosed());

        assertNull(channel.get());
    }
}