/*
 * Copyright (C) 2026 francitoshi@gmail.com
 * SPDX-License-Identifier: GPL-3.0-or-later
 * See LICENSE file in the project root for full license text.
 */
package io.github.francitoshi.nut.base.collections;

import java.util.ConcurrentModificationException;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Differential tests for {@link SwissMap} against {@link HashMap}, plus
 * invariants, growth, churn, iterators and null handling.
 */
public class SwissMapTest
{
    /** Worst possible hash: every key collides everywhere. */
    private static final class ConstantHash
    {
        final int value;

        ConstantHash(int value)
        {
            this.value = value;
        }

        @Override
        public int hashCode()
        {
            return 0;
        }

        @Override
        public boolean equals(Object o)
        {
            return o instanceof ConstantHash && ((ConstantHash) o).value == value;
        }

        @Override
        public String toString()
        {
            return "ConstantHash(" + value + ")";
        }
    }

    /** Only four distinct hash values: long probe chains. */
    private static final class FourBuckets
    {
        final int value;

        FourBuckets(int value)
        {
            this.value = value;
        }

        @Override
        public int hashCode()
        {
            return value & 3;
        }

        @Override
        public boolean equals(Object o)
        {
            return o instanceof FourBuckets && ((FourBuckets) o).value == value;
        }

        @Override
        public String toString()
        {
            return "FourBuckets(" + value + ")";
        }
    }

    private static void checkInvariants(SwissMap<?, ?> map)
    {
        map.core.checkInvariants();
    }

    @Test
    public void testBasicOperations()
    {
        SwissMap<String, Integer> m = new SwissMap<>();
        assertTrue(m.isEmpty());
        assertNull(m.put("a", 1));
        assertNull(m.put("b", 2));
        assertEquals(2, m.size());
        assertEquals(1, m.put("a", 3));
        assertEquals(3, m.get("a"));
        assertEquals(2, m.get("b"));
        assertNull(m.get("z"));
        assertTrue(m.containsKey("a"));
        assertFalse(m.containsKey("z"));
        assertTrue(m.containsValue(2));
        assertFalse(m.containsValue(9));
        assertEquals(3, m.remove("a"));
        assertNull(m.remove("a"));
        assertFalse(m.containsKey("a"));
        assertEquals(1, m.size());
        m.clear();
        assertEquals(0, m.size());
        assertTrue(m.isEmpty());
        checkInvariants(m);
    }

    @Test
    public void testNullValuesAreAllowed()
    {
        SwissMap<String, String> m = new SwissMap<>();
        assertNull(m.put("a", null));
        assertTrue(m.containsKey("a"));
        assertNull(m.get("a"));
        assertEquals(1, m.size());
        assertNull(m.put("a", "x"));
        assertEquals("x", m.get("a"));
        assertEquals("x", m.remove("a"));
        assertFalse(m.containsKey("a"));
        checkInvariants(m);
    }

    @Test
    public void testNullKeysThrow()
    {
        SwissMap<String, Integer> m = new SwissMap<>();
        assertThrows(NullPointerException.class, () -> m.put(null, 1));
        assertThrows(NullPointerException.class, () -> m.get(null));
        assertThrows(NullPointerException.class, () -> m.remove(null));
        assertThrows(NullPointerException.class, () -> m.containsKey(null));
        assertEquals(0, m.size());
    }

    @Test
    public void testDifferentialAgainstHashMap()
    {
        Random rnd = new Random(1234);
        SwissMap<Integer, String> m = new SwissMap<>();
        Map<Integer, String> ref = new HashMap<>();
        for (int i = 0; i < 200000; i++)
        {
            int op = rnd.nextInt(10);
            Integer key = rnd.nextInt(4000);
            if (op < 4)
            {
                String v = rnd.nextInt(10) == 0 ? null : "v" + rnd.nextInt(100);
                assertEquals(ref.put(key, v), m.put(key, v), "put(" + key + "," + v + ")");
            }
            else if (op < 6)
            {
                assertEquals(ref.get(key), m.get(key), "get(" + key + ")");
            }
            else if (op < 8)
            {
                assertEquals(ref.containsKey(key), m.containsKey(key), "containsKey(" + key + ")");
            }
            else
            {
                assertEquals(ref.remove(key), m.remove(key), "remove(" + key + ")");
            }
            if (i % 2000 == 0)
            {
                checkInvariants(m);
            }
        }
        assertEquals(ref.size(), m.size());
        assertEquals(ref, m);
        assertEquals(m, ref);
        assertEquals(ref.hashCode(), m.hashCode());
        for (Map.Entry<Integer, String> e : ref.entrySet())
        {
            assertEquals(e.getValue(), m.get(e.getKey()));
        }
    }

