/*
 * Copyright (C) 2026 francitoshi@gmail.com
 * SPDX-License-Identifier: GPL-3.0-or-later
 * See LICENSE file in the project root for full license text.
 */
package io.github.francitoshi.nut.base.commons.concurrent.channel;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Throughput benchmark for every Channel implementation in this package,
 * each one against the raw JDK queue(s) that play its role.
 *
 * Groups, each one pairing a Channel (the reference, 1.00x) with the raw
 * queue(s) with the same hand-off discipline:
 * <ul>
 *   <li><b>rendezvous</b>: UnbufferedChannel vs SynchronousQueue</li>
 *   <li><b>buffered(N)</b>: BufferedChannel vs ArrayBlockingQueue and
 *       LinkedBlockingQueue(N)</li>
 *   <li><b>unlimited</b>: UnlimitedChannel vs LinkedBlockingQueue (unbounded)</li>
 *   <li><b>conflated</b>: ConflatedChannel vs a minimal synchronized slot
 *       (drop-oldest; the JDK has no equivalent)</li>
 * </ul>
 *
 * Scenarios: 1Px1C, 2Px8C, 8Px2C and 8Px8C, printed as ops/s with the ratio
 * relative to the Channel of the group (so a raw queue at 1.81x is 81% faster
 * than the channel: that gap is the price of the channel machinery).
 *
 * Every group but the conflated one runs in quota mode: a fixed number of
 * messages per producer and per consumer, nothing dropped. The conflated
 * group runs in drain mode: its producers never block and drop the values
 * they run ahead of, so the consumers drain until the channel is closed and
 * empty; its rate measures the churn of the engine, not delivered messages.
 *
 * To tune the number of total messages: -Dchannel.bench.total=100000
 * To tune the buffer capacity: -Dchannel.bench.capacity=1024
 * To tune the repetitions per point (median is reported): -Dchannel.bench.reps=5
 */
@Tag("benchmark")
public class BenchmarkChannelTest
{
    private static final int TOTAL = Integer.getInteger("channel.bench.total", 2_000_000);
    private static final int WARMUP = Integer.getInteger("channel.bench.warmup", 100_000);
    private static final int BUFFER_CAPACITY = Integer.getInteger("channel.bench.capacity", 1024);
    private static final int REPS = Integer.getInteger("channel.bench.reps", 1);

    private interface Handoff
    {
        String name();

        boolean put(Object value) throws InterruptedException;

        Object get() throws InterruptedException;

        /** Ends the consumers of the drain mode: closed and drained from now on. */
        void close();
    }

    private static Entry channelEntry(String name, Supplier<Channel<Object>> supplier)
    {
        return new Entry(name, () ->
        {
            Channel<Object> c = supplier.get();
            return new Handoff()
            {
                @Override
                public String name()
                {
                    return name;
                }

                @Override
                public boolean put(Object value)
                {
                    return c.put(value);
                }

                @Override
                public Object get()
                {
                    return c.get();
                }

                @Override
                public void close()
                {
                    c.close();
                }
            };
        });
    }

    private static Entry queueEntry(String name, Supplier<BlockingQueue<Object>> supplier)
    {
        return new Entry(name, () ->
        {
            BlockingQueue<Object> q = supplier.get();
            return new Handoff()
            {
                @Override
                public String name()
                {
                    return name;
                }

                @Override
                public boolean put(Object value) throws InterruptedException
                {
                    q.put(value);
                    return true;
                }

                @Override
                public Object get() throws InterruptedException
                {
                    return q.take();
                }

                @Override
                public void close()
                {
                }
            };
        });
    }

    /**
     * The raw counterpart of a conflated(1) channel: the latest value under
     * one monitor, drop-oldest by construction. The JDK has no equivalent;
     * this minimal form is the floor the channel pays its machinery on.
     */
    private static final class RawConflated implements Handoff
    {
        private Object slot;
        private boolean closed;

        @Override
        public String name()
        {
            return "synchronized slot";
        }

        @Override
        public synchronized boolean put(Object value)
        {
            slot = value;
            notifyAll();
            return true;
        }

        @Override
        public synchronized Object get() throws InterruptedException
        {
            while (slot == null && !closed)
            {
                wait();
            }
            Object value = slot;
            slot = null;
            return value;
        }

        @Override
        public synchronized void close()
        {
            closed = true;
            notifyAll();
        }
    }

    private static final class Entry
    {
        final String name;

        /** Fresh engine per run: the drain mode closes it, so it cannot be reused. */
        final Supplier<Handoff> factory;

        Entry(String name, Supplier<Handoff> factory)
        {
            this.name = name;
            this.factory = factory;
        }
    }

    private static final class Group
    {
        final String name;
        final boolean drainMode;
        final Entry[] entries;

        Group(String name, boolean drainMode, Entry[] entries)
        {
            this.name = name;
            this.drainMode = drainMode;
            this.entries = entries;
        }
    }

    private static Group group(String name, boolean drainMode, Entry... entries)
    {
        return new Group(name, drainMode, entries);
    }

