/*
 * Copyright (C) 2026 francitoshi@gmail.com
 * SPDX-License-Identifier: GPL-3.0-or-later
 * See LICENSE file in the project root for full license text.
 */
package io.github.francitoshi.nut.base.collections;

import java.util.ConcurrentModificationException;
import java.util.HashSet;
import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Differential tests for {@link SwissSet} against {@link HashSet}, plus
 * invariants, growth, churn, iterators and null handling.
 */
public class SwissSetTest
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

    private static void checkInvariants(SwissSet<?> set)
    {
        set.core.checkInvariants();
    }

    @Test
    public void testBasicOperations()
    {
        SwissSet<String> s = new SwissSet<>();
        assertTrue(s.isEmpty());
        assertTrue(s.add("a"));
        assertFalse(s.add("a"));
        assertTrue(s.add("b"));
        assertEquals(2, s.size());
        assertTrue(s.contains("a"));
        assertTrue(s.contains("b"));
        assertFalse(s.contains("z"));
        assertTrue(s.remove("a"));
        assertFalse(s.remove("a"));
        assertFalse(s.contains("a"));
        assertEquals(1, s.size());
        s.clear();
        assertEquals(0, s.size());
        assertTrue(s.isEmpty());
        checkInvariants(s);
    }

    @Test
    public void testNullThrows()
    {
        SwissSet<String> s = new SwissSet<>();
        assertThrows(NullPointerException.class, () -> s.add(null));
        assertThrows(NullPointerException.class, () -> s.contains(null));
        assertThrows(NullPointerException.class, () -> s.remove(null));
        assertEquals(0, s.size());
    }

    @Test
    public void testDifferentialAgainstHashSet()
    {
        Random rnd = new Random(4321);
        SwissSet<Integer> s = new SwissSet<>();
        Set<Integer> ref = new HashSet<>();
        for (int i = 0; i < 200000; i++)
        {
            int op = rnd.nextInt(10);
            Integer key = rnd.nextInt(4000);
            if (op < 4)
            {
                assertEquals(ref.add(key), s.add(key), "add(" + key + ")");
            }
            else if (op < 6)
            {
                assertEquals(ref.contains(key), s.contains(key), "contains(" + key + ")");
            }
            else if (op < 8)
            {
                assertEquals(ref.remove(key), s.remove(key), "remove(" + key + ")");
            }
            else
            {
                assertEquals(ref.size(), s.size());
            }
            if (i % 2000 == 0)
            {
                checkInvariants(s);
            }
        }
        assertEquals(ref.size(), s.size());
        assertEquals(ref, s);
        assertEquals(s, ref);
        assertEquals(ref.hashCode(), s.hashCode());
        for (Integer k : ref)
        {
            assertTrue(s.contains(k));
        }
    }

    @Test
    public void testDifferentialWithClear()
    {
        Random rnd = new Random(55);
        SwissSet<Integer> s = new SwissSet<>();
        Set<Integer> ref = new HashSet<>();
        for (int i = 0; i < 20000; i++)
        {
            int op = rnd.nextInt(20);
            Integer key = rnd.nextInt(1000);
            if (op < 10)
            {
                assertEquals(ref.add(key), s.add(key));
            }
            else if (op < 15)
            {
                assertEquals(ref.remove(key), s.remove(key));
            }
            else if (op < 18)
            {
                assertEquals(ref.contains(key), s.contains(key));
            }
            else
            {
                ref.clear();
                s.clear();
                checkInvariants(s);
            }
        }
        assertEquals(ref, s);
        checkInvariants(s);
    }

    @Test
    public void testGrowthToHundredThousands()
    {
        SwissSet<Integer> s = new SwissSet<>();
        for (int i = 0; i < 200000; i++)
        {
            assertTrue(s.add(i));
        }
        checkInvariants(s);
        assertEquals(200000, s.size());
        for (int i = 0; i < 200000; i++)
        {
            assertTrue(s.contains(i));
        }
        for (int i = 0; i < 200000; i += 2)
        {
            assertTrue(s.remove(i));
        }
        assertEquals(100000, s.size());
        for (int i = 1; i < 200000; i += 2)
        {
            assertTrue(s.contains(i));
        }
        checkInvariants(s);
    }

    @Test
    public void testChurnAccumulatesTombstones()
    {
        SwissSet<Integer> s = new SwissSet<>(1000);
        for (int round = 0; round < 200; round++)
        {
            for (int i = 0; i < 500; i++)
            {
                s.add(i);
            }
            assertEquals(500, s.size());
            for (int i = 0; i < 500; i++)
            {
                assertTrue(s.remove(i));
            }
            assertEquals(0, s.size());
            assertTrue(s.isEmpty());
        }
        checkInvariants(s);
    }

    @Test
    public void testConstantHashKeys()
    {
        SwissSet<ConstantHash> s = new SwissSet<>();
        Set<ConstantHash> ref = new HashSet<>();
        for (int i = 0; i < 300; i++)
        {
            ConstantHash k = new ConstantHash(i);
            ref.add(k);
            assertTrue(s.add(k));
        }
        checkInvariants(s);
        assertEquals(ref, s);
        for (int i = 0; i < 300; i++)
        {
            assertTrue(s.contains(new ConstantHash(i)));
        }
        assertFalse(s.contains(new ConstantHash(-1)));
        for (int i = 0; i < 300; i += 2)
        {
            assertTrue(s.remove(new ConstantHash(i)));
        }
        assertEquals(150, s.size());
        checkInvariants(s);
    }

    @Test
    public void testIteratorRemove()
    {
        SwissSet<Integer> s = new SwissSet<>();
        for (int i = 0; i < 100; i++)
        {
            s.add(i);
        }
        Iterator<Integer> it = s.iterator();
        while (it.hasNext())
        {
            if (it.next() % 2 == 0)
            {
                it.remove();
            }
        }
        assertEquals(50, s.size());
        for (int i = 1; i < 100; i += 2)
        {
            assertTrue(s.contains(i));
        }
        checkInvariants(s);
    }

    @Test
    public void testIteratorNoSuchElementAndDoubleRemove()
    {
        SwissSet<Integer> s = new SwissSet<>();
        s.add(1);
        Iterator<Integer> it = s.iterator();
        it.next();
        assertThrows(NoSuchElementException.class, it::next);
        it.remove();
        assertThrows(IllegalStateException.class, it::remove);
        assertTrue(s.isEmpty());
        checkInvariants(s);
    }

    @Test
    public void testFailFast()
    {
        SwissSet<Integer> s = new SwissSet<>();
        for (int i = 0; i < 10; i++)
        {
            s.add(i);
        }
        Iterator<Integer> it = s.iterator();
        it.next();
        s.add(99);
        assertThrows(ConcurrentModificationException.class, it::next);

        it = s.iterator();
        it.next();
        s.clear();
        assertThrows(ConcurrentModificationException.class, it::next);

        for (int i = 0; i < 10; i++)
        {
            s.add(i);
        }
        it = s.iterator();
        it.next();
        s.add(100);
        assertThrows(ConcurrentModificationException.class, it::remove);
    }

    @Test
    public void testEqualsAndHashCode()
    {
        SwissSet<Integer> s = new SwissSet<>();
        Set<Integer> ref = new HashSet<>();
        assertEquals(ref, s);
        for (int i = 0; i < 50; i++)
        {
            ref.add(i);
            s.add(i);
        }
        assertEquals(ref, s);
        assertEquals(ref.hashCode(), s.hashCode());
        s.add(1000);
        assertNotEquals(ref, s);
    }

    @Test
    public void testInitialCapacityConstructor()
    {
        SwissSet<Integer> s = new SwissSet<>(1000);
        assertTrue(s.core.capacity >= 1024);
        assertEquals(0, s.size());
        for (int i = 0; i < 1000; i++)
        {
            assertTrue(s.add(i));
        }
        checkInvariants(s);
        assertThrows(IllegalArgumentException.class, () -> new SwissSet<>(-1));
    }
}
