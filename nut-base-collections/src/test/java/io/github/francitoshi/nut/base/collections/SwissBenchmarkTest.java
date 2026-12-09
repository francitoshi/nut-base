/*
 * Copyright (C) 2026 francitoshi@gmail.com
 * SPDX-License-Identifier: GPL-3.0-or-later
 * See LICENSE file in the project root for full license text.
 */
package io.github.francitoshi.nut.base.collections;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * JMH-less micro-benchmarks comparing {@link SwissMap} against
 * {@link HashMap} and {@link SwissSet} against {@link HashSet} on the five
 * core operations: successful lookup, failed lookup, insertion, removal and
 * iteration, with {@code Integer} and {@code String} keys at sizes that hit
 * L1, L2 and beyond the CPU caches.
 * <p>
 * The harness is deliberately simple: a few warmup runs, then the median of
 * {@value #ITERATIONS} measured iterations with a best-effort GC between
 * them. Every measured loop folds its results into a sink so the JIT cannot
 * eliminate the work. Numbers are indicative, not publishable; for that a
 * real JMH harness would be needed.
 * <p>
 * Tagged {@code benchmark}, so the regular build skips it. Run it with
 * {@code ./gradlew :nut-base-collections:benchmark}; results go to stdout
 * and to {@code build/reports/benchmark/swiss-benchmark.txt}.
 */
@Tag("benchmark")
public class SwissBenchmarkTest
{
    private static final int WARMUP = 3;
    private static final int ITERATIONS = 7;
    private static final int[] SIZES = {1_000, 100_000, 1_000_000};
    private static final Path REPORT = Path.of("build", "reports", "benchmark", "swiss-benchmark.txt");
    /**
     * Benchmark state is kept in a volatile field: a fresh map/set held only
     * by locals can be scalar-replaced by the JIT, which would then eliminate
     * the very operations being measured (that showed up as sub-nanosecond
     * put times), and even a plain static array can have its dead stores
     * removed when nothing reads the object back before it is overwritten.
     */
    private static volatile Object STATE;

    private final StringBuilder report = new StringBuilder();

    @Test
    public void benchmarkWithIntegerKeys()
    {
        mapBenchmark("Integer", intKeys(1_000_000, false), intKeys(1_000_000, true));
        setBenchmark("Integer", intKeys(1_000_000, false), intKeys(1_000_000, true));
        flush();
    }

    @Test
    public void benchmarkWithStringKeys()
    {
        mapBenchmark("String", strKeys(1_000_000, false), strKeys(1_000_000, true));
        setBenchmark("String", strKeys(1_000_000, false), strKeys(1_000_000, true));
        flush();
    }

    private <K> void mapBenchmark(String kind, K[] keys, K[] misses)
    {
        line("");
        line("=== SwissMap vs HashMap [" + kind + " keys] ===");
        for (int size : SIZES)
        {
            Map<K, String> jdk = new HashMap<>();
            SwissMap<K, String> swiss = new SwissMap<>();
            String[] values = new String[size];
            for (int i = 0; i < size; i++)
            {
                values[i] = "v" + i;
                jdk.put(keys[i], values[i]);
                swiss.put(keys[i], values[i]);
            }
            assertEquals(size, jdk.size());
            assertEquals(size, swiss.size());

            int[] order = shuffled(size, 0x9E3779B9L * size + kind.hashCode());
            int reps = size >= 100_000 ? 1 : size >= 10_000 ? 10 : 100;
            long ops = (long) size * reps;

            line("--- n=" + size + " ---");
            header();
            row("get hit", ops,
                    measure(ops, () -> {}, () -> lookupLoop(jdk, keys, order, reps)),
                    measure(ops, () -> {}, () -> lookupLoop(swiss, keys, order, reps)));
            row("get miss", ops,
                    measure(ops, () -> {}, () -> lookupLoop(jdk, misses, order, reps)),
                    measure(ops, () -> {}, () -> lookupLoop(swiss, misses, order, reps)));
            row("put", size,
                    putMeasure(HashMap::new, size, keys, values, size),
                    putMeasure(SwissMap::new, size, keys, values, size));
            row("remove", size,
                    removeMeasure(HashMap::new, size, keys, values, order, size),
                    removeMeasure(SwissMap::new, size, keys, values, order, size));
            row("iterate", ops,
                    measure(ops, () -> {}, () -> iterateMapLoop(jdk, reps)),
                    measure(ops, () -> {}, () -> iterateMapLoop(swiss, reps)));
        }
    }

    private <K> void setBenchmark(String kind, K[] keys, K[] misses)
    {
        line("");
        line("=== SwissSet vs HashSet [" + kind + " keys] ===");
        for (int size : SIZES)
        {
            Set<K> jdk = new HashSet<>();
            SwissSet<K> swiss = new SwissSet<>();
            for (int i = 0; i < size; i++)
            {
                jdk.add(keys[i]);
                swiss.add(keys[i]);
            }
            assertEquals(size, jdk.size());
            assertEquals(size, swiss.size());

            int[] order = shuffled(size, 0x9E3779B9L * size + kind.hashCode() + 1);
            int reps = size >= 100_000 ? 1 : size >= 10_000 ? 10 : 100;
            long ops = (long) size * reps;

            line("--- n=" + size + " ---");
            header();
            row("contains hit", ops,
                    measure(ops, () -> {}, () -> containsLoop(jdk, keys, order, reps)),
                    measure(ops, () -> {}, () -> containsLoop(swiss, keys, order, reps)));
            row("contains miss", ops,
                    measure(ops, () -> {}, () -> containsLoop(jdk, misses, order, reps)),
                    measure(ops, () -> {}, () -> containsLoop(swiss, misses, order, reps)));
            row("add", size,
                    addMeasure(HashSet::new, size, keys, size),
                    addMeasure(SwissSet::new, size, keys, size));
            row("remove", size,
                    removeSetMeasure(HashSet::new, size, keys, order, size),
                    removeSetMeasure(SwissSet::new, size, keys, order, size));
            row("iterate", ops,
                    measure(ops, () -> {}, () -> iterateSetLoop(jdk, reps)),
                    measure(ops, () -> {}, () -> iterateSetLoop(swiss, reps)));
        }
    }

    private static <K> long lookupLoop(Map<K, String> m, K[] keys, int[] order, int reps)
    {
        long sink = 0;
        for (int r = 0; r < reps; r++)
        {
            for (int i = 0; i < order.length; i++)
            {
                String v = m.get(keys[order[i]]);
                sink += v == null ? 1 : v.length();
            }
        }
        return sink;
    }

    private static <K> long containsLoop(Set<K> s, K[] keys, int[] order, int reps)
    {
        long sink = 0;
        for (int r = 0; r < reps; r++)
        {
            for (int i = 0; i < order.length; i++)
            {
                if (s.contains(keys[order[i]]))
                {
                    sink++;
                }
            }
        }
        return sink;
    }

    private static <K> long iterateMapLoop(Map<K, String> m, int reps)
    {
        long sink = 0;
        for (int r = 0; r < reps; r++)
        {
            for (Map.Entry<K, String> e : m.entrySet())
            {
                sink += e.getValue().length();
            }
        }
        return sink;
    }

    private static <K> long iterateSetLoop(Set<K> s, int reps)
    {
        long sink = 0;
        for (int r = 0; r < reps; r++)
        {
            for (K k : s)
            {
                sink += k.hashCode();
            }
        }
        return sink;
    }

    private static <K> double putMeasure(Supplier<Map<K, String>> factory, int size, K[] keys, String[] values, long ops)
    {
        return measure(ops, () -> STATE = factory.get(), () ->
        {
            @SuppressWarnings("unchecked")
            Map<K, String> m = (Map<K, String>) STATE;
            for (int i = 0; i < size; i++)
            {
                m.put(keys[i], values[i]);
            }
            return m.size();
        });
    }

    private static <K> double addMeasure(Supplier<Set<K>> factory, int size, K[] keys, long ops)
    {
        return measure(ops, () -> STATE = factory.get(), () ->
        {
            @SuppressWarnings("unchecked")
            Set<K> s = (Set<K>) STATE;
            for (int i = 0; i < size; i++)
            {
                s.add(keys[i]);
            }
            return s.size();
        });
    }

    private static <K> double removeMeasure(Supplier<Map<K, String>> factory, int size, K[] keys, String[] values, int[] order, long ops)
    {
        return measure(ops, () ->
        {
            Map<K, String> m = factory.get();
            for (int i = 0; i < size; i++)
            {
                m.put(keys[i], values[i]);
            }
            STATE = m;
        }, () ->
        {
            @SuppressWarnings("unchecked")
            Map<K, String> m = (Map<K, String>) STATE;
            for (int i = 0; i < size; i++)
            {
                m.remove(keys[order[i]]);
            }
            return m.size();
        });
    }

    private static <K> double removeSetMeasure(Supplier<Set<K>> factory, int size, K[] keys, int[] order, long ops)
    {
        return measure(ops, () ->
        {
            Set<K> s = factory.get();
            for (int i = 0; i < size; i++)
            {
                s.add(keys[i]);
            }
            STATE = s;
        }, () ->
        {
            @SuppressWarnings("unchecked")
            Set<K> s = (Set<K>) STATE;
            for (int i = 0; i < size; i++)
            {
                s.remove(keys[order[i]]);
            }
            return s.size();
        });
    }

    /**
     * Median ns/op over {@value #ITERATIONS} measured iterations, after
     * {@value #WARMUP} warmup runs, with a best-effort GC before each one.
     *
     * @param ops   the number of operations performed by one run of {@code op}
     * @param setup re-prepares the benchmark state before each run
     * @param op    the measured operation, returning a sink to defeat DCE
     * @return the median nanoseconds per operation
     */
    private static double measure(long ops, Runnable setup, LongSupplier op)
    {
        long sink = 0;
        for (int i = 0; i < WARMUP; i++)
        {
            setup.run();
            sink += op.getAsLong();
        }
        double[] times = new double[ITERATIONS];
        for (int i = 0; i < ITERATIONS; i++)
        {
            setup.run();
            pauseForGc();
            long t0 = System.nanoTime();
            sink += op.getAsLong();
            times[i] = (System.nanoTime() - t0) / (double) ops;
        }
        if (sink == Long.MIN_VALUE)
        {
            System.err.println("sink=" + sink);
        }
        return median(times);
    }

    private static double median(double[] values)
    {
        double[] sorted = values.clone();
        Arrays.sort(sorted);
        int mid = sorted.length / 2;
        return sorted.length % 2 == 1 ? sorted[mid] : (sorted[mid - 1] + sorted[mid]) / 2.0;
    }

    private static void pauseForGc()
    {
        System.gc();
        try
        {
            Thread.sleep(10);
        }
        catch (InterruptedException e)
        {
            Thread.currentThread().interrupt();
        }
    }

    private static int[] shuffled(int n, long seed)
    {
        int[] a = new int[n];
        for (int i = 0; i < n; i++)
        {
            a[i] = i;
        }
        Random rnd = new Random(seed);
        for (int i = n - 1; i > 0; i--)
        {
            int j = rnd.nextInt(i + 1);
            int t = a[i];
            a[i] = a[j];
            a[j] = t;
        }
        return a;
    }

    private static Integer[] intKeys(int n, boolean misses)
    {
        Integer[] a = new Integer[n];
        for (int i = 0; i < n; i++)
        {
            a[i] = misses ? n + i : i;
        }
        return a;
    }

    private static String[] strKeys(int n, boolean misses)
    {
        String[] a = new String[n];
        String prefix = misses ? "miss-" : "key-";
        for (int i = 0; i < n; i++)
        {
            a[i] = prefix + i;
        }
        return a;
    }

    private void header()
    {
        line(String.format("%-14s %12s %12s %10s", "operation", "JDK", "Swiss", "Swiss/JDK"));
    }

    private void row(String label, long ops, double jdkNs, double swissNs)
    {
        line(String.format("%-14s %9.2f ns %9.2f ns %9.2fx   (median of "
                + ITERATIONS + ", " + ops + " ops/run)", label, jdkNs, swissNs, swissNs / jdkNs));
    }

    private void line(String s)
    {
        System.out.println(s);
        report.append(s).append(System.lineSeparator());
    }

    private void flush()
    {
        try
        {
            Files.createDirectories(REPORT.getParent());
            Files.writeString(REPORT, report.toString(), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        }
        catch (IOException e)
        {
            throw new IllegalStateException("could not write benchmark report", e);
        }
        report.setLength(0);
    }
}