    @Test
    public void benchmark() throws InterruptedException
    {
        int[][] configs = {
            {1, 1},
            {2, 8},
            {8, 2},
            {8, 8}
        };

        Group[] groups = {
            group("rendezvous", false,
                channelEntry("UnbufferedChannel", Channel::unbuffered),
                queueEntry("SynchronousQueue", SynchronousQueue::new)),
            group("buffered(" + BUFFER_CAPACITY + ")", false,
                channelEntry("BufferedChannel", () -> Channel.buffered(BUFFER_CAPACITY)),
                queueEntry("ArrayBlockingQueue", () -> new ArrayBlockingQueue<>(BUFFER_CAPACITY)),
                queueEntry("LinkedBlockingQueue", () -> new LinkedBlockingQueue<>(BUFFER_CAPACITY))),
            group("unlimited", false,
                channelEntry("UnlimitedChannel", Channel::unlimited),
                queueEntry("LinkedBlockingQueue", LinkedBlockingQueue::new)),
            group("conflated", true,
                channelEntry("ConflatedChannel", Channel::conflated),
                new Entry("synchronized slot", RawConflated::new))
        };

        // JIT warm-up for every engine
        for (Group g : groups)
        {
            for (Entry e : g.entries)
            {
                run(1, 1, e.factory.get(), WARMUP, g.drainMode);
            }
        }

        System.out.println("=== Channels vs raw queues (reference: the Channel of each group; median of " + REPS + " runs) ===");
        System.out.println(String.format("%-6s %-16s %-22s %14s %8s",
                "Config", "Group", "Engine", "ops/s", "x"));

        for (int[] cfg : configs)
        {
            int producers = cfg[0];
            int consumers = cfg[1];

            for (Group g : groups)
            {
                double refRate = 0;
                for (Entry e : g.entries)
                {
                    // each point is measured REPS times and the median is
                    // reported: single runs on a loaded machine swing ±20%
                    double[] rates = new double[REPS];
                    for (int r = 0; r < REPS; r++)
                    {
                        long ms = run(producers, consumers, e.factory.get(), TOTAL, g.drainMode);
                        rates[r] = TOTAL / (ms / 1e9);
                    }
                    double rate = median(rates);
                    if (refRate == 0)
                    {
                        refRate = rate;
                    }
                    System.out.println(String.format("%-6s %-16s %-22s %14.0f %8s",
                            producers + "x" + consumers, g.name, e.name, rate,
                            String.format("%.2fx", rate / refRate)));
                }
            }
        }
    }

    private static double median(double[] rates)
    {
        double[] sorted = rates.clone();
        java.util.Arrays.sort(sorted);
        int mid = sorted.length / 2;
        return sorted.length % 2 == 1 ? sorted[mid] : (sorted[mid - 1] + sorted[mid]) / 2.0;
    }

    private static long run(int producers, int consumers, Handoff handoff, int total, boolean drainMode)
            throws InterruptedException
    {
        if (total % producers != 0 || total % consumers != 0)
        {
            throw new IllegalArgumentException(
                    "total (" + total + ") must be divisible by producers and consumers");
        }
        final int perProducer = total / producers;
        final int perConsumer = total / consumers;

        CountDownLatch start = new CountDownLatch(1);
        // in drain mode the consumers end by themselves once the close lands
        CountDownLatch producersDone = new CountDownLatch(drainMode ? producers : 0);
        CountDownLatch done = new CountDownLatch(producers + consumers);
        AtomicReference<Throwable> error = new AtomicReference<>();

        for (int p = 0; p < producers; p++)
        {
            final int producerIndex = p;
            Thread t = new Thread(() ->
            {
                try
                {
                    start.await();
                    for (int i = 0; i < perProducer; i++)
                    {
                        handoff.put(producerIndex);
                    }
                }
                catch (InterruptedException ex)
                {
                    Thread.currentThread().interrupt();
                }
                catch (Throwable t2)
                {
                    error.compareAndSet(null, t2);
                }
                finally
                {
                    producersDone.countDown();
                    done.countDown();
                }
            });
            t.setDaemon(true);
            t.start();
        }

        for (int c = 0; c < consumers; c++)
        {
            Thread t = new Thread(() ->
            {
                try
                {
                    start.await();
                    if (drainMode)
                    {
                        // producers run ahead and drop values: drain until
                        // the close lands and the engine is empty
                        for (;;)
                        {
                            if (handoff.get() == null)
                            {
                                break;
                            }
                        }
                    }
                    else
                    {
                        for (int i = 0; i < perConsumer; i++)
                        {
                            if (handoff.get() == null)
                            {
                                throw new IllegalStateException(
                                        handoff.name() + " delivered a premature end of stream");
                            }
                        }
                    }
                }
                catch (InterruptedException ex)
                {
                    Thread.currentThread().interrupt();
                }
                catch (Throwable t2)
                {
                    error.compareAndSet(null, t2);
                }
                finally
                {
                    done.countDown();
                }
            });
            t.setDaemon(true);
            t.start();
        }

        long t0 = System.nanoTime();
        start.countDown();
        if (drainMode)
        {
            producersDone.await();
            handoff.close();
        }
        done.await();
        long elapsed = System.nanoTime() - t0;

        Throwable e = error.get();
        if (e != null)
        {
            throw new RuntimeException(e);
        }
        return elapsed;
    }
}