    @Test
    public void testDifferentialWithClear()
    {
        Random rnd = new Random(99);
        SwissMap<Integer, String> m = new SwissMap<>();
        Map<Integer, String> ref = new HashMap<>();
        for (int i = 0; i < 20000; i++)
        {
            int op = rnd.nextInt(20);
            Integer key = rnd.nextInt(1000);
            if (op < 10)
            {
                String v = "v" + rnd.nextInt(50);
                assertEquals(ref.put(key, v), m.put(key, v));
            }
            else if (op < 15)
            {
                assertEquals(ref.remove(key), m.remove(key));
            }
            else if (op < 18)
            {
                assertEquals(ref.get(key), m.get(key));
            }
            else
            {
                ref.clear();
                m.clear();
                checkInvariants(m);
            }
        }
        assertEquals(ref, m);
        checkInvariants(m);
    }

    @Test
    public void testGrowthToHundredThousands()
    {
        SwissMap<Integer, Integer> m = new SwissMap<>();
        for (int i = 0; i < 200000; i++)
        {
            assertNull(m.put(i, i));
        }
        checkInvariants(m);
        assertEquals(200000, m.size());
        for (int i = 0; i < 200000; i++)
        {
            assertEquals(i, m.get(i));
        }
        for (int i = 0; i < 200000; i += 2)
        {
            assertEquals(i, m.remove(i));
        }
        assertEquals(100000, m.size());
        for (int i = 1; i < 200000; i += 2)
        {
            assertEquals(i, m.get(i));
        }
        checkInvariants(m);
    }

    @Test
    public void testChurnAccumulatesTombstones()
    {
        SwissMap<Integer, Integer> m = new SwissMap<>(1000);
        // insert and remove the same keys over and over: tombstones pile up
        // and force same-size rehashes, results must stay consistent
        for (int round = 0; round < 200; round++)
        {
            for (int i = 0; i < 500; i++)
            {
                m.put(i, i * round);
            }
            assertEquals(500, m.size());
            for (int i = 0; i < 500; i++)
            {
                assertEquals(i * round, m.remove(i));
            }
            assertEquals(0, m.size());
            assertTrue(m.isEmpty());
        }
        checkInvariants(m);
    }

    @Test
    public void testConstantHashKeys()
    {
        SwissMap<ConstantHash, Integer> m = new SwissMap<>();
        Map<ConstantHash, Integer> ref = new HashMap<>();
        for (int i = 0; i < 500; i++)
        {
            ConstantHash k = new ConstantHash(i);
            ref.put(k, i);
            assertNull(m.put(k, i));
        }
        checkInvariants(m);
        assertEquals(ref.size(), m.size());
        assertEquals(ref, m);
        for (int i = 0; i < 500; i++)
        {
            assertEquals(i, m.get(new ConstantHash(i)));
        }
        assertNull(m.get(new ConstantHash(-1)));
        for (int i = 0; i < 500; i += 2)
        {
            assertEquals(i, m.remove(new ConstantHash(i)));
        }
        assertEquals(ref.size() - 250, m.size());
        checkInvariants(m);
    }

    @Test
    public void testFourBucketHashKeys()
    {
        SwissMap<FourBuckets, Integer> m = new SwissMap<>();
        Map<FourBuckets, Integer> ref = new HashMap<>();
        for (int i = 0; i < 2000; i++)
        {
            FourBuckets k = new FourBuckets(i);
            ref.put(k, i);
            assertNull(m.put(k, i));
        }
        checkInvariants(m);
        assertEquals(ref, m);
        for (int i = 0; i < 2000; i++)
        {
            assertEquals(i, m.get(new FourBuckets(i)));
        }
    }

