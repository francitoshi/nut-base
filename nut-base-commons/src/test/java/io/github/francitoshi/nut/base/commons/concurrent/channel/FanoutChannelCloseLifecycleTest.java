/*
 * Copyright (C) 2026 francitoshi@gmail.com
 * SPDX-License-Identifier: GPL-3.0-or-later
 * See LICENSE file in the project root for full license text.
 */
package io.github.francitoshi.nut.base.commons.concurrent.channel;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class FanoutChannelCloseLifecycleTest
{
    @Test
    void broadcastAndClose() throws InterruptedException
    {
        Channel<String> dest1 = Channel.of(4);
        Channel<String> dest2 = Channel.of(4);

        FanoutChannel<String> fan = Channel.fanout(dest1, dest2);
        fan.put("hello");
        fan.put("world");

        assertTrue(fan.close());
        assertTrue(fan.isClosed());

        assertEquals("hello", dest1.get());
        assertEquals("world", dest1.get());
        assertNull(dest1.get());

        assertEquals("hello", dest2.get());
        assertEquals("world", dest2.get());
        assertNull(dest2.get());
    }

    @Test
    void putAfterCloseThrows() throws InterruptedException
    {
        Channel<String> dest = Channel.of(4);
        FanoutChannel<String> fan = Channel.fanout(dest);

        fan.close();
        assertThrows(IllegalStateException.class, () -> fan.put("nope"));
    }

    @Test
    void closeIsIdempotent()
    {
        @SuppressWarnings("unchecked")
        Channel<String> dest = Channel.of(4);
        FanoutChannel<String> fan = Channel.fanout(dest);

        assertTrue(fan.close());
        assertTrue(fan.close());
        assertTrue(fan.isClosed());
    }

    @Test
    void closeAbortsBlockedPutAndDoesNotDeadlock() throws Exception
    {
        // Unbuffered target: with no consumer waiting, the broadcast blocks in
        // target.put(). close() must abort it in bounded time. Regression test
        // for the old deadlock between an in-flight put() and close().
        Channel<String> dest = ChannelTestSupport.quiet(new UnbufferedChannel<>());
        FanoutChannel<String> fan = Channel.fanout(dest);

        CountDownLatch putStarted = new CountDownLatch(1);
        AtomicBoolean putReturned = new AtomicBoolean(false);
        AtomicReference<Throwable> putError = new AtomicReference<>();
        Thread sender = new Thread(() ->
        {
            putStarted.countDown();
            try
            {
                fan.put("hello");
                putReturned.set(true);
            }
            catch (Throwable t)
            {
                putError.set(t);
            }
        });
        sender.start();

        assertTrue(putStarted.await(2, TimeUnit.SECONDS));
        Thread.sleep(200); // let the sender reach the blocking target.put()

        assertTrue(fan.close(), "close() must abort the blocked put and complete in bounded time");
        assertTrue(fan.isClosed());

        // the blocked put() ends promptly and fails loudly: close() aborted
        // it, and a put aborted by a close throws IllegalStateException, the
        // same contract as the basic channels (R13 of channel-rules.txt).
        sender.join(2000);
        assertFalse(sender.isAlive(), "the blocked put() must end once the fanout is closed");
        assertTrue(putError.get() instanceof IllegalStateException, "got " + putError.get());
        assertFalse(putReturned.get(), "the aborted put() must not report a delivery");

        // the target was closed by close(): drained end-of-data.
        assertNull(dest.get());
    }

    @Test
    void closePropagatesToAllRegisteredTargets() throws InterruptedException
    {
        Channel<String> first = Channel.of(4);
        BufferedChannel<String> second = new BufferedChannel<>(4);

        FanoutChannel<String> fan = Channel.fanout(first, second);
        fan.put("msg");
        fan.close();

        // every registered target is closed: each one drains its pending
        // value and then reports end-of-data (R4)
        assertEquals("msg", first.get());
        assertNull(first.get());

        assertEquals("msg", second.get());
        assertNull(second.get());
    }

    @Test
    void joinBlocksUntilClose() throws Exception
    {
        Channel<String> dest = Channel.of(4);
        FanoutChannel<String> fan = Channel.fanout(dest);

        CountDownLatch joined = new CountDownLatch(1);
        AtomicBoolean joinReturned = new AtomicBoolean(false);

        Thread waiter = new Thread(() ->
        {
            try
            {
                fan.join();
                joinReturned.set(true);
                joined.countDown();
            }
            catch (InterruptedException ex)
            {
                Thread.currentThread().interrupt();
            }
        });
        waiter.start();

        Thread.sleep(200);
        assertFalse(joinReturned.get());

        fan.close();
        assertTrue(joined.await(5, TimeUnit.SECONDS));
        assertTrue(joinReturned.get());
    }

    @Test
    void joinReturnsImmediatelyWhenAlreadyClosed() throws InterruptedException
    {
        Channel<String> dest = Channel.of(4);
        FanoutChannel<String> fan = Channel.fanout(dest);

        fan.close();
        fan.join(); // must not block
    }

    @Test
    void factoryMethod() throws InterruptedException
    {
        Channel<String> dest1 = Channel.of(4);
        Channel<String> dest2 = Channel.of(4);

        FanoutChannel<String> fan = Channel.fanout(dest1, dest2);
        fan.put("test");
        fan.close();

        assertEquals("test", dest1.get());
        assertNull(dest1.get());
        assertEquals("test", dest2.get());
        assertNull(dest2.get());
    }

    @Test
    void putTimeoutThrowsAfterClose() throws InterruptedException
    {
        Channel<String> dest = Channel.of(4);
        FanoutChannel<String> fan = Channel.fanout(dest);

        fan.close();
        assertThrows(IllegalStateException.class, () -> fan.put("nope", 10, TimeUnit.MILLISECONDS));
    }

    @Test
    void emptyFanout() throws InterruptedException
    {
        @SuppressWarnings("unchecked")
        FanoutChannel<String> fan = Channel.fanout();
        fan.put("nothing");
        assertTrue(fan.close());
        assertTrue(fan.isClosed());
    }
}
