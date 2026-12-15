/*
 * Copyright (C) 2024-2026 francitoshi@gmail.com
 * SPDX-License-Identifier: GPL-3.0-or-later
 * See LICENSE file in the project root for full license text.
 */
package io.github.francitoshi.nut.base.commons.concurrent.actor;

import io.github.francitoshi.nut.base.commons.concurrent.Threads;
import io.github.francitoshi.nut.base.commons.lang.Saturated;
import io.github.francitoshi.nut.base.commons.lang.Exceptions;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.logging.Logger;

/**
 * The central coordinator of the ActorHub concurrency framework.
 * <p>
 * A {@code ActorHub} wraps a {@link ThreadPoolExecutor} and acts as the shared
 * execution engine for all {@link Actor} stages that are attached to it. Stages
 * are created with the factory methods ({@link #actor}, {@link #pipe},
 * {@link #filter}, {@link #batch}, {@link #queue}, {@link #list},
 * {@link #set}, {@link #fanout}, {@link #pipeline}) and automatically
 * receive a reference to this ActorHub, so every {@link Actor#accept(Object)} call
 * dispatches work to the same underlying thread pool.
 * <p>
 * <strong>Typical usage:</strong>
 * <pre>{@code
 * try (ActorHub actorHub = new ActorHub()) {
 *     Actor<String> printer = actorHub.actor(System.out::println);
 *     PipeActor<Integer, String> formatter = actorHub.pipe(i -> "item " + i);
 *     formatter.linkTo(printer);
 *
 *     for (int i = 0; i < 100; i++) formatter.accept(i);
 *     actorHub.close(true);
 * }
 * }</pre>
 * <p>
 * {@code ActorHub} implements {@link AutoCloseable}: {@link #close()} calls
 * {@link #shutdown()} and then blocks until the pool terminates. It also
 * implements {@link Executor}, so it can be passed anywhere a plain
 * {@code Executor} is accepted.
 * <p>
 * As with {@link ActorPool}, the pool is configured with two independent
 * thread counts: a {@code coreThreads} floor of permanently alive threads and a
 * {@code maxThreads} hard ceiling. The pool has no task queue (a
 * {@link SynchronousQueue} hands work straight to a thread), so when more or
 * heavier (non-synchronous) Actors are registered the effective core grows to
 * cover one thread per Actor and the maximum grows towards the Actors' summed
 * thread demand, bounded by {@code maxThreads} — except that when more
 * Actors are registered than {@code maxThreads}, the ceiling is lifted to the
 * Actor count plus a rush budget of {@code maxThreads}: one thread per Actor
 * (its permanent worker) is guaranteed, the rest is best-effort and degrades
 * gracefully to inline drains when the budget is exhausted.
 * <p>
 * {@link #shutdown(boolean)} and {@link #close(boolean)}
 * shut down every Actor registered with this ActorHub; the static
 * {@link #awaitTermination(int, Consumer[])} follows the links stored by
 * {@link PipeActor}, {@link FilterActor}, {@link BatchActor}, and {@link FanOutActor},
 * blocking until a chain of linked stages has terminated.
 */
public class ActorHub extends ActorPool implements ActorLifecycle, Executor
{
    private static final Logger LOG = Logger.getLogger(ActorHub.class.getName());

    /**
     * Shared synchronous hub used as the fallback for {@link Actor}s created
     * without an explicit hub, so {@link Actor#actorHub} is never {@code null}.
     * Runs every task in the calling thread ({@code coreThreads == 0 &&
     * maxThreads == 0}, no backing pool).
     */
    static final ActorHub SYNCHRONOUS = new ActorHub(0, 0, 0, false, false);

    /** Active Actors attached to this ActorHub, for coordinated tasks. */
    private final CopyOnWriteArrayList<Actor<?>> actors = new CopyOnWriteArrayList<>();

    /**
     * Sum of the {@link Actor#threadDemand()} of every registered Actor, used
     * to size the pool's maximum as Actors come and go. Synchronous Actors
     * report 0 demand.
     */
    private final AtomicInteger threadDemand = new AtomicInteger();

    /**
     * Number of registered Actors with a positive {@link Actor#threadDemand()}
     * (i.e. non-synchronous Actors that need a worker thread). Each one raises
     * the effective core size, guaranteeing a permanently alive thread per
     * Actor.
     */
    private final AtomicInteger asyncActorCount = new AtomicInteger();

    /**
     * Shared count of messages processed by all Actors attached to this
     * ActorHub. A count shared by every worker thread is a contention hotspot,
     * so it is kept as a {@link LongAdder} (stripe-cached, contention-free on
     * the hot path); the {@code sum()} used for quiescence detection in
     * {@link #shutdown(boolean)} is comparatively rare.
     */
    private final LongAdder processedCount = new LongAdder();

    /** Guards the deferred-shutdown handshake between {@link #shutdown(boolean)}
     *  and {@link #unregisterActor(Actor)}. */
    private final Object shutdownLock = new Object();

    /**
     * Link graph between the hub's stages, populated by
     * {@link LinkableActor#linkTo} and {@link FanOutActor#addTarget}: source
     * Actor → linked downstream consumers (wrapper facades or terminal
     * actors). It lets the cascading close of {@link #shutdown(boolean)
     * shutdown(true)} order the stages upstream-first regardless of the
     * construction order of the chain (e.g. the documented tail-first pattern
     * of creating the sink before the pipe).
     */
    private final Map<Consumer<?>, CopyOnWriteArrayList<Consumer<?>>> linkGraph = new ConcurrentHashMap<>();

    /**
     * Registers a chain edge (source stage → downstream consumer). Only
     * framework stages are tracked ({@link Actor} and wrapper
     * {@link Linkable}s); links to plain consumers do not participate in the
     * cascade ordering.
     */
    void registerLink(Consumer<?> source, Consumer<?> target)
    {
        if (target instanceof Linkable)
        {
            linkGraph.computeIfAbsent(source, k -> new CopyOnWriteArrayList<>()).addIfAbsent(target);
        }
    }

    /**
     * Resolves a linked consumer to the registered {@link Actor} behind it, or
     * {@code null} when it is not a stage of this hub's current cascade.
     */
    private Actor<?> resolveToRegisteredActor(Consumer<?> target, Set<Consumer<?>> nodes)
    {
        if (target instanceof Actor)
        {
            return nodes.contains(target) ? (Actor<?>) target : null;
        }
        if (target instanceof LinkableActor)
        {
            return resolveRegistered(((LinkableActor<?, ?>) target).inner, nodes);
        }
        if (target instanceof FanOutActor)
        {
            return resolveRegistered(((FanOutActor<?>) target).inner, nodes);
        }
        return null;
    }

    private Actor<?> resolveRegistered(Actor<?> candidate, Set<Consumer<?>> nodes)
    {
        return candidate != null && nodes.contains(candidate) ? candidate : null;
    }