    @Test
    public void testEntrySetView()
    {
        SwissMap<String, Integer> m = new SwissMap<>();
        m.put("a", 1);
        m.put("b", 2);
        Set<Map.Entry<String, Integer>> entries = m.entrySet();
        assertEquals(2, entries.size());
        assertTrue(entries.contains(new HashMap.SimpleEntry<>("a", 1)));
        assertFalse(entries.contains(new HashMap.SimpleEntry<>("a", 2)));
        assertFalse(entries.contains(new HashMap.SimpleEntry<>("z", 1)));

        int sum = 0;
        for (Map.Entry<String, Integer> e : entries)
        {
            sum += e.getValue();
        }
        assertEquals(3, sum);

        // setValue writes through to the map
        for (Map.Entry<String, Integer> e : entries)
        {
            if (e.getKey().equals("a"))
            {
                assertEquals(1, e.setValue(10));
            }
        }
        assertEquals(10, m.get("a"));

        // remove through the view
        Map.Entry<String, Integer> toRemove = entries.iterator().next();
        assertTrue(entries.remove(toRemove));
        assertFalse(m.containsKey(toRemove.getKey()));
        assertEquals(1, m.size());
        assertFalse(entries.remove(new HashMap.SimpleEntry<>("zzz", 0)));
        checkInvariants(m);
    }

    @Test
    public void testEntrySetValueWorksAcrossResize()
    {
        SwissMap<Integer, Integer> m = new SwissMap<>();
        for (int i = 0; i < 1000; i++)
        {
            m.put(i, i);
        }
        Map.Entry<Integer, Integer> entry = m.entrySet().iterator().next();
        // force several resizes
        for (int i = 1000; i < 5000; i++)
        {
            m.put(i, i);
        }
        int key = entry.getKey();
        entry.setValue(-key);
        assertEquals(-key, m.get(key));
    }

    @Test
    public void testKeySetAndValuesViews()
    {
        SwissMap<Integer, String> m = new SwissMap<>();
        for (int i = 0; i < 100; i++)
        {
            m.put(i, "v" + i);
        }
        Set<Integer> keys = m.keySet();
        assertEquals(100, keys.size());
        assertTrue(keys.contains(5));
        assertTrue(keys.remove(5));
        assertFalse(m.containsKey(5));
        assertFalse(keys.contains(5));
        assertFalse(keys.remove(5));

        assertEquals(99, m.values().size());
        assertTrue(m.values().contains("v6"));
        assertFalse(m.values().contains("v5"));
        checkInvariants(m);

        Iterator<String> vi = m.values().iterator();
        while (vi.hasNext())
        {
            if (vi.next().equals("v6"))
            {
                vi.remove();
            }
        }
        assertFalse(m.containsKey(6));
        checkInvariants(m);
    }

    @Test
    public void testIteratorRemove()
    {
        SwissMap<Integer, Integer> m = new SwissMap<>();
        for (int i = 0; i < 100; i++)
        {
            m.put(i, i);
        }
        Iterator<Integer> it = m.keySet().iterator();
        while (it.hasNext())
        {
            if (it.next() % 2 == 0)
            {
                it.remove();
            }
        }
        assertEquals(50, m.size());
        for (int i = 1; i < 100; i += 2)
        {
            assertEquals(i, m.get(i));
        }
        checkInvariants(m);
    }

    @Test
    public void testIteratorNoSuchElementAndDoubleRemove()
    {
        SwissMap<Integer, Integer> m = new SwissMap<>();
        m.put(1, 1);
        Iterator<Integer> it = m.keySet().iterator();
        it.next();
        assertThrows(NoSuchElementException.class, it::next);
        it.remove();
        assertThrows(IllegalStateException.class, it::remove);
        assertEquals(0, m.size());
        checkInvariants(m);
    }

    @Test
    public void testFailFast()
    {
        SwissMap<Integer, Integer> m = new SwissMap<>();
        for (int i = 0; i < 10; i++)
        {
            m.put(i, i);
        }
        Iterator<Integer> it = m.keySet().iterator();
        it.next();
        m.put(99, 99);
        assertThrows(ConcurrentModificationException.class, it::next);

        it = m.keySet().iterator();
        it.next();
        m.clear();
        assertThrows(ConcurrentModificationException.class, it::next);

        for (int i = 0; i < 10; i++)
        {
            m.put(i, i);
        }
        it = m.keySet().iterator();
        it.next();
        m.put(100, 100);
        assertThrows(ConcurrentModificationException.class, it::remove);
    }

