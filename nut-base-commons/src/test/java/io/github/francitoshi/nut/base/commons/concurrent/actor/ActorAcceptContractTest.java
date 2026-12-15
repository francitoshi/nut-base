/*
 * Copyright (C) 2026 francitoshi@gmail.com
 * SPDX-License-Identifier: GPL-3.0-or-later
 * See LICENSE file in the project root for full license text.
 */
package io.github.francitoshi.nut.base.commons.concurrent.actor;

import io.github.francitoshi.nut.base.commons.lang.As;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression tests for the {@link Actor#accept(Object)} delivery-or-throw
 * contract: a returned call means the message was queued and will be
 * processed; a thrown exception means the message was not delivered. Under
 * the old catch-all, a refused worker start or an aborted put left the
 * caller believing the message was accepted.
 */
class ActorAcceptContractTest
{
    /**
     * An interrupted wait for mailbox room does not abort the put and does
     * not close the channel (mailbox contract): the producer keeps waiting,
     * the message is delivered once there is room, and the actor survives
     * with both messages processed in order.
     */
    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void acceptSurvivesAnInterruptedWaitForRoom() throws Exception
    {
        ActorHub hub = new ActorHub(1, 2, 1_000, true, true);
        // the interrupted wait for mailbox room is consumed by the framework
        // and routed to the hub's onException, whose default handler logs it:
        // install a silent one, the test asserts the consumption itself
        hub.setOnException(ex -> {});
        CountDownLatch processing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        List<Integer> received = new CopyOnWriteArrayList<>();
        try
        {
            Actor<Integer> actor = Actor.create(hub, 1, 0, m ->
            {
                processing.countDown();
                received.add(m);
                try
                {
                    release.await();
                }
                catch (InterruptedException ignored)
                {
                    // the release below always arrives before the assertions
                }
            }, ()-> {}, ex -> {});
            
            actor.accept(1); // the permanent worker parks inside receive()
            assertTrue(processing.await(5, TimeUnit.SECONDS));

            AtomicReference<Throwable> thrown = new AtomicReference<>();
            Thread producer = new Thread(() ->
            {
                try
                {
                    actor.accept(2); // blocks inside the rendezvous put
                }
                catch (Throwable t)
                {
                    thrown.set(t);
                }
            });
            producer.start();
            // give the producer time to actually park inside the blocked put
            Thread.sleep(200);
            producer.interrupt();

            // the interrupted producer keeps waiting: nothing thrown, the
            // actor is alive and not shut down
            Thread.sleep(200);
            assertNull(thrown.get(), "an interrupted wait for room must not reject the accept");
            assertFalse(actor.isShutdown(), "a producer interrupt must not close the actor");

            release.countDown(); // the worker finishes message 1 and takes message 2
            producer.join(5_000);
            assertFalse(producer.isAlive(), "the interrupted producer must complete once there is room");
            assertNull(thrown.get());
            assertNull(actor.getException(), "an interrupted wait is not an actor error");
            assertEquals(As.list(1, 2), received, "both messages must be processed in order");

            actor.shutdown();
            assertTrue(actor.awaitTermination(5_000));
        }
        finally
        {
            release.countDown();
            hub.shutdown();
        }
    }

    /**
     * When the executor refuses to run the permanent worker, the message was
     * never queued: accept() must throw instead of silently dropping it.
     */
    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void acceptThrowsWhenTheExecutorRefusesTheWorker() throws Exception
    {
        ActorHub hub = new ActorHub(1, 2, 1_000, true, true);
        // keep any framework-consumed interruption out of the test output
        hub.setOnException(ex -> {});
        hub.shutdown(); // shut the pool down before any actor exists
        try
        {
            Actor<Integer> actor = hub.actor(1, 0, m -> { }, () -> { }, ex -> { });

            // CallerRunsPolicy would silently discard the worker task and the
            // message with it; the guard must reject the accept instead.
            assertThrows(IllegalStateException.class, () -> actor.accept(1));
            assertTrue(actor.isIdle(), "no message may be left accounted");
        }
        finally
        {
            hub.shutdown();
        }
    }

    /**
     * A failing rush-worker start with messages already queued must NOT
     * surface as a rejected accept: the messages are safe (the permanent
     * worker drains them) and a rethrow would invite a duplicate resend.
     * It is not an actor error either: the lazy rush start is opportunistic,
     * so nothing may be recorded in {@code getException()} — a real receive
     * failure must not be overwritten by it.
     * <p>
     * The rush-worker start is lazy: it is only attempted when messages are
     * actually backing up ({@code counters.first > 1}). The test therefore
     * parks the permanent worker inside receive() and queues two further
     * messages, so the second queued message deterministically triggers the
     * (failing) rush start while the first is still being processed.
     */
    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void acceptSurvivesAFailingRushWorkerStart() throws Exception
    {
        ActorHub hub = new ActorHub(2, 4, 1_000);
        // keep any framework-consumed interruption out of the test output
        hub.setOnException(ex -> {});
        try
        {
            List<Integer> received = new CopyOnWriteArrayList<>();
            CountDownLatch gate = new CountDownLatch(1);
            CountDownLatch delivered = new CountDownLatch(3);
            AsyncActor<Integer> actor = new AsyncActor<Integer>(hub, 2, 8)
            {
                @Override
                protected void receive(Integer m)
                {
                    if (m == 1)
                    {
                        // park the permanent worker so messages 2 and 3
                        // accumulate in the channel and trigger the lazy
                        // rush start on the second queued message
                        boolean parked = false;
                        while (!parked)
                        {
                            try
                            {
                                gate.await();
                                parked = true;
                            }
                            catch (InterruptedException ignored)
                            {
                            }
                        }
                    }
                    received.add(m);
                    delivered.countDown();
                }

                @Override
                protected void startWorker()
                {
                    throw new RejectedExecutionException("boom");
                }
            };

            actor.accept(1); // taken by the permanent worker, parked in receive
            actor.accept(2); // queued alone: first == 1, no rush attempt
            actor.accept(3); // queued behind 2: first > 1, rush attempt fails

            gate.countDown();
            assertTrue(delivered.await(5, TimeUnit.SECONDS),
                    "the permanent worker must drain the queued messages");
            assertEquals(As.list(1, 2, 3), received);
            assertNull(actor.getException(),
                    "a failed opportunistic rush start is not an actor error, got " + actor.getException());
        }
        finally
        {
            hub.shutdown();
        }
    }

    /**
     * A saturated pool must not run the permanent worker in the caller, and
     * it must not fail either: the permanent worker is the actor's safety
     * net. With CallerRunsPolicy the submission would park the producer
     * thread inside the actor's drain loop until close, so the saturation
     * guard in {@code executeUntracked} serves the worker on a dedicated
     * thread instead, and the accept succeeds normally.
     */
    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void saturatedPoolServesThePermanentWorkerOnADedicatedThread() throws Exception
    {
        final CountDownLatch gate = new CountDownLatch(1);
        ActorHub hub = new ActorHub(2, 2, 1_000);
        // keep any framework-consumed interruption out of the test output
        hub.setOnException(ex -> {});
        try
        {
            CountDownLatch busy = new CountDownLatch(2);
            Runnable blocker = () ->
            {
                busy.countDown();
                while (true)
                {
                    try
                    {
                        gate.await();
                        return;
                    }
                    catch (InterruptedException ignored)
                    {
                    }
                }
            };
            hub.execute(blocker);
            hub.execute(blocker);
            assertTrue(busy.await(5, TimeUnit.SECONDS), "both pool threads must be busy");

            CountDownLatch delivered = new CountDownLatch(1);
            Actor<Integer> actor = Actor.create(hub, 1, 4, m -> delivered.countDown(), null, null);
            actor.accept(1); // must return normally: served on a dedicated thread
            assertTrue(delivered.await(5, TimeUnit.SECONDS),
                    "the dedicated permanent worker must drain the message");
            assertNull(actor.getException());
        }
        finally
        {
            gate.countDown();
            hub.shutdown();
        }
    }
}