    /**
     * Orders the stages upstream-first for the cascading close: a stage is
     * only closed after every stage that forwards to it has terminated, so an
     * in-flight message always lands on a still-open downstream stage. Edges
     * come from {@link #linkGraph}; stages without edges (and members of a
     * cycle, which the framework does not build) keep registration order.
     */
    private List<Actor<?>> cascadeOrder(Collection<Actor<?>> nodes)
    {
        Set<Consumer<?>> nodeSet = new HashSet<>(nodes);
        Map<Consumer<?>, List<Consumer<?>>> edges = new HashMap<>();
        Map<Consumer<?>, Integer> incoming = new HashMap<>();
        for (Actor<?> node : nodes)
        {
            List<Consumer<?>> targets = new ArrayList<>();
            for (Consumer<?> linked : linkGraph.getOrDefault(node, new CopyOnWriteArrayList<>()))
            {
                Actor<?> resolved = resolveToRegisteredActor(linked, nodeSet);
                if (resolved != null)
                {
                    targets.add(resolved);
                }
            }
            edges.put(node, targets);
            incoming.putIfAbsent(node, 0);
        }
        for (List<Consumer<?>> targets : edges.values())
        {
            for (Consumer<?> target : targets)
            {
                incoming.merge(target, 1, Integer::sum);
            }
        }
        ArrayDeque<Consumer<?>> ready = new ArrayDeque<>();
        for (Map.Entry<Consumer<?>, Integer> entry : incoming.entrySet())
        {
            if (entry.getValue() == 0)
            {
                ready.add(entry.getKey());
            }
        }
        List<Actor<?>> order = new ArrayList<>();
        Set<Consumer<?>> ordered = new HashSet<>();
        while (!ready.isEmpty())
        {
            Consumer<?> node = ready.poll();
            if (!ordered.add(node))
            {
                continue;
            }
            order.add((Actor<?>) node);
            for (Consumer<?> target : edges.get(node))
            {
                if (incoming.merge(target, -1, Integer::sum) == 0)
                {
                    ready.add(target);
                }
            }
        }
        for (Actor<?> node : nodes)
        {
            if (!ordered.contains(node))
            {
                order.add(node);
            }
        }
        return order;
    }

    /**
     * {@code true} once {@link #shutdown(boolean)} has been called with
     * {@code onlyWhenEmpty == true} but the pool shutdown is still pending
     * because at least one non-synchronous Actor has yet to drain and terminate.
     */
    private boolean shutdownWhenEmpty;

    /**
     * Protected constructor used by {@link ProxyActorHub} and subclasses that
     * supply their own pre-built {@link ThreadPoolExecutor}.
     *
     * @param threadPoolExecutor the executor to delegate to, or {@code null}
     *                           for {@link ProxyActorHub} which sets it lazily
     */
    protected ActorHub(ThreadPoolExecutor threadPoolExecutor)
    {
        super(threadPoolExecutor);
    }

    public ActorHub(int coreThreads, int maxThreads, int keepAliveMillis, boolean avoidTracker, boolean daemon)
    {
        this(coreThreads, maxThreads, keepAliveMillis, avoidTracker, daemon, DEFAULT_ALLOW_VIRTUAL);
    }

    /**
     * Full constructor with virtual-thread support.
     * <p>
     * The hub's backing pool always uses an <em>abort-style</em> saturation
     * policy: framework worker starts degrade explicitly (rush starts skip,
     * permanent workers get a dedicated thread — see
     * {@code doc/actor-rules.txt} R1–R3) and user submissions submitted
     * through {@link #execute(Runnable)} wait until a worker accepts them,
     * never running in the caller and never being dropped.
     *
     * @param coreThreads       the minimum number of threads kept permanently
     *                          alive; must be &ge; 0 and &le; {@code maxThreads}
     * @param maxThreads        the absolute maximum number of live threads; must
     *                          be &ge; 0; {@code coreThreads == 0 && maxThreads == 0}
     *                          selects the synchronous mode (no pool)
     * @param keepAliveMillis   the keep-alive time for the threads above the
     *                          effective core, in milliseconds; the pool grows,
     *                          on demand and without a task queue, from one
     *                          thread per registered async Actor (or
     *                          {@code coreThreads}, whichever is larger) up to
     *                          the Actors' summed thread demand, bounded by
     *                          {@code maxThreads}
     * @param avoidTracker      if {@code true}, active-task tracking via the
     *                          internal active-task tracker is disabled, which
     *                          reduces overhead but makes
     *                          {@link ActorPool#waitForIdle()} a no-op
     * @param daemon            if {@code true}, the pool's worker threads are
     *                          created as daemon threads: each one still comes
     *                          from the {@link ThreadPoolExecutor}'s default
     *                          {@link java.util.concurrent.ThreadFactory},
     *                          merely with
     *                          {@link Thread#setDaemon(boolean) setDaemon(true)}
     *                          applied. The hub then never keeps the JVM alive
     *                          on its own, so background Actors alone cannot
     *                          prolong application exit. If {@code false} (the
     *                          default), the ordinary non-daemon worker threads
     *                          are used
     * @param allowVirtual      if {@code true}, the pool's worker threads are
     *                          created as virtual threads when the running JVM
     *                          supports them (see
     *                          {@link Threads#isVirtualAvailable()}), so every
     *                          registered async Actor parks a cheap virtual
     *                          thread instead of a platform thread; virtual
     *                          threads are always daemon, so {@code daemon} is
     *                          not applied there, and when virtual threads are
     *                          unavailable the {@code daemon} behaviour applies
     *                          to the platform fallback. {@code false} (the
     *                          default) always uses platform threads
     */
    public ActorHub(int coreThreads, int maxThreads, int keepAliveMillis, boolean avoidTracker, boolean daemon, boolean allowVirtual)
    {
        super(coreThreads, maxThreads, keepAliveMillis, ABORT_SATURATION_POLICY, avoidTracker, daemon, allowVirtual);
        applyActorSizing(0, 0);
    }

    /**
     * Full constructor.
     *
     * @param coreThreads       the minimum number of threads kept permanently
     *                          alive; must be &ge; 0 and &le; {@code maxThreads}
     * @param maxThreads        the absolute maximum number of live threads; both
     *                          {@code 0} selects the synchronous mode (no pool)
     * @param keepAliveMillis   the keep-alive time for the threads above the
     *                          effective core, in milliseconds
     * @param avoidTracker      if {@code true}, active-task tracking via the
     *                          internal active-task tracker is disabled, which
     *                          reduces overhead but makes
     *                          {@link ActorPool#waitForIdle()} a no-op
     */
    public ActorHub(int coreThreads, int maxThreads, int keepAliveMillis, boolean avoidTracker)
    {
        this(coreThreads, maxThreads, keepAliveMillis, avoidTracker, DEFAULT_DAEMON);
    }

    /**
     * Constructs an ActorHub with the default settings (tracker enabled,
     * non-daemon threads).
     *
     * @param coreThreads      the minimum number of threads kept permanently
     *                         alive; must be &ge; 0 and &le; {@code maxThreads}
     * @param maxThreads       the absolute maximum number of live threads; both
     *                         {@code 0} selects the synchronous mode (no pool)
     * @param keepAliveMillis  the keep-alive time for the threads above the
     *                         effective core, in milliseconds
     */
    public ActorHub(int coreThreads, int maxThreads, int keepAliveMillis)
    {
        this(coreThreads, maxThreads, keepAliveMillis, DEFAULT_AVOID_TRACKER);
    }

    /**
     * Constructs an elastic ActorHub with {@code coreThreads} threads kept
     * permanently alive and a {@code maxThreads} ceiling of {@code 2 * coreThreads}.
     * With {@code coreThreads == 0} this yields the synchronous mode.
     *
     * @param coreThreads the floor of permanently alive threads
     */
    public ActorHub(int coreThreads)
    {
        this(coreThreads, coreThreads + coreThreads, DEFAULT_KEEP_ALIVE_MILLIS, DEFAULT_AVOID_TRACKER);
    }

    /**
     * Constructs an elastic ActorHub sized to the number of available CPU cores:
     * {@code coreThreads = CORES} and {@code maxThreads = 2 * CORES}.
     */
    public ActorHub()
    {
        this(CORES, CORES + CORES, DEFAULT_KEEP_ALIVE_MILLIS, DEFAULT_AVOID_TRACKER);
    }

