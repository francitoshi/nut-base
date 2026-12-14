/*
 * Copyright (C) 2024-2026 francitoshi@gmail.com
 * SPDX-License-Identifier: GPL-3.0-or-later
 * See LICENSE file in the project root for full license text.
 */
package io.github.francitoshi.nut.base.commons.concurrent;

import io.github.francitoshi.nut.base.commons.lang.Exceptions;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * An abstract base class that implements a Python-style Generator pattern in
 * Java.
 * <p>
 * This class allows you to produce a sequence of elements lazily using the
 * {@link #yield(Object)} method within the {@link #run()} implementation. The
 * generation happens in a separate background thread, allowing the consumer to
 * iterate over elements as they are produced.
 * </p>
 *
 * <h2>Usage Example</h2>
 * <pre>{@code
 * Generator<Integer> myGen = new Generator<>() 
 * {
 *     @Override
 *     public void run() 
 *     {
 *         for (int i = 0; i < 10; i++) 
 *         {
 *             yield(i);
 *         }
 *     }
 * };
 *
 * for (Integer val : myGen) 
 * {
 *     System.out.println(val);
 * }
 * }</pre>
 *
 * @param <E> The type of elements generated.
 */
public abstract class Generator<E> implements Iterable<E>, Iterator<E>, Runnable
{
    private static final Logger LOG = Logger.getLogger(Generator.class.getName());

    /** Wait of each {@code hasNext} poll slice and of each poison offer attempt. */
    private static final long ITEM_POLL_MILLIS = 100;
    private static final long POISON_OFFER_MILLIS = 100;

    /** The poison hand-off is retried for at most POISON_RETRIES x POISON_OFFER_MILLIS (3 s). */
    private static final int POISON_RETRIES = 30;

    /** How long a new producer waits for a superseded producer to release the stream (ms). */
    private static final long PRODUCER_ACQUIRE_MILLIS = 2_000;

    /**
     * Internal wrapper for elements to allow null values and sentinel markers
     * within the BlockingQueue.
     */
    static class Item<E>
    {

        final E e;

        public Item(E e)
        {
            this.e = e;
        }
    }

    /**
     * Sentinel object placed in the queue to signal that the generator has
     * finished producing elements.
     */
    final Item<E> poison = new Item<>(null);
    
    public final int capacity;
    private final String tag;
    private final BlockingQueue<Item<E>> queue;
    private volatile Item<E> nextItem = null;
    private volatile boolean shutdownRequested;
    private volatile boolean terminated;
    private volatile Thread producerThread;
    private final AtomicInteger running = new AtomicInteger();

    /**
     * Lifecycle epoch of the stream: {@link #reset()} and {@link #shutdownNow()}
     * invalidate the current one and bump it. A poison pill or a producer
     * captured under an older epoch must never reach the consumer of the new
     * one.
     */
    private final AtomicInteger generation = new AtomicInteger();

    /** The generation of the producer that currently owns the stream. */
    private volatile int producerGeneration = -1;
    
    /**
     * Creates a generator with a specific buffer capacity.
     *
     * @param capacity If 0, uses a {@link SynchronousQueue} (hand-off). If > 0,
     * uses a {@link LinkedBlockingQueue} with the specified capacity.
     */
    public Generator(int capacity)
    {
        this.capacity = capacity;
        this.tag = this.getClass().getName()+".Generator";
        this.queue = capacity==0 ? new SynchronousQueue<>() : new LinkedBlockingQueue<>(capacity);
    }

    /**
     * Creates a generator with 0 capacity (synchronous hand-off). The producer
     * thread will block on {@code yield} until a consumer calls {@code next}.
     */
    public Generator()
    {
        this(0);
    }
    
    /**
     * Signals the generator to stop but accepting more yields.
     */
    public void shutdown()
    {
        shutdownRequested = true;
    }
    
    /**
     * Forces the generator to stop immediately. Clears the internal queue and
     * marks the generator as terminated, and invalidates the epoch of the
     * current stream so a producer still unwinding cannot deliver its poison
     * (or values) into a later iteration.
     */
    public void shutdownNow()
    {
        shutdownRequested = terminated = true;
        // invalidate the epoch: a producer still unwinding must not deliver
        // its poison (or its values) into a future iteration
        generation.incrementAndGet();
        queue.clear();
        Thread t = producerThread;
        if (t != null)
        {
            t.interrupt();
        }
    }
   
    /**
     * Checks if the generator has been shut down or has finished execution.
     *
     * @return true if terminated, false otherwise.
     */
    public boolean isTerminated()
    {
        return terminated;
    }

    /**
     * Checks if shutdown has been requested (either shutdown() or
     * shutdownNow()).
     *
     * @return true if shutdown has been requested, false otherwise.
     */
    public boolean isShutdown()
    {
        return shutdownRequested;
    }

    /**
     * Checks if the generator is in the process of terminating (shutdown
     * requested but still accepting yields).
     *
     * @return true if shutdown requested but not yet terminated, false
     * otherwise.
     */
    public boolean isTerminating()
    {
        return shutdownRequested && !terminated;
    }

    /**
     * Produces an element and sends it to the consumer. This method blocks if
     * the internal queue is full.
     *
     * @param e The element to provide to the iterator.
     * @throws IllegalStateException if called after the generator has been
     * terminated.
     */
    protected final void yield(E e)
    {
        this.yield(new Item<>(e));
    }
    
    /**
     * Internal yield mechanism to handle the wrapping {@link Item}.
     */
    private void yield(Item<E> item)
    {
        try
        {
            if(terminated || Thread.currentThread().isInterrupted())
            {
                throw new IllegalStateException("Generator is terminated");
            }
            this.queue.put(item);
        }
        catch (InterruptedException ex)
        {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Generator was interrupted", ex);
        }
    }
    
    /**
     * Starts the background generator thread and returns this instance as an
     * Iterator
     *
     * @return An iterator over the generated elements.
     */
    @Override
    public final Iterator<E> iterator()
    {
        executeRunnable();
        return this;
    }

    /**
     * Spawns the background thread that executes the {@link #run()} method.
     * Automatically appends the {@link #poison} pill when the run method
     * completes to signal the end of the stream.
     */
    private void executeRunnable()
    {
        new Thread(new Runnable()
        {
            @Override
            public void run()
            {
                producerThread = Thread.currentThread();
                int gen = generation.get();
                if (acquireProducer(gen))
                {
                    try
                    {
                        try
                        {
                            Generator.this.run();
                        }
                        catch(IllegalStateException ex)
                        {
                            LOG.log(Level.INFO, "Generator explicitly stopped", ex);
                        }
                        finally
                        {
                            deliverPoison(gen);
                        }
                    }
                    finally
                    {
                        running.decrementAndGet();
                    }
                }
            }
        }, tag).start();
    }

    /**
     * Takes the ownership of the stream so that only one producer executes
     * {@link #run()} at a time.
     * <p>
     * A producer of the <em>same</em> generation being active means a nested
     * {@link #iterator()} call: it must not take the stream over, so this
     * returns {@code false} at once. A producer of an <em>older</em>
     * generation still unwinding (superseded by {@link #reset()} or
     * {@link #shutdownNow()}) is waited for instead — skipping would leave the
     * new consumer without any producer and parked forever.
     *
     * @param gen the generation this producer was spawned for
     * @return {@code true} if the stream was acquired and {@code run()} must
     *         be executed
     */
    private boolean acquireProducer(int gen)
    {
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(PRODUCER_ACQUIRE_MILLIS);
        while (!running.compareAndSet(0, 1))
        {
            if (producerGeneration == gen)
            {
                // same generation, a producer is actively running it: a
                // nested iterator() call must not take the stream over
                return false;
            }
            if (System.nanoTime() >= end)
            {
                // the superseded producer never released the stream: end this
                // stream too, so the consumer cannot park forever
                producerGeneration = gen;
                deliverPoison(gen);
                return false;
            }
            Thread.yield();
        }
        producerGeneration = gen;
        return true;
    }

    /**
     * Hands the poison pill to the consumer after {@link #run()} completes.
     * A single {@code offer} can miss the consumer — it may be between takes
     * for longer than the offer timeout — and a lost poison would leave the
     * consumer parked in {@code hasNext()} forever. The offer is therefore
     * retried until the hand-off lands, up to a bounded total wait; if the
     * consumer is gone for good the generator is flagged terminated, which
     * every later {@code hasNext()} sees between its own poll slices.
     * <p>
     * The delivery is aborted when the generation has moved on
     * ({@link #reset()} / {@link #shutdownNow()}): the poison belongs to a
     * dead stream and must never end the live one.
     *
     * @param gen the generation this producer was spawned for
     */
    private void deliverPoison(int gen)
    {
        for (int i = 0; i < POISON_RETRIES && !terminated; i++)
        {
            if (gen != generation.get())
            {
                // superseded: the active iteration is not waiting for this
                // stream's poison anymore
                return;
            }
            try
            {
                if (queue.offer(poison, POISON_OFFER_MILLIS, TimeUnit.MILLISECONDS))
                {
                    return;
                }
            }
            catch (InterruptedException ex)
            {
                shutdownRequested = terminated = true;
                Exceptions.severe(LOG, ex);
                return;
            }
        }
        // the consumer did not show up within the bounded wait: end the
        // stream for it too, so no later hasNext() can park forever
        terminated = true;
    }

    /**
     * Checks if there is another element available. This method blocks until
     * the background thread produces an item or finishes.
     *
     * @return true if an element is available, false if the generator has
     * finished.
     */
    @Override
    public boolean hasNext()
    {
        try
        {
            if(this.terminated)
            {
                return false;
            }
            if(this.nextItem != null)
            {
                return true;
            }

            // poll() in a loop instead of a bare take(): the terminated flag
            // is re-checked between slices, so a lost poison or a
            // shutdownNow() can never leave a consumer parked forever
            for (;;)
            {
                Item<E> item = this.queue.poll(ITEM_POLL_MILLIS, TimeUnit.MILLISECONDS);
                if (item == null)
                {
                    if (this.terminated)
                    {
                        return false;
                    }
                    continue;
                }
                if(poison.equals(item))
                {
                    if (producerGeneration == generation.get())
                    {
                        // the end of the stream this consumer is reading
                        shutdownRequested = terminated = true;
                        return false;
                    }
                    // a stale poison from a superseded generation (reset /
                    // shutdownNow raced its producer's unwinding): not the
                    // end of this stream, keep waiting for the live producer
                    continue;
                }
                this.nextItem = item;
                return true;
            }
        }
        catch (InterruptedException ex)
        {
            Exceptions.severe(LOG, ex);
            shutdownRequested = terminated = true;
            return false;
        }
    }

    /**
     * Retrieves the next element from the generator.
     *
     * @return The next element.
     * @throws NoSuchElementException if there are no more elements.
     */
    @Override
    public E next()
    {
        if(this.nextItem == null && !hasNext())
        {
            throw new NoSuchElementException();
        }
        E currentElement = this.nextItem.e;
        this.nextItem = null;
        return currentElement;
    }

    /**
     * A thread-safe version of the Generator. Synchronizes the {@code next()}
     * and {@code hasNext()} methods to allow multiple threads to consume from
     * the same generator.
     *
     * @param <E> The type of elements generated.
     */
    public static abstract class Safe<E> extends Generator<E>
    {
        private final Object lock = new Object();

        public Safe()
        {
            super();
        }

        public Safe(int capacity)
        {
            super(capacity);
        }
        
        @Override
        public E next()
        {
            synchronized(lock)
            {
                return super.next();
            }
        }

        @Override
        public boolean hasNext()
        {
            synchronized(lock)
            {
                return super.hasNext();                
            }
        }
    }

    /**
     * Collects all generated elements into an Object array. Note: This will
     * block until the generator completes.
     *
     * @return An array containing all elements produced by this generator.
     */
    public Object[] toArray()
    {
        ArrayList<E> list = new ArrayList<>();
        for(E item : this)
        {
            list.add(item);
        }
        return list.toArray();
    }

    /**
     * Collects all generated elements into a typed array. Note: This will block
     * until the generator completes.
     *
     * @param array The array into which the elements are to be stored.
     * @return An array containing all elements produced by this generator.
     */
    public E[] toArray(E[] array)
    {
        ArrayList<E> list = new ArrayList<>();
        for(E item : this)
        {
            list.add(item);
        }
        return list.toArray(array);
    }
    
    /**
     * Resets the internal state of the generator.
     * <b>Note:</b> This does not restart the background thread if it is already
     * running.
     */
    public void reset()
    {
        this.terminated=false;
        this.shutdownRequested=false;
        // invalidate the epoch: a producer of the reset-away stream still
        // unwinding must not deliver its poison into the next iteration
        this.generation.incrementAndGet();
        this.queue.clear();
        this.nextItem = null;
    }
}
