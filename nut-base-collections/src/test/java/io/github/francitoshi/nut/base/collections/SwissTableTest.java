/*
 * Copyright (C) 2026 francitoshi@gmail.com
 * SPDX-License-Identifier: GPL-3.0-or-later
 * See LICENSE file in the project root for full license text.
 */
package io.github.francitoshi.nut.base.collections;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for the {@link SwissTable} core: control byte bookkeeping, probing,
 * tombstones and structural invariants.
 */
public class SwissTableTest
{
    private static final class BadHash
    {
        final int value;

        BadHash(int value)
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
            return o instanceof BadHash && ((BadHash) o).value == value;
        }

        @Override
        public String toString()
        {
            return "BadHash(" + value + ")";
        }
    }

    private static void putRaw(SwissTable t, Object key, Object val)
    {
        int h = SwissTable.hash(key);
        int r = t.findOrPrepareInsert(key, h);
        if (r < 0)
        {
            t.insertAt(~r, key, val, h);
        }
        else
        {
            t.setValAt(r, val);
        }
    }

    @Test
    public void testSetCtrlKeepsClonedBytesInSync()
    {
        SwissTable t = new SwissTable(0, true);
        t.setCtrl(3, (byte) 42);
        assertEquals((byte) 42, t.ctrl[3]);
        assertEquals((byte) 42, t.ctrl[t.capacity + 3]);
        t.setCtrl(3, SwissTable.EMPTY);
        assertEquals(SwissTable.EMPTY, t.ctrl[t.capacity + 3]);
        // wrap-around mirror: the cloned copy of the last slot is the very
        // last byte of ctrl
        t.setCtrl(t.capacity - 1, (byte) 7);
        assertEquals((byte) 7, t.ctrl[2 * t.capacity - 1]);
    }

    @Test
    public void testMatchOperations()
    {
        SwissTable t = new SwissTable(0, true);
        putRaw(t, "a", 1);
        int full = t.nextFull(0);
        int pos = full & ~7;
        int b = full - pos;
        long bit = 1L << (8 * b + 7);
        byte h2 = (byte) (SwissTable.hash("a") & 0x7F);
        long w = t.word(pos);
        // matchH2 has no false negatives: the true match is always flagged
        assertTrue((SwissTable.matchH2(w, SwissTable.broadcastH2(h2)) & bit) != 0);
        boolean found = false;
        long m = SwissTable.matchH2(w, SwissTable.broadcastH2(h2));
        while (m != 0)
        {
            found |= SwissTable.lowestFlagByte(m) == b;
            m &= m - 1;
        }
        assertTrue(found);
        // with no other full slot, the empty and free masks agree exactly
        assertEquals(SwissTable.matchEmptyOrDeleted(w), SwissTable.matchEmpty(w));
        assertEquals(bit, SwissTable.matchFull(w));
        // the other half of the group is all EMPTY
        long w2 = t.word(pos ^ 8);
        assertEquals(0, SwissTable.matchFull(w2));
        assertEquals(SwissTable.MSBS, SwissTable.matchEmpty(w2));
        // DELETED is free but not EMPTY
        SwissTable t2 = new SwissTable(0, false);
        t2.setCtrl(2, SwissTable.DELETED);
        long dBit = 1L << (8 * 2 + 7);
        long wd = t2.word(0);
        assertEquals(0, SwissTable.matchEmpty(wd) & dBit);
        assertTrue((SwissTable.matchEmptyOrDeleted(wd) & dBit) != 0);
        assertEquals(0, SwissTable.matchFull(wd) & dBit);
    }

    @Test
    public void testFindAndErase()
    {
        SwissTable t = new SwissTable(0, true);
        putRaw(t, "a", 1);
        putRaw(t, "b", 2);
        putRaw(t, "c", 3);
        t.checkInvariants();

        assertTrue(t.find("a", SwissTable.hash("a")) >= 0);
        assertTrue(t.find("b", SwissTable.hash("b")) >= 0);
        assertTrue(t.find("c", SwissTable.hash("c")) >= 0);
        assertEquals(-1, t.find("z", SwissTable.hash("z")));

        int idx = t.find("b", SwissTable.hash("b"));
        Object oldVal = t.valAt(idx);
        assertEquals(2, oldVal);
        t.erase(idx);
        t.checkInvariants();
        assertEquals(2, t.size);
        assertEquals(-1, t.find("b", SwissTable.hash("b")));
        assertTrue(t.find("a", SwissTable.hash("a")) >= 0);
        assertTrue(t.find("c", SwissTable.hash("c")) >= 0);
    }

    @Test
    public void testInsertReuseOfDeletedSlotDoesNotConsumeGrowth()
    {
        SwissTable t = new SwissTable(0, true);
        // fill exactly the growth budget of a 16-slot table (14 elements)
        for (int i = 0; i < SwissTable.growth(16); i++)
        {
            putRaw(t, i, i);
        }
        assertEquals(SwissTable.growth(16), t.size);
        assertEquals(0, t.growthLeft);

        int idx = t.find(3, SwissTable.hash(3));
        t.erase(idx);
        t.checkInvariants();

        // slot was turned into EMPTY or DELETED; either way inserting again
        // must not overflow the budget bookkeeping
        putRaw(t, 1000, 1000);
        t.checkInvariants();
        assertEquals(SwissTable.growth(16), t.size);
    }

    @Test
    public void testChurnWithTombstones()
    {
        SwissTable t = new SwissTable(0, true);
        Set<Integer> live = new HashSet<>();
        Random rnd = new Random(7);
        for (int i = 0; i < 20000; i++)
        {
            int k = rnd.nextInt(200);
            int h = SwissTable.hash(k);
            int r = t.findOrPrepareInsert(k, h);
            if (r >= 0)
            {
                t.erase(r);
                live.remove(k);
            }
            else
            {
                t.insertAt(~r, k, k, h);
                live.add(k);
            }
            t.checkInvariants();
        }
        assertEquals(live.size(), t.size);
        // keys 0..199 need capacity 256 to fit at load factor 7/8, and never
        // more: the churn must have grown the table 16 -> 32 -> ... -> 256
        assertEquals(256, t.capacity);
        for (int k : live)
        {
            int idx = t.find(k, SwissTable.hash(k));
            assertTrue(idx >= 0);
            assertEquals(k, t.valAt(idx));
        }
    }

    @Test
    public void testGrowthFromMinCapacity()
    {
        SwissTable t = new SwissTable(0, true);
        assertEquals(16, t.capacity);
        Map<Object, Object> ref = new HashMap<>();
        for (int i = 0; i < 5000; i++)
        {
            putRaw(t, i, i);
            ref.put(i, i);
            t.checkInvariants();
        }
        assertEquals(ref.size(), t.size);
        for (Object k : ref.keySet())
        {
            int idx = t.find(k, SwissTable.hash(k));
            assertTrue(idx >= 0);
            assertEquals(k, t.valAt(idx));
        }
        assertTrue(t.capacity >= 4096);
    }

    @Test
    public void testBadHashCodeKeys()
    {
        SwissTable t = new SwissTable(0, true);
        // every key collides in H1 and H2: probe chains must still terminate
        for (int i = 0; i < 100; i++)
        {
            putRaw(t, new BadHash(i), i);
        }
        t.checkInvariants();
        assertEquals(100, t.size);
        for (int i = 0; i < 100; i++)
        {
            int idx = t.find(new BadHash(i), SwissTable.hash(new BadHash(i)));
            assertTrue(idx >= 0);
            assertEquals(i, t.valAt(idx));
        }
        assertEquals(-1, t.find(new BadHash(1000), SwissTable.hash(new BadHash(1000))));
    }

    @Test
    public void testClear()
    {
        SwissTable t = new SwissTable(100, true);
        int cap = t.capacity;
        for (int i = 0; i < 100; i++)
        {
            putRaw(t, i, i);
        }
        int modCount = t.modCount;
        t.clear();
        assertEquals(0, t.size);
        assertEquals(cap, t.capacity);
        assertEquals(SwissTable.growth(cap), t.growthLeft);
        assertEquals(modCount + 1, t.modCount);
        t.checkInvariants();
        assertEquals(-1, t.find(0, SwissTable.hash(0)));
        putRaw(t, 0, 0);
        assertEquals(1, t.size);
    }

    @Test
    public void testNextFull()
    {
        SwissTable t = new SwissTable(0, false);
        putRaw(t, "a", null);
        putRaw(t, "b", null);
        putRaw(t, "c", null);
        int first = t.nextFull(0);
        int second = t.nextFull(first + 1);
        int third = t.nextFull(second + 1);
        assertTrue(first >= 0 && second > first && third > second);
        assertEquals(-1, t.nextFull(third + 1));
        // negative start behaves as zero
        assertEquals(first, t.nextFull(-100));
    }

    @Test
    public void testCapacityFor()
    {
        assertEquals(16, SwissTable.capacityFor(0));
        assertEquals(16, SwissTable.capacityFor(14));
        assertEquals(32, SwissTable.capacityFor(15));
        assertEquals(32, SwissTable.capacityFor(28));
        assertEquals(64, SwissTable.capacityFor(29));
        assertEquals(128, SwissTable.capacityFor(112));
        assertEquals(256, SwissTable.capacityFor(113));
    }

    @Test
    public void testSetModeTableHasNoValues()
    {
        SwissTable t = new SwissTable(0, false);
        assertFalse(t.withValues);
        putRaw(t, "a", 99);
        assertTrue(t.find("a", SwissTable.hash("a")) >= 0);
        t.checkInvariants();
        // set tables keep one slot per position, no interleaved values
        assertEquals(t.capacity, t.slots.length);
        // writing a value on a set table must be a no-op
        t.setValAt(0, 99);
        assertNull(t.valAt(0));
    }
}