    /**
     * Static factory for an ActorHub with default settings (elastic,
     * CPU-core-sized pool). Equivalent to {@code new ActorHub()}.
     *
     * @return a new default ActorHub
     */
    public static ActorHub hub()
    {
        return new ActorHub();
    }

    /**
     * Static factory for an elastic ActorHub with {@code coreThreads} threads
     * kept permanently alive ({@code 0} selects the synchronous mode).
     *
     * @param coreThreads the floor of permanently alive threads
     * @return a new elastic ActorHub
     */
    public static ActorHub hub(int coreThreads)
    {
        return new ActorHub(coreThreads);
    }

    /**
     * Static factory with full pool configuration.
     *
     * @param coreThreads      the minimum number of threads kept permanently
     *                         alive; must be &ge; 0 and &le; {@code maxThreads}
     * @param maxThreads       the absolute maximum number of live threads
     * @param keepAliveMillis  keep-alive time for the threads above the
     *                         effective core, in milliseconds
     * @return a new ActorHub
     */
    public static ActorHub hub(int coreThreads, int maxThreads, int keepAliveMillis)
    {
        return new ActorHub(coreThreads, maxThreads, keepAliveMillis);
    }

    /**
     * Static factory with full pool configuration and daemon-thread control.
     *
     * @param coreThreads       the minimum number of threads kept permanently
     *                          alive; must be &ge; 0 and &le; {@code maxThreads}
     * @param maxThreads        the absolute maximum number of live threads
     * @param keepAliveMillis   keep-alive time for the threads above the
     *                          effective core, in milliseconds
     * @param avoidTracker      {@code true} to disable the internal active-task
     *                          tracker
     * @param daemon            {@code true} to create the hub's worker threads
     *                          as daemon threads, so the hub never keeps the
     *                          JVM alive on its own when only background Actors
     *                          are running; {@code false} (the default) uses
     *                          ordinary non-daemon worker threads
     * @return a new ActorHub
     */
    public static ActorHub hub(int coreThreads, int maxThreads, int keepAliveMillis, boolean avoidTracker, boolean daemon)
    {
        return new ActorHub(coreThreads, maxThreads, keepAliveMillis, avoidTracker, daemon);
    }

    /**
     * Static factory with full pool configuration, daemon-thread control and
     * virtual-thread support.
     *
     * @param coreThreads       the minimum number of threads kept permanently
     *                          alive; must be &ge; 0 and &le; {@code maxThreads}
     * @param maxThreads        the absolute maximum number of live threads
     * @param keepAliveMillis   keep-alive time for the threads above the
     *                          effective core, in milliseconds
     * @param avoidTracker      {@code true} to disable the internal active-task
     *                          tracker
     * @param daemon            {@code true} to create the hub's worker threads
     *                          as daemon threads via the
     *                          {@link ThreadPoolExecutor}'s default
     *                          {@link java.util.concurrent.ThreadFactory}, so
     *                          the hub never keeps the JVM alive on its own
     *                          when only background Actors are running;
     *                          {@code false} (the default) to use ordinary
     *                          non-daemon worker threads
     * @param allowVirtual      {@code true} to create the hub's worker threads
     *                          as virtual threads when the running JVM supports
     *                          them (see {@link Threads#isVirtualAvailable()});
     *                          virtual threads are always daemon, so
     *                          {@code daemon} is not applied there, and when
     *                          virtual threads are unavailable the
     *                          {@code daemon} behaviour applies to the platform
     *                          fallback; {@code false} (the default) always
     *                          uses platform threads
     * @return a new ActorHub
     */
    public static ActorHub hub(int coreThreads, int maxThreads, int keepAliveMillis, boolean avoidTracker, boolean daemon, boolean allowVirtual)
    {
        return new ActorHub(coreThreads, maxThreads, keepAliveMillis, avoidTracker, daemon, allowVirtual);
    }

    /**
     * The hub never resolves a pool rejection by running the task in the
     * caller: a submitted task waits until a worker accepts it, exactly the
     * semantics {@code doc/actor-rules.txt} R6 prescribes. The wait ends
     * as soon as a worker accepts the task — through a spawn attempt or a
     * worker polling the pool's hand-off queue — and it is <strong>not
     * abortable by interruption</strong>: the interrupt is consumed and
     * routed to the hub's onException (R8), and the wait continues. The only
     * rejection {@code blockUntilAccepted} can report is a pool that is
     * shut down.
     */
    @Override
    protected boolean onSubmissionRejected(Runnable task)
    {
        return blockUntilAccepted(task);
    }

    @Override
    public ActorHub spawn(Runnable task)
    {
        super.spawn(task);
        return this;
    }   
    
    /**
     * Returns the ActorHub-wide counter of messages processed by its Actors. Actors
     * attached to this ActorHub hold a direct reference to it, so a graceful
     * {@code shutdown(true)} can detect, across {@link #waitForIdle()} passes,
     * whether any Actor is still forwarding messages.
     *
     * @return the shared processed-message counter
     */
    LongAdder processedCount()
    {
        return processedCount;
    }

    // -----------------------------------------------------------------
    // Permanent worker idle window
    // -----------------------------------------------------------------

    /**
     * Registers an Actor attached to this ActorHub so its lifecycle can be
     * tracked and its thread demand counts towards pool sizing. Called by the
     * {@link AsyncActor} constructor for async flavors and explicitly by the
     * terminal actor factories ({@link #actor}, {@link #queue}, {@link #list},
     * {@link #set}) for the actors they create; {@code addIfAbsent} makes a
     * repeated registration a no-op, so demand is counted exactly once per
     * Actor. Synchronous Actors ({@code threads == 0}) are unregistered on
     * shutdown.
     *
     * @param actor the Actor to register
     */
    void registerActor(Actor<?> actor)
    {
        if (actors.addIfAbsent(actor))
        {
            if (actor.threadDemand() > 0)
            {
                asyncActorCount.incrementAndGet();
            }
            threadDemand.addAndGet(actor.threadDemand());
            adjustPoolToActors();
        }
    }

    /**
     * Removes an Actor from this ActorHub's tracking list. Called by {@link Actor} when
     * it terminates (on shutdown).
     *
     * @param actor the Actor to remove
     */
    void unregisterActor(Actor<?> actor)
    {
        if (actors.remove(actor))
        {
            if (actor.threadDemand() > 0)
            {
                asyncActorCount.decrementAndGet();
            }
            threadDemand.addAndGet(-actor.threadDemand());
            linkGraph.remove(actor);
            adjustPoolToActors();
            maybeShutdownPool();
        }
    }

    /**
     * Resizes the pool to the thread demand of the registered Actors, bounded
     * by the configured {@code coreThreads} floor and {@code maxThreads} ceiling:
     * <ul>
     * <li>the effective <strong>core</strong> covers, at least, one permanently
     *     alive thread per registered non-synchronous Actor:</li>
     *     {@code core = min(ceiling, max(coreThreads, asyncActorCount))}
     * <li>the effective <strong>maximum</strong> allows every Actor to run all
     *     of its declared threads concurrently, but never drops below the
     *     effective core (ThreadPoolExecutor forbids
     *     {@code maximumPoolSize < corePoolSize}):</li>
     *     {@code max = min(ceiling, max(threadDemand, core))}
     * </ul>
     * where {@code ceiling} is {@code maxThreads}, except when more
     * non-synchronous Actors are registered than {@code maxThreads}: then the
     * pool must still host one thread per Actor and {@code ceiling} is
     * {@code asyncActorCount + maxThreads} — the permanent worker of every
     * Actor is guaranteed a thread, and the remaining declared demand is a
     * target honoured on a best-effort basis within a rush budget of
     * {@code maxThreads} extra threads; when the budget is exhausted, rush
     * starts are skipped and the queued messages wait for the permanent
     * workers (R1/R2 of {@code doc/actor-rules.txt}). The rush threads above
     * the effective core are non-core and are reclaimed after the keep-alive
     * time. The pool scales up as Actors register and back down as they
     * terminate.
     */
    private void adjustPoolToActors()
    {
        applyActorSizing(asyncActorCount.get(), threadDemand.get());
    }