    @Test
    public void testOptionalOneProbeMethods()
    {
        SwissMap<String, Integer> m = new SwissMap<>();
        assertEquals(Integer.valueOf(42), m.getOrDefault("a", 42));
        assertNull(m.putIfAbsent("a", 1));
        assertEquals(1, m.putIfAbsent("a", 2));
        assertEquals(1, m.get("a"));

        assertEquals(2, m.computeIfAbsent("b", k -> 2));
        assertEquals(2, m.get("b"));
        assertEquals(2, m.computeIfAbsent("b", k -> 3));
        assertEquals(1, m.computeIfAbsent("a", k -> 9));
        assertEquals(1, m.get("a"));
        assertNull(m.computeIfAbsent("c", k -> null));
        assertFalse(m.containsKey("c"));

        // absent key: stores the value and returns it
        assertEquals(5, m.merge("x", 5, Integer::sum));
        assertEquals(5, m.get("x"));
        // present key: applies the remapping function
        assertEquals(10, m.merge("x", 5, Integer::sum));
        assertEquals(10, m.get("x"));
        // null remapping result removes the entry
        assertNull(m.merge("x", 5, (o, v) -> null));
        assertFalse(m.containsKey("x"));
        // a null-valued mapping behaves as absent
        assertNull(m.put("y", null));
        assertEquals(7, m.merge("y", 7, Integer::sum));
        assertEquals(7, m.get("y"));
        checkInvariants(m);
    }

    @Test
    public void testEqualsAndHashCode()
    {
        SwissMap<Integer, String> m = new SwissMap<>();
        Map<Integer, String> ref = new HashMap<>();
        assertEquals(ref, m);
        for (int i = 0; i < 50; i++)
        {
            ref.put(i, "v" + i);
            m.put(i, "v" + i);
        }
        assertEquals(ref, m);
        assertEquals(ref.hashCode(), m.hashCode());
        m.put(0, "other");
        assertNotEquals(ref, m);
    }

    @Test
    public void testInitialCapacityConstructor()
    {
        SwissMap<Integer, Integer> m = new SwissMap<>(1000);
        // smallest power of two whose growth budget covers 1000
        assertTrue(m.core.capacity >= 1024);
        assertEquals(0, m.size());
        for (int i = 0; i < 1000; i++)
        {
            assertNull(m.put(i, i));
        }
        checkInvariants(m);
        assertThrows(IllegalArgumentException.class, () -> new SwissMap<>(-1));
    }

    /**
     * Millions of random operations cross-checked against HashMap, with
     * iterator churn, clear() storms and periodic invariant checks.
     * Tagged {@code slow} so it does not run in the default build.
     */
    @Test
    @org.junit.jupiter.api.Tag("slow")
    public void testStressMillionsOfOperations()
    {
        Random rnd = new Random(20261209);
        SwissMap<Integer, String> m = new SwissMap<>();
        Map<Integer, String> ref = new HashMap<>();
        for (int i = 0; i < 2000000; i++)
        {
            int op = rnd.nextInt(100);
            Integer key = rnd.nextInt(50000);
            if (op < 40)
            {
                String v = rnd.nextInt(10) == 0 ? null : "v" + rnd.nextInt(1000);
                assertEquals(ref.put(key, v), m.put(key, v));
            }
            else if (op < 60)
            {
                assertEquals(ref.get(key), m.get(key));
            }
            else if (op < 70)
            {
                assertEquals(ref.containsKey(key), m.containsKey(key));
            }
            else if (op < 80)
            {
                assertEquals(ref.containsValue(key), m.containsValue(key));
            }
            else if (op < 95)
            {
                assertEquals(ref.remove(key), m.remove(key));
            }
            else if (op < 98)
            {
                // iterator walk with removals
                int budget = rnd.nextInt(100);
                Iterator<Integer> ki = m.keySet().iterator();
                while (ki.hasNext() && budget-- > 0)
                {
                    Integer k = ki.next();
                    if (rnd.nextInt(3) == 0)
                    {
                        ki.remove();
                        ref.remove(k);
                    }
                }
            }
            else
            {
                ref.clear();
                m.clear();
            }
            if (i % 10000 == 0)
            {
                checkInvariants(m);
                assertEquals(ref.size(), m.size());
                assertEquals(ref, m);
            }
        }
        checkInvariants(m);
        assertEquals(ref.size(), m.size());
        assertEquals(ref, m);
        for (Map.Entry<Integer, String> e : ref.entrySet())
        {
            assertEquals(e.getValue(), m.get(e.getKey()));
        }
    }
}