    /**
     * Sets both the configured {@code coreThreads} floor and the
     * {@code maxThreads} ceiling and recomputes the pool sizes in a single
     * call, so no particular call order is required whether the pool is grown
     * or shrunk. The pair is kept coherent: if {@code coreThreads > maxThreads},
     * the ceiling is raised to the floor. The configured ceiling materializes
     * in the live pool immediately; the effective core never drops below one
     * thread per registered non-synchronous Actor and the effective maximum
     * never drops below the Actors' summed thread demand. The sole exception to
     * the {@code maxThreads} ceiling: when more non-synchronous Actors are
     * registered than {@code maxThreads}, the effective maximum is lifted to
     * that number of Actors plus a rush budget of {@code maxThreads} extra
     * threads — one thread per Actor is guaranteed, the rest is best-effort.
     *
     * @param coreThreads the new permanently-alive thread floor; must be &ge; 0
     * @param maxThreads  the new ceiling on live threads; must be &ge;
     *                    {@code coreThreads} (excess core is not an error:
     *                    the ceiling is raised to match)
     * @throws IllegalArgumentException if either value is negative
     */
    @Override
    public void setThreads(int coreThreads, int maxThreads)
    {
        if (!isSynchronous())
        {
            if (coreThreads < 0)
            {
                throw new IllegalArgumentException("coreThreads must be >= 0, got " + coreThreads);
            }
            if (maxThreads < 0)
            {
                throw new IllegalArgumentException("maxThreads must be >= 0, got " + maxThreads);
            }
            if (maxThreads < coreThreads)
            {
                maxThreads = coreThreads;
            }
            this.coreThreads = coreThreads;
            this.maxThreads = maxThreads;
            adjustPoolToActors();
        }
    }

    /**
     * Returns the list of active Actors attached to this ActorHub.
     * Actors are removed from this list once they terminate (on shutdown).
     * Synchronous Actors ({@code threads == 0}) are unregistered at
     * shutdown time; before that, factory-created synchronous Actors
     * may appear in this list.
     *
     * @return the list of active Actors attached to this ActorHub
     */
    public List<Actor<?>> actors()
    {
        return actors;
    }

    /**
     * Creates a new {@link PipeActor}{@code <T,R>} attached to this ActorHub that
     * applies {@code function} to each received message and forwards the result
     * to the next linked stage. Use {@link PipeActor#linkTo} to wire the output.
     *
     * @param <T>      the input message type
     * @param <R>      the output message type
     * @param function the transformation to apply; must not be {@code null}
     * @return a new PipeActor attached to this ActorHub
     */
    public <T,R> PipeActor<T,R> pipe(Function<T,R> function)
    {
        return pipe(1, 0, function);
    }

    /**
     * Creates a new {@link PipeActor} with the specified thread count.
     *
     * @param <T>      the input message type
     * @param <R>      the output message type
     * @param threads  the maximum number of concurrent worker threads
     * @param function the transformation to apply; must not be {@code null}
     * @return a new PipeActor attached to this ActorHub
     */
    public <T,R> PipeActor<T,R> pipe(int threads, Function<T,R> function)
    {
        return pipe(threads, 0, function);
    }

    /**
     * Creates a new {@link PipeActor} with the specified thread count and
     * internal queue size.
     *
     * @param <T>       the input message type
     * @param <R>       the output message type
     * @param threads   the maximum number of concurrent worker threads
     * @param queueSize the internal queue capacity
     * @param function  the transformation to apply; must not be {@code null}
     * @return a new PipeActor attached to this ActorHub
     */
    public <T,R> PipeActor<T,R> pipe(int threads, int queueSize, Function<T,R> function)
    {
        return new PipeActor<>(this, threads, queueSize, function);
    }

    /**
     * Creates a new terminal {@link Actor}{@code <T>} attached to this ActorHub whose
     * {@link Actor#receive receive()} method delegates to {@code consumer}. Useful
     * as the last stage of a chain, e.g.:
     * <pre>{@code actorHub.actor(System.out::println)}</pre>
     *
     * @param <T>      the message type
     * @param consumer the action to perform for each message; must not be
     *                 {@code null}
     * @return a new terminal Actor attached to this ActorHub
     */
    public <T> Actor<T> actor(Consumer<T> consumer)
    {
        return actor(1, 0, consumer);
    }

    /**
     * Creates a new terminal {@link Actor} with the specified thread count.
     *
     * @param <T>      the message type
     * @param threads  the maximum number of concurrent worker threads
     * @param consumer the action to perform for each message; must not be
     *                 {@code null}
     * @return a new terminal Actor attached to this ActorHub
     */
    public <T> Actor<T> actor(int threads, Consumer<T> consumer)
    {
        return actor(threads, 0, consumer);
    }

    /**
     * Creates a new terminal {@link Actor} with the specified thread count and
     * internal queue size.
     *
     * @param <T>       the message type
     * @param threads   the maximum number of concurrent worker threads
     * @param queueSize the internal queue capacity
     * @param consumer  the action to perform for each message; must not be
     *                  {@code null}
     * @return a new terminal Actor attached to this ActorHub
     */
    public <T> Actor<T> actor(int threads, int queueSize, Consumer<T> consumer)
    {
        return actor(threads, queueSize, consumer, null, null);
    }

    /**
     * Creates a new terminal {@link Actor}{@code <T>} attached to this ActorHub
     * with lifecycle callbacks for termination and exception handling.
     *
     * @param <T>        the message type
     * @param consumer   the action to perform for each message; must not be
     *                   {@code null}
     * @param onTerminate action to perform once after the channel is closed
     *                    and drained, or {@code null} for no-op
     * @param onException action to perform when an unhandled exception escapes
     *                    from receive, or {@code null} for no-op
     * @return a new terminal Actor attached to this ActorHub
     */
    public <T> Actor<T> actor(Consumer<T> consumer, Runnable onTerminate, Consumer<Exception> onException)
    {
        return actor(1, 0, consumer, onTerminate, onException);
    }

    /**
     * Creates a new terminal {@link Actor} with the specified thread count
     * and lifecycle callbacks.
     *
     * @param <T>        the message type
     * @param threads    the maximum number of concurrent worker threads
     * @param consumer   the action to perform for each message; must not be
     *                   {@code null}
     * @param onTerminate action to perform once after the channel is closed
     *                    and drained, or {@code null} for no-op
     * @param onException action to perform when an unhandled exception escapes
     *                    from receive, or {@code null} for no-op
     * @return a new terminal Actor attached to this ActorHub
     */
    public <T> Actor<T> actor(int threads, Consumer<T> consumer, Runnable onTerminate, Consumer<Exception> onException)
    {
        return actor(threads, 0, consumer, onTerminate, onException);
    }

    /**
     * Creates a new terminal {@link Actor} with the specified thread count,
     * internal queue size, and lifecycle callbacks.
     *
     * @param <T>        the message type
     * @param threads    the maximum number of concurrent worker threads
     * @param queueSize  the internal queue capacity
     * @param consumer   the action to perform for each message; must not be
     *                   {@code null}
     * @param onTerminate action to perform once after the channel is closed
     *                    and drained, or {@code null} for no-op
     * @param onException action to perform when an unhandled exception escapes
     *                    from receive, or {@code null} for no-op
     * @return a new terminal Actor attached to this ActorHub
     */
    public <T> Actor<T> actor(int threads, int queueSize, Consumer<T> consumer, Runnable onTerminate, Consumer<Exception> onException)
    {
        Objects.requireNonNull(consumer, "consumer must not be null");
        Actor<T> actor = Actor.create(this, threads, queueSize, consumer, onTerminate, onException);
        registerActor(actor);
        return actor;
    }

    /**
     * Creates a new terminal {@link Actor}{@code <E>} attached to this ActorHub whose
     * {@link Actor#receive receive()} puts every message into {@code queue}.
     *
     * @param <E>   the element type
     * @param queue the delegate queue; must not be {@code null}
     * @return a new Actor attached to this ActorHub
     */
    public <E> Actor<E> queue(BlockingQueue<E> queue)
    {
        return queue(1, 0, queue);
    }

    /**
     * Creates a new terminal {@link Actor} with the specified thread count and
     * internal queue size whose {@link Actor#receive receive()} puts every
     * message into {@code queue}.
     *
     * @param <E>       the element type
     * @param threads   the maximum number of concurrent worker threads
     * @param queueSize the internal queue capacity
     * @param queue     the delegate queue; must not be {@code null}
     * @return a new Actor attached to this ActorHub
     */
    public <E> Actor<E> queue(int threads, int queueSize, BlockingQueue<E> queue)
    {
        Objects.requireNonNull(queue, "queue must not be null");
        Actor<E> actor = Actor.create(this, threads, queueSize, m -> putIntoQueue(queue, m), null, null);
        registerActor(actor);
        return actor;
    }

    /**
     * Puts {@code m} into {@code queue}, blocking if necessary. If the
     * calling thread is interrupted while waiting, the interruption is
     * logged and the thread's interrupt status is restored.
     */
    private static <E> void putIntoQueue(BlockingQueue<E> queue, E m)
    {
        try
        {
            queue.put(m);
        }
        catch (InterruptedException ex)
        {
            Exceptions.severe(LOG, ex);
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Creates a new terminal {@link Actor}{@code <E>} attached to this ActorHub whose
     * {@link Actor#receive receive()} appends every message to {@code list}.
     * Supply a thread-safe list (e.g.
     * {@code Collections.synchronizedList(new ArrayList<>())}) when the list
     * will be accessed from multiple threads concurrently.
     *
     * @param <E>  the element type
     * @param list the delegate list; must not be {@code null}
     * @return a new Actor attached to this ActorHub
     */
    public <E> Actor<E> list(List<E> list)
    {
        return list(1, 0, list);
    }

    /**
     * Creates a new terminal {@link Actor} with the specified thread count
     * whose {@link Actor#receive receive()} appends every message to
     * {@code list}.
     *
     * @param <E>     the element type
     * @param threads the maximum number of concurrent worker threads
     * @param list    the delegate list; must not be {@code null}
     * @return a new Actor attached to this ActorHub
     */
    public <E> Actor<E> list(int threads, List<E> list)
    {
        return list(threads, 0, list);
    }

    /**
     * Creates a new terminal {@link Actor} with the specified thread count and
     * internal queue size whose {@link Actor#receive receive()} appends every
     * message to {@code list}.
     *
     * @param <E>       the element type
     * @param threads   the maximum number of concurrent worker threads
     * @param queueSize the internal queue capacity
     * @param list      the delegate list; must not be {@code null}
     * @return a new Actor attached to this ActorHub
     */
    public <E> Actor<E> list(int threads, int queueSize, List<E> list)
    {
        Objects.requireNonNull(list, "list must not be null");
        Actor<E> actor = Actor.create(this, threads, queueSize, m -> list.add(m), null, null);
        registerActor(actor);
        return actor;
    }

    /**
     * Creates a new terminal {@link Actor}{@code <T>} attached to this ActorHub whose
     * {@link Actor#receive receive()} adds every message to {@code set}.
     * Supply a thread-safe set (e.g.
     * {@code Collections.newSetFromMap(new ConcurrentHashMap<>())}) when the
     * set will be accessed from multiple threads concurrently.
     *
     * @param <T> the element type
     * @param set the delegate set; must not be {@code null}
     * @return a new Actor attached to this ActorHub
     */
    public <T> Actor<T> set(Set<T> set)
    {
        return set(1, 0, set);
    }

    /**
     * Creates a new terminal {@link Actor} with the specified thread count
     * whose {@link Actor#receive receive()} adds every message to {@code set}.
     *
     * @param <T>     the element type
     * @param threads the maximum number of concurrent worker threads
     * @param set     the delegate set; must not be {@code null}
     * @return a new Actor attached to this ActorHub
     */
    public <T> Actor<T> set(int threads, Set<T> set)
    {
        return set(threads, 0, set);
    }

    /**
     * Creates a new terminal {@link Actor} with the specified thread count and
     * internal queue size whose {@link Actor#receive receive()} adds every
     * message to {@code set}.
     *
     * @param <T>       the element type
     * @param threads   the maximum number of concurrent worker threads
     * @param queueSize the internal queue capacity
     * @param set       the delegate set; must not be {@code null}
     * @return a new Actor attached to this ActorHub
     */
    public <T> Actor<T> set(int threads, int queueSize, Set<T> set)
    {
        Objects.requireNonNull(set, "set must not be null");
        Actor<T> actor = Actor.create(this, threads, queueSize, m -> set.add(m), null, null);
        registerActor(actor);
        return actor;
    }

    /**
     * Creates a new {@link FilterActor}{@code <T>} attached to this ActorHub that
     * forwards only those messages satisfying {@code predicate} to the next
     * linked stage. Use {@link FilterActor#linkTo} to wire the output.
     *
     * @param <T>       the message type
     * @param predicate the test each message must pass to be forwarded; must
     *                  not be {@code null}
     * @return a new FilterActor attached to this ActorHub
     */
    public <T> FilterActor<T> filter(Predicate<T> predicate)
    {
        return filter(1, 0, predicate);
    }

    /**
     * Creates a new {@link FilterActor} with the specified thread count.
     *
     * @param <T>       the message type
     * @param threads   the maximum number of concurrent worker threads
     * @param predicate the test each message must pass; must not be {@code null}
     * @return a new FilterActor attached to this ActorHub
     */
    public <T> FilterActor<T> filter(int threads, Predicate<T> predicate)
    {
        return filter(threads, 0, predicate);
    }

    /**
     * Creates a new {@link FilterActor} with the specified thread count and
     * internal queue size.
     *
     * @param <T>       the message type
     * @param threads   the maximum number of concurrent worker threads
     * @param queueSize the internal queue capacity
     * @param predicate the test each message must pass; must not be {@code null}
     * @return a new FilterActor attached to this ActorHub
     */
    public <T> FilterActor<T> filter(int threads, int queueSize, Predicate<T> predicate)
    {
        return new FilterActor<>(this, threads, queueSize, predicate);
    }

    /**
     * Creates a new {@link FanOutActor}{@code <T>} attached to this ActorHub that
     * fans out every received message to all supplied {@code targets}. Additional
     * targets can be added later with {@link FanOutActor#addTarget}.
     *
     * @param <T>     the message type
     * @param targets zero or more initial downstream stages
     * @return a new FanOutActor attached to this ActorHub
     */
    @SafeVarargs
    public final <T> FanOutActor<T> fanout(Consumer<T>... targets)
    {
        return fanout(1, 0, targets);
    }

    /**
     * Creates a new {@link FanOutActor} with the specified thread count.
     *
     * @param <T>     the message type
     * @param threads the maximum number of concurrent worker threads
     * @param targets zero or more initial downstream stages
     * @return a new FanOutActor attached to this ActorHub
     */
    @SafeVarargs
    public final <T> FanOutActor<T> fanout(int threads, Consumer<T>... targets)
    {
        return fanout(threads, 0, targets);
    }

    /**
     * Creates a new {@link FanOutActor} with the specified thread count and
     * internal queue size.
     *
     * @param <T>       the message type
     * @param threads   the maximum number of concurrent worker threads
     * @param queueSize the internal queue capacity
     * @param targets   zero or more initial downstream stages
     * @return a new FanOutActor attached to this ActorHub
     */
    @SafeVarargs
    public final <T> FanOutActor<T> fanout(int threads, int queueSize, Consumer<T>... targets)
    {
        return new FanOutActor<>(this, threads, queueSize, targets);
    }

    /**
     * Starts a type-safe, fluent {@link PipelineActor} rooted at this ActorHub.
     * Additional stages are appended with {@link PipelineActor#then}, and the
     * chain is closed with {@link PipelineActor#sink} or
     * {@link PipelineActor#to}:
     * <pre>{@code
     * Actor<Integer> head = actorHub.pipeline((Integer i) -> i * 2)
     *                         .then(i -> "item " + i)
     *                         .sink(System.out::println);
     * }</pre>
     *
     * @param <T>   the input type of the first stage
     * @param <R>   the output type of the first stage
     * @param first the function applied by the first stage; must not be
     *              {@code null}
     * @return a new {@link PipelineActor} whose head is the first stage
     */
    public <T,R> PipelineActor<T,R> pipeline(Function<T,R> first)
    {
        return pipeline(1, 0, first);
    }

    /**
     * Starts a {@link PipelineActor} with the specified thread count for the
     * first stage.
     *
     * @param <T>     the input type of the first stage
     * @param <R>     the output type of the first stage
     * @param threads the maximum number of concurrent worker threads for the
     *                first stage
     * @param first   the function applied by the first stage
     * @return a new {@link PipelineActor}
     */
    public <T,R> PipelineActor<T,R> pipeline(int threads, Function<T,R> first)
    {
        return pipeline(threads, 0, first);
    }

    /**
     * Starts a {@link PipelineActor} with the specified thread count and
     * internal queue size for the first stage.
     *
     * @param <T>       the input type of the first stage
     * @param <R>       the output type of the first stage
     * @param threads   the maximum number of concurrent worker threads
     * @param queueSize the internal queue capacity for the first stage
     * @param first     the function applied by the first stage
     * @return a new {@link PipelineActor}
     */
    public <T,R> PipelineActor<T,R> pipeline(int threads, int queueSize, Function<T,R> first)
    {
        PipeActor<T,R> firstStage = this.pipe(threads, queueSize, first);
        return new PipelineActor<>(this, firstStage, firstStage);
    }

    // -------------------------------------------------------------------------
    // BatchActor factory methods
    // -------------------------------------------------------------------------

    /**
     * Creates a new {@link BatchActor}{@code <T>} attached to this ActorHub that
     * accumulates received messages and forwards them as a {@code List<T>} once
     * {@code maxSize} elements are pending or {@code maxWaitMillis} milliseconds
     * have elapsed (pass {@code 0} to disable the time-based flush).
     * Use {@link BatchActor#linkTo} to wire the output.
     *
     * @param <T>          the type of individual messages
     * @param maxSize      the batch size that triggers an immediate flush
     * @param maxWaitMillis the maximum time between flushes, in milliseconds;
     *                     {@code 0} disables periodic flushing
     * @return a new BatchActor attached to this ActorHub
     */
    public <T> BatchActor<T> batch(int maxSize, long maxWaitMillis)
    {
        return batch(1, 0, maxSize, maxWaitMillis);
    }

    /**
     * Creates a new {@link BatchActor} with the specified thread count and
     * internal queue size.
     *
     * @param <T>           the type of individual messages
     * @param threads       the maximum number of concurrent worker threads
     * @param queueSize     the internal queue capacity
     * @param maxSize       the batch size that triggers an immediate flush
     * @param maxWaitMillis the maximum time between flushes, in milliseconds
     * @return a new BatchActor attached to this ActorHub
     */
    public <T> BatchActor<T> batch(int threads, int queueSize, int maxSize, long maxWaitMillis)
    {
        return new BatchActor<>(this, threads, queueSize, maxSize, maxWaitMillis);
    }
    
    // -------------------------------------------------------------------------
    // Pub/Sub registry
    // -------------------------------------------------------------------------

    /**
     * Tag → {@link PubSub} entry. Entries are created lazily by
     * {@link #pub(String)} and {@link #sub(String, Consumer)} and are removed
     * once they hold no subscribers and no {@link Publisher} references.
     */
    private final ConcurrentHashMap<String, PubSub<?>> pubSubRegistry = new ConcurrentHashMap<>();

    /**
     * Registers {@code consumer} as a subscriber for {@code tag} and returns a
     * {@link Subscription} handle that can be closed to unregister it.
     * <p>
     * When this ActorHub is asynchronous, the consumer is wrapped in an
     * {@link Actor} (via {@link #actor(Consumer)}) so delivery happens on the
     * hub's thread pool; closing the returned {@link Subscription} shuts that
     * internally-created Actor down. When the hub is synchronous
     * ({@link #isSynchronous()} is {@code true}), the consumer is used directly
     * and delivery happens on the caller's thread. Subscribers are notified in
     * registration order; registering the same consumer more than once for the
     * same tag results in duplicate deliveries.
     * <p>
     * The {@code PubSub} entry for the tag is created on demand and kept alive
     * while it still has subscribers or publishers. See
     * {@link #sub(String, Consumer, Consumer)} for a version with a
     * per-subscriber exception handler.
     *
     * @param <T>      the message type
     * @param tag      the tag name; must not be {@code null}
     * @param consumer the consumer that receives the events; must not be
     *                 {@code null}
     * @return the new subscription, to be closed when no longer needed
     */
    public <T> Subscription<T> sub(String tag, Consumer<T> consumer)
    {
        return sub(tag, consumer, null);
    }

    /**
     * Registers {@code consumer} as a subscriber for {@code tag} with its own
     * exception handler and returns a {@link Subscription} handle that can be
     * closed to unregister it.
     * <p>
     * The handler receives every failure of this subscriber's delivery, the
     * same listener contract the {@link Actor} exception handler has: a
     * {@code null} handler keeps the {@link Actor} default, which logs the
     * escaped exception. When this ActorHub is asynchronous, the consumer is
     * wrapped in an {@link Actor} carrying the handler (delivery happens on
     * the hub's thread pool, and closing the returned {@link Subscription}
     * shuts that internally-created Actor down). When the hub is synchronous
     * ({@link #isSynchronous()} is {@code true}) there is no wrapping Actor,
     * so the consumer's failures are routed to the handler right away, on the
     * caller's thread. Either way the failure never propagates to the
     * publisher and never aborts the delivery to the remaining subscribers.
     * <p>
     * Subscribers are notified in registration order; registering the same
     * consumer more than once for the same tag results in duplicate
     * deliveries. The {@code PubSub} entry for the tag is created on demand
     * and kept alive while it still has subscribers or publishers.
     *
     * @param <T>         the message type
     * @param tag         the tag name; must not be {@code null}
     * @param consumer    the consumer that receives the events; must not be
     *                    {@code null}
     * @param onException the action to perform when this subscriber's delivery
     *                    fails, or {@code null} for the {@link Actor} default
     * @return the new subscription, to be closed when no longer needed
     */
    public <T> Subscription<T> sub(String tag, Consumer<T> consumer, Consumer<Exception> onException)
    {
        Objects.requireNonNull(tag, "tag must not be null");
        Objects.requireNonNull(consumer, "consumer must not be null");
        Consumer<T> delivery;
        Actor<?> wrappedActor;
        if (isSynchronous())
        {
            if (onException == null)
            {
                // no handler, no wrapper: the PubSub delivery loop routes the
                // failure to its own (default) handler, exactly like before
                delivery = consumer;
            }
            else
            {
                // there is no wrapping Actor on a synchronous hub: route the
                // failures to the handler here, with the same isolation the
                // PubSub delivery loop provides
                delivery = value ->
                {
                    try
                    {
                        consumer.accept(value);
                    }
                    catch (Exception ex)
                    {
                        onException.accept(ex);
                    }
                };
            }
            wrappedActor = null;
        }
        else
        {
            Actor<T> wrapped = actor(consumer, null, onException);
            delivery = wrapped;
            wrappedActor = wrapped;
        }
        PubSub<T> pubSub = computePubSub(tag, ps -> ps.addSubscriber(delivery));
        return new Subscription<>(tag, consumer, () ->
        {
            pubSub.removeSubscriber(delivery);
            if (wrappedActor != null)
            {
                wrappedActor.shutdown();
            }
        });
    }

    /**
     * Registers the already-constructed {@code actor} directly as a subscriber
     * for {@code tag}, without wrapping it in another Actor. Used by
     * {@link Actor#sub(String)} for fluent self-registration.
     *
     * @param <T>   the message type
     * @param tag   the tag name; must not be {@code null}
     * @param actor the Actor subscriber; must not be {@code null}
     * @return a handle to unsubscribe the Actor
     */
    public <T> Subscription<T> sub(String tag, Actor<T> actor)
    {
        Objects.requireNonNull(tag, "tag must not be null");
        Objects.requireNonNull(actor, "actor must not be null");
        PubSub<T> pubSub = computePubSub(tag, ps -> ps.addSubscriber(actor));
        return new Subscription<>(tag, actor, () -> pubSub.removeSubscriber(actor));
    }

    /**
     * Creates a new {@link Publisher} for the given tag. The publisher may be
     * created before any subscriber exists; subscribers are looked up at publish
     * time. Closing the returned handle releases its reference on the backing
     * {@code PubSub} entry, which is removed from the registry once no
     * publisher references it and no subscriber remains.
     * <p>
     * Multiple calls with the same tag return publishers backed by the same
     * {@code PubSub} entry; the entry stays alive while any of them references
     * it or while it still has subscribers.
     *
     * @param <T> the message type
     * @param tag the tag name; must not be {@code null}
     * @return a publisher for {@code tag}
     */
    public <T> Publisher<T> pub(String tag)
    {
        Objects.requireNonNull(tag, "tag must not be null");
        PubSub<T> pubSub = computePubSub(tag, PubSub::acquire);
        return new Publisher<>(tag, pubSub);
    }

    /**
     * Returns the {@link PubSub} entry for {@code tag}, creating it on demand,
     * and applies {@code action} to it. Every pub/sub get-or-create access
     * goes through this single helper.
     *
     * @param <T>    the message type
     * @param tag    the tag name; must not be {@code null}
     * @param action the operation to apply to the entry; must not be
     *               {@code null}
     * @return the {@code PubSub} entry for {@code tag}
     */
    @SuppressWarnings("unchecked")
    private <T> PubSub<T> computePubSub(String tag, Consumer<PubSub<T>> action)
    {
        Objects.requireNonNull(tag, "tag must not be null");
        Objects.requireNonNull(action, "action must not be null");
        return (PubSub<T>) pubSubRegistry.compute(tag, (key, current) ->
        {
            PubSub<T> ps = (PubSub<T>) current;
            if (ps == null)
            {
                ps = new PubSub<>(pubSubRegistry, tag);
            }
            action.accept(ps);
            return ps;
        });
    }

    // -------------------------------------------------------------------------
    // Static utility methods for chain-level lifecycle management
    // -------------------------------------------------------------------------

    /**
     * Iterative depth-first wait over the chain, so an arbitrarily deep chain
     * cannot overflow the stack (the recursive version threw a
     * {@code StackOverflowError} on chains of a few thousand stages). The
     * visited set keeps cycles safe; the wait-per-stage semantics are the same
     * as the recursive version.
     */
    private static void waitForIdle(Set<Consumer<?>> set, Consumer<?> stage)
    {
        ArrayDeque<Consumer<?>> stack = new ArrayDeque<>();
        stack.push(stage);
        while (!stack.isEmpty())
        {
            Consumer<?> current = stack.pop();
            if (!set.add(current))
            {
                continue;
            }
            if (current instanceof Actor)
            {
                Actor<?> actor = (Actor<?>) current;
                actor.waitForIdle();
                for (Consumer<?> target : actor.getLinkedTargets())
                {
                    stack.push(target);
                }
            }
            else if (current instanceof Linkable)
            {
                Linkable link = (Linkable) current;
                link.waitForIdle();
                for (Consumer<?> target : link.getLinkedTargets())
                {
                    stack.push(target);
                }
            }
        }
    }
    
    /**
     * Blocks the calling thread until every stage in the given chain is idle
     * and its internal queue is empty. Stages linked via {@link PipeActor},
     * {@link FilterActor}, {@link BatchActor}, and {@link FanOutActor} are
     * traversed automatically; cycles are handled safely.
     *
     * @param stages the root stage(s) of the chain(s) to wait on; must not be
     *               {@code null}
     */
    public static void waitForIdle(Consumer<?>... stages)
    {
        Set<Consumer<?>> set = new HashSet<>();
        for(Consumer<?> s : stages)
        {
            waitForIdle(set, s);
        }
    }

    /**
     * {@inheritDoc}
     * <p>
     * Shuts down every Actor registered with this ActorHub first, then shuts down the
     * underlying thread pool. Never blocks; equivalent to
     * {@link #shutdown(boolean) shutdown(false)}.
     *
     * @return this ActorHub, for fluent chaining
     */
    @Override
    public ActorHub shutdown()
    {
        return shutdown(false);
    }

    /**
     * Initiates a graceful shutdown on every Actor registered with this ActorHub.
     * <p>
     * When {@code onlyWhenEmpty} is {@code true} the ActorHub first drains the
     * whole graph: it waits until every registered Actor is idle, repeating the
     * pass whenever the ActorHub-wide processed-message counter advances (so
     * in-flight forwards between linked stages are not lost), and only then
     * closes every Actor with a cascading close: each Actor is closed with its
     * own deferred close-when-idle and the cascade waits for its termination
     * before closing the next one, so a message that slips in between the
     * quiescence check and the close is processed and forwarded while the
     * downstream stages are still open instead of being dropped. Work
     * submitted after a stage has terminated is rejected loudly by its
     * {@code accept()}. When {@code false} the shutdown starts immediately
     * (and never blocks). This is the wait that the
     * {@link ActorLifecycle} contract explicitly allows: it is only as long as
     * necessary to guarantee that forwards already in flight are never lost.
     *
     * <p><b>Design note: the drain wait is unbounded on purpose.</b> The
     * semantic of {@code onlyWhenEmpty == true} is "wait for as long as there
     * is work", so while there is work the caller waits: the drain loop below
     * has no deadline and does not honor the caller's interrupt status (the
     * per-actor {@code waitForIdle()} passes swallow interruptions while they
     * wait for idleness). As long as new work keeps arriving, the loop keeps
     * deferring the close; the loop can only end while the graph is actually
     * quiescent. Callers that need a bounded wait must not use
     * {@code onlyWhenEmpty == true} on this thread: either shut down without
     * draining, or run the call on a thread whose termination another party
     * controls (e.g. with its own timeout). There is deliberately no timed
     * variant: a graph closed halfway would silently discard exactly the
     * in-flight work a caller would have given up on, and preserving that
     * work is the whole reason this wait exists.
     *
     * @param onlyWhenEmpty if {@code true}, the ActorHub drains until the whole
     *                      graph is quiescent before shutting down; if
     *                      {@code false}, shutdown starts immediately
     * @return this ActorHub, for fluent chaining
     */
    @Override
    public ActorHub shutdown(boolean onlyWhenEmpty)
    {
        if (onlyWhenEmpty)
        {
            synchronized (shutdownLock)
            {
                if (shutdownWhenEmpty)
                {
                    return this;
                }
                shutdownWhenEmpty = true;
            }
            // Graceful drain: wait until every Actor is idle, repeating the pass
            // whenever the ActorHub-wide processed-message counter advanced during
            // the wait. A Actor that is still forwarding to later stages raises
            // the counter of a peer Actor, so the repeated pass catches in-flight
            // forwards; only when the counter stops moving is the whole graph
            // quiescent and safe to close.
            long last = processedCount.sum();
            while (true)
            {
                for (Actor<?> actor : actors)
                {
                    actor.waitForIdle();
                }
                long now = processedCount.sum();
                if (now == last)
                {
                    break;
                }
                last = now;
            }
            // Cascading close. The quiescence check above is a point-in-time
            // observation: a message accepted right after it would sit in an
            // actor's queue and be silently dropped by an immediate
            // closeNow(). Closing the stages one by one, each with its own
            // deferred close-when-idle (shutdown(true)) and waiting for its
            // termination before touching the next one, turns that window
            // into a handled case: a message that slipped in keeps its stage
            // non-idle, so the stage defers the close, processes the message
            // and forwards it downstream while the downstream stages are
            // still open, and only then terminates. Work submitted after a
            // stage has terminated is rejected loudly by its accept(). The
            // order is derived from the registered link graph (upstream
            // first), so it is correct for every construction order of the
            // chain, including the documented tail-first pattern of creating
            // the sink before the pipe. The outer loop picks up stages
            // registered while the cascade was running.
            boolean again = true;
            while (again)
            {
                again = false;
                for (Actor<?> actor : cascadeOrder(new ArrayList<>(actors)))
                {
                    if (actor.isTerminated())
                    {
                        continue;
                    }
                    again = true;
                    actor.shutdown(true);
                    actor.awaitTermination();
                }
            }
        }
        else
        {
            for (Actor<?> actor : actors)
            {
                actor.shutdown(false);
            }
        }
        shutdownPoolOrDefer();
        return this;
    }

    /**
     * Shuts down the underlying thread pool unless a graceful
     * ({@code onlyWhenEmpty == true}) shutdown is still pending Actors that have
     * yet to drain. When such Actors are still registered the pool is left open
     * so their workers can complete, and {@link #maybeShutdownPool()} is called
     * again from {@link #unregisterActor(Actor)} once the last one terminates.
     */
    private void shutdownPoolOrDefer()
    {
        synchronized (shutdownLock)
        {
            if (shutdownWhenEmpty && threadDemand.get() > 0)
            {
                return;
            }
            shutdownWhenEmpty = false;
            if (!isShutdown())
            {
                super.shutdown();
            }
        }
    }

    /**
     * Shuts down the underlying pool if a graceful shutdown has been requested
     * and this was the last registered Actor to terminate.
     */
    private void maybeShutdownPool()
    {
        synchronized (shutdownLock)
        {
            if (shutdownWhenEmpty && threadDemand.get() == 0)
            {
                shutdownWhenEmpty = false;
                if (!isShutdown())
                {
                    super.shutdown();
                }
            }
        }
    }
    
    /** Iterative depth-first wait, same shape as {@link #waitForIdle(Set, Consumer)}. */
    private static void awaitTerminationUntilNanos(Set<Consumer<?>> set, Consumer<?> stage, long nanos)
    {
        ArrayDeque<Consumer<?>> stack = new ArrayDeque<>();
        stack.push(stage);
        while (!stack.isEmpty())
        {
            Consumer<?> current = stack.pop();
            if (!set.add(current))
            {
                continue;
            }
            if (current instanceof Actor)
            {
                Actor<?> actor = (Actor<?>) current;
                actor.awaitTerminationUntilNanos(nanos);
                for (Consumer<?> target : actor.getLinkedTargets())
                {
                    stack.push(target);
                }
            }
            else if (current instanceof Linkable)
            {
                Linkable link = (Linkable) current;
                link.awaitTerminationUntilNanos(nanos);
                for (Consumer<?> target : link.getLinkedTargets())
                {
                    stack.push(target);
                }
            }
        }
    }

    /**
     * Blocks the calling thread until every stage in the given chain(s) has
     * terminated or the timeout elapses, whichever comes first. Stages linked
     * via {@link PipeActor}, {@link FilterActor}, {@link BatchActor}, and
     * {@link FanOutActor} are traversed automatically; cycles are handled
     * safely.
     *
     * @param millis the maximum time to wait in total, in milliseconds
     * @param stages the root stage(s) of the chain(s) to wait on; must not be
     *               {@code null}
     */
    public static void awaitTermination(int millis, Consumer<?>... stages)
    {
        long untilNanos = Saturated.saturatedAdd(System.nanoTime(), TimeUnit.MILLISECONDS.toNanos(millis));
        Set<Consumer<?>> set = new HashSet<>();
        for(Consumer<?> s : stages)
        {
            awaitTerminationUntilNanos(set, s, untilNanos);
        }
    }

    /**
     * {@inheritDoc}
     * <p>
     * Returns {@code true} only while the pool is idle <em>and</em> every Actor
     * registered with this ActorHub is idle (see {@link Actor#isIdle()}).
     */
    @Override
    public boolean isIdle()
    {
        if (!super.isIdle())
        {
            return false;
        }
        for (Actor<?> actor : actors)
        {
            if (!actor.isIdle())
            {
                return false;
            }
        }
        return true;
    }

    /**
     * {@inheritDoc}
     * <p>
     * Blocks until the pool is idle <em>and</em> every Actor registered with this
     * ActorHub is idle.
     */
    @Override
    public ActorHub waitForIdle()
    {
        super.waitForIdle();
        for (Actor<?> actor : actors)
        {
            actor.waitForIdle();
        }
        return this;
    }

    /**
     * Blocks until every Actor registered with this ActorHub has terminated (closed,
     * drained, and unregistered), then returns.
     *
     * @return this ActorHub, for fluent chaining
     */
    @Override
    public ActorHub awaitTermination()
    {
        awaitTermination(Integer.MAX_VALUE, actors.toArray(new Consumer<?>[0]));
        return this;
    }

    /**
     * {@inheritDoc}
     * <p>
     * Also blocks until every Actor registered with this ActorHub has terminated, and
     * is equivalent to {@link #close(boolean) close(false)}.
     */
    @Override
    public void close()
    {
        close(false);
    }

    /**
     * Shuts down this ActorHub and blocks until every registered Actor has
     * terminated and the pool has shut down.
     * <p>
     * With {@code onlyWhenEmpty == true} the wait is unbounded on purpose: the
     * semantic is "wait for as long as there is work" — see the design note in
     * {@link #shutdown(boolean)}.
     *
     * @param onlyWhenEmpty if {@code true}, each Actor defers its shutdown until
     *                      its queue is empty; if {@code false}, shutdown starts
     *                      immediately
     */
    public void close(boolean onlyWhenEmpty)
    {
        shutdown(onlyWhenEmpty);
        awaitTermination(Integer.MAX_VALUE, actors.toArray(new Consumer<?>[0]));
        awaitTermination(Integer.MAX_VALUE);
    }

}
