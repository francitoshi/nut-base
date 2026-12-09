/*
 * Copyright (C) 2026 francitoshi@gmail.com
 * SPDX-License-Identifier: GPL-3.0-or-later
 * See LICENSE file in the project root for full license text.
 */
package io.github.francitoshi.nut.base.collections;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * Open-addressing hash table using control bytes and 16-slot groups: the
 * algorithm behind Abseil's {@code flat_hash_map} and Rust's {@code hashbrown}.
 * <p>
 * Every slot has one control byte stored in {@code ctrl}:
 * <ul>
 * <li>{@link #EMPTY} ({@code 0x80}): the slot was never used,</li>
 * <li>{@link #DELETED} ({@code 0xFE}): tombstone,</li>
 * <li>any non-negative byte: the slot is full and the byte holds the low 7
 * bits ({@code H2}) of the key's hash.</li>
 * </ul>
 * Since {@code EMPTY} and {@code DELETED} both have their high bit set, the
 * sign of the byte distinguishes "free" from "full" with a single comparison.
 * <p>
 * The first {@link #GROUP} bytes are cloned at the end of {@code ctrl}, so a
 * group window starting at any position can be scanned without bounds checks
 * and still see the wrap-around correctly.
 * <p>
 * Keys and values live in a single interleaved array ({@code slots}: key at
 * {@code 2i} and value at {@code 2i + 1} for maps, key at {@code i} for
 * sets), so that touching a slot loads one cache line instead of two, like
 * the entry nodes of {@link java.util.HashMap}.
 * <p>
 * Groups are processed with SWAR (SIMD within a register): each 8-byte half
 * of a group is loaded with a single unaligned little-endian read through a
 * {@link VarHandle} byte-array view, and all 8 control bytes are compared in
 * parallel with a handful of arithmetic operations, exactly as the portable
 * fallback of hashbrown does. Group matches are kept as a sparse 64-bit mask
 * where bit {@code 8*b + 7} corresponds to byte {@code b}, so a match is
 * located with {@code Long.numberOfTrailingZeros(mask) >>> 3}.
 * <p>
 * This relies on the platform supporting unaligned 8-byte loads (x86-64 and
 * AArch64 do, as does the JVM Unsafe backend they use), the same assumption
 * Abseil makes with {@code memcpy} loads.
 * <p>
 * Not thread safe. Null keys are not supported; values may be {@code null}.
 */
final class SwissTable
{
    static final int GROUP = 16;
    /** 1000 0000: empty slot, never used (or safely released). */
    static final byte EMPTY = (byte) 0x80;
    /** 1111 1110: tombstone. */
    static final byte DELETED = (byte) 0xFE;
    static final int MIN_CAP = 16;
    static final int MAX_CAP = 1 << 30;

    /** 0x01 in every byte: spreads a 7-bit tag across all 8 lanes. */
    private static final long LSBS = 0x0101010101010101L;
    /** 0x80 in every byte: keeps only the high bit of each lane. */
    static final long MSBS = 0x8080808080808080L;
    /** Unaligned 8-byte little-endian loads from a byte array. */
    private static final VarHandle WORD_HANDLE = MethodHandles
            .byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN)
            .withInvokeExactBehavior();

    final boolean withValues;
    byte[] ctrl;
    /** Interleaved keys/values: key at 2i and value at 2i+1, or key at i. */
    Object[] slots;
    int capacity;
    int mask;
    int size;
    int growthLeft;
    int modCount;

    /**
     * Creates a table able to hold {@code expectedSize} elements without
     * growing.
     *
     * @param expectedSize the expected number of elements
     * @param withValues   {@code true} to interleave the values in the slots
     *                     array (Map), or {@code false} for a set-only table
     */
    SwissTable(int expectedSize, boolean withValues)
    {
        if (expectedSize < 0)
        {
            throw new IllegalArgumentException("negative expectedSize: " + expectedSize);
        }
        this.withValues = withValues;
        this.capacity = capacityFor(expectedSize);
        this.mask = capacity - 1;
        this.ctrl = new byte[capacity + GROUP];
        Arrays.fill(this.ctrl, EMPTY);
        this.slots = new Object[withValues ? capacity << 1 : capacity];
        this.size = 0;
        this.growthLeft = growth(capacity);
    }

    /**
     * Applies the MurmurHash3 32-bit finalizer (fmix32) to spread the often
     * poor distribution of {@code hashCode()}.
     *
     * @param k the (non-null) key
     * @return the finalized hash
     */
    static int hash(Object k)
    {
        int h = k.hashCode();
        h ^= h >>> 16;
        h *= 0x85ebca6b;
        h ^= h >>> 13;
        h *= 0xc2b2ae35;
        h ^= h >>> 16;
        return h;
    }

    /**
     * Number of EMPTY slots that may be consumed before the table must
     * rehash: {@code cap - cap/8} (load factor 7/8).
     *
     * @param capacity the capacity
     * @return the growth budget of that capacity
     */
    static int growth(int capacity)
    {
        return capacity - (capacity >> 3);
    }

    /**
     * Smallest power of two in {@code [MIN_CAP, MAX_CAP]} whose growth budget
     * covers {@code expectedSize}.
     *
     * @param expectedSize the expected number of elements
     * @return the capacity to allocate
     */
    static int capacityFor(int expectedSize)
    {
        int capacity = MIN_CAP;
        while (capacity < MAX_CAP && growth(capacity) < expectedSize)
        {
            capacity <<= 1;
        }
        return capacity;
    }

    /**
     * Writes a control byte, keeping the cloned bytes at the end of
     * {@code ctrl} in sync so every group window reads consistent data.
     *
     * @param i the slot index
     * @param v the control byte to store
     */
    void setCtrl(int i, byte v)
    {
        ctrl[i] = v;
        ctrl[((i - GROUP) & mask) + GROUP] = v;
    }

    /**
     * The key stored at the given slot.
     *
     * @param idx the slot index
     * @return the key, or null if the slot is free
     */
    Object keyAt(int idx)
    {
        return withValues ? slots[idx << 1] : slots[idx];
    }

    /**
     * The value stored at the given slot.
     *
     * @param idx the slot index
     * @return the value, or null for set-only tables
     */
    Object valAt(int idx)
    {
        return withValues ? slots[(idx << 1) + 1] : null;
    }

    /**
     * Writes the value stored at the given slot.
     *
     * @param idx the slot index
     * @param v   the value
     */
    void setValAt(int idx, Object v)
    {
        if (withValues)
        {
            slots[(idx << 1) + 1] = v;
        }
    }

    /**
     * Reads the 8 control bytes starting at byte offset {@code pos} as a
     * single little-endian long. {@code pos} is arbitrary (not 8-aligned):
     * the platform must support unaligned loads.
     *
     * @param pos the byte offset, in {@code [0, capacity - 1]}
     * @return the group half as a long, byte {@code i} in bits {@code 8i..8i+7}
     */
    long word(int pos)
    {
        return (long) WORD_HANDLE.get(ctrl, pos);
    }

    /**
     * Spreads a 7-bit tag into all 8 lanes: byte {@code i} of the result is
     * {@code h2}.
     *
     * @param h2 the tag, in {@code [0, 127]}
     * @return the broadcast tag
     */
    static long broadcastH2(byte h2)
    {
        return LSBS * (h2 & 0xFF);
    }

    /**
     * SWAR match of the broadcast tag: bit {@code 8i + 7} is set when byte
     * {@code i} of {@code word} equals the tag. May produce rare false
     * positives (never false negatives); callers compare keys anyway.
     *
     * @param word        the group half
     * @param h2Broadcast the broadcast tag, as produced by
     *                    {@link #broadcastH2}
     * @return the sparse match flags
     */
    static long matchH2(long word, long h2Broadcast)
    {
        long x = word ^ h2Broadcast;
        return (x - LSBS) & ~x & MSBS;
    }

    /**
     * SWAR match of EMPTY: bit {@code 8i + 7} is set when byte {@code i} is
     * {@code 0x80} (high bit set, second bit clear). Exact.
     *
     * @param word the group half
     * @return the sparse match flags
     */
    static long matchEmpty(long word)
    {
        return word & ~(word << 6) & MSBS;
    }

    /**
     * SWAR match of EMPTY-or-DELETED: bit {@code 8i + 7} is set when byte
     * {@code i} has its high bit set (the slot is free). Exact.
     *
     * @param word the group half
     * @return the sparse match flags
     */
    static long matchEmptyOrDeleted(long word)
    {
        return word & MSBS;
    }

    /**
     * SWAR match of full slots: bit {@code 8i + 7} is set when byte {@code i}
     * has its high bit clear (the slot holds a key). Exact.
     *
     * @param word the group half
     * @return the sparse match flags
     */
    static long matchFull(long word)
    {
        return ~word & MSBS;
    }

    /**
     * Byte index within a group half of the lowest flagged byte of a sparse
     * mask, in {@code [0, 7]}.
     *
     * @param flags a non-zero sparse mask
     * @return the index of its lowest set byte
     */
    static int lowestFlagByte(long flags)
    {
        return Long.numberOfTrailingZeros(flags) >>> 3;
    }

    /**
     * Finds the slot holding {@code key} using the finalized hash {@code h}.
     * The probe walks whole group windows with triangular spacing and stops
     * as soon as a group contains an EMPTY byte: the key cannot live beyond
     * that point.
     *
     * @param key the (non-null) key to look for
     * @param h   the finalized hash of the key
     * @return the slot index, or -1 if the key is absent
     */
    int find(Object key, int h)
    {
        long h2w = broadcastH2((byte) (h & 0x7F));
        int pos = (h >>> 7) & mask;
        int step = 0;
        while (true)
        {
            long w0 = word(pos);
            long w1 = word(pos + 8);
            long m0 = matchH2(w0, h2w);
            while (m0 != 0)
            {
                int idx = (pos + lowestFlagByte(m0)) & mask;
                Object k = keyAt(idx);
                if (k == key || key.equals(k))
                {
                    return idx;
                }
                m0 &= m0 - 1;
            }
            long m1 = matchH2(w1, h2w);
            while (m1 != 0)
            {
                int idx = (pos + 8 + lowestFlagByte(m1)) & mask;
                Object k = keyAt(idx);
                if (k == key || key.equals(k))
                {
                    return idx;
                }
                m1 &= m1 - 1;
            }
            if (matchEmpty(w0) != 0 || matchEmpty(w1) != 0)
            {
                return -1;
            }
            step += GROUP;
            pos = (pos + step) & mask;
        }
    }

    /**
     * Single-probe lookup used before inserting. Probes exactly once and
     * either finds the key or remembers the first EMPTY-or-DELETED slot as
     * the insertion candidate.
     *
     * @param key the (non-null) key to look for
     * @param h   the finalized hash of the key
     * @return the slot index of the key if it exists, or {@code ~idx} where
     *         {@code idx} is the slot where it should be inserted
     */
    int findOrPrepareInsert(Object key, int h)
    {
        long h2w = broadcastH2((byte) (h & 0x7F));
        int pos = (h >>> 7) & mask;
        int step = 0;
        int candidate = -1;
        while (true)
        {
            long w0 = word(pos);
            long w1 = word(pos + 8);
            long m0 = matchH2(w0, h2w);
            while (m0 != 0)
            {
                int idx = (pos + lowestFlagByte(m0)) & mask;
                Object k = keyAt(idx);
                if (k == key || key.equals(k))
                {
                    return idx;
                }
                m0 &= m0 - 1;
            }
            long m1 = matchH2(w1, h2w);
            while (m1 != 0)
            {
                int idx = (pos + 8 + lowestFlagByte(m1)) & mask;
                Object k = keyAt(idx);
                if (k == key || key.equals(k))
                {
                    return idx;
                }
                m1 &= m1 - 1;
            }
            if (candidate < 0)
            {
                long mv = matchEmptyOrDeleted(w0);
                if (mv != 0)
                {
                    candidate = (pos + lowestFlagByte(mv)) & mask;
                }
                else
                {
                    mv = matchEmptyOrDeleted(w1);
                    if (mv != 0)
                    {
                        candidate = (pos + 8 + lowestFlagByte(mv)) & mask;
                    }
                }
            }
            if (matchEmpty(w0) != 0 || matchEmpty(w1) != 0)
            {
                break;
            }
            step += GROUP;
            pos = (pos + step) & mask;
        }
        return ~candidate;
    }

    /**
     * Like the insert probe, but without comparing keys: returns the first
     * EMPTY-or-DELETED slot found. Used when placing keys into a freshly
     * resized table, where no key can be a duplicate.
     *
     * @param h the finalized hash of the key
     * @return the slot index to place the key at
     */
    int findFirstNonFull(int h)
    {
        int pos = (h >>> 7) & mask;
        int step = 0;
        while (true)
        {
            long mv = matchEmptyOrDeleted(word(pos));
            if (mv != 0)
            {
                return (pos + lowestFlagByte(mv)) & mask;
            }
            mv = matchEmptyOrDeleted(word(pos + 8));
            if (mv != 0)
            {
                return (pos + 8 + lowestFlagByte(mv)) & mask;
            }
            step += GROUP;
            pos = (pos + step) & mask;
        }
    }

    /**
     * Places a key (and optionally its value) at the given slot, consuming
     * growth budget when the slot is EMPTY. If the budget is exhausted the
     * table rehashes (or doubles) first, and the slot is recomputed on the
     * new table; callers must not reuse a previously returned index.
     * Reusing a DELETED slot does not consume growth budget.
     *
     * @param idx the target slot, as returned by {@code ~findOrPrepareInsert}
     *            or {@link #findFirstNonFull}
     * @param key the (non-null) key to store
     * @param val the value to store, or null for sets
     * @param h   the finalized hash of the key
     */
    void insertAt(int idx, Object key, Object val, int h)
    {
        if (ctrl[idx] == EMPTY)
        {
            if (growthLeft == 0)
            {
                rehashOrGrow();
                idx = findFirstNonFull(h);
            }
            growthLeft--;
        }
        setCtrl(idx, (byte) (h & 0x7F));
        if (withValues)
        {
            slots[idx << 1] = key;
            slots[(idx << 1) + 1] = val;
        }
        else
        {
            slots[idx] = key;
        }
        size++;
        modCount++;
    }

    /**
     * Removes the entry stored at {@code idx}. The slot is turned back into
     * EMPTY when doing so cannot break probe chains (no 16-slot window
     * containing it is completely full), otherwise a DELETED tombstone is
     * left behind.
     *
     * @param idx the slot to erase
     */
    void erase(int idx)
    {
        // Number of consecutive non-EMPTY slots that end at idx-1: the group
        // covering idx-16..idx-1, counting flagged-free bytes from its end.
        int p = (idx - GROUP) & mask;
        long e0 = matchEmpty(word(p));
        long e1 = matchEmpty(word(p + 8));
        int before;
        if (e1 != 0)
        {
            before = Long.numberOfLeadingZeros(e1) >>> 3;
        }
        else
        {
            // no EMPTY in the near half: e0 contributes 8 when it is all
            // non-EMPTY too (numberOfLeadingZeros(0) = 64 -> 8)
            before = 8 + (Long.numberOfLeadingZeros(e0) >>> 3);
        }
        // Number of consecutive non-EMPTY slots that start at idx.
        long a0 = matchEmpty(word(idx));
        long a1 = matchEmpty(word(idx + 8));
        int after;
        if (a0 != 0)
        {
            after = lowestFlagByte(a0);
        }
        else
        {
            after = 8 + (Long.numberOfTrailingZeros(a1) >>> 3);
        }
        if (before + after < GROUP)
        {
            setCtrl(idx, EMPTY);
            growthLeft++;
        }
        else
        {
            setCtrl(idx, DELETED);
        }
        if (withValues)
        {
            slots[idx << 1] = null;
            slots[(idx << 1) + 1] = null;
        }
        else
        {
            slots[idx] = null;
        }
        size--;
        modCount++;
    }

    /**
     * Empties the table keeping its current capacity: all control bytes go
     * back to EMPTY and the slots array is nulled out for the GC.
     */
    void clear()
    {
        Arrays.fill(ctrl, EMPTY);
        Arrays.fill(slots, null);
        size = 0;
        growthLeft = growth(capacity);
        modCount++;
    }

    /**
     * Index of the first full slot at or after {@code from}, or -1. Empty
     * group halves are skipped a whole word at a time.
     *
     * @param from the index to start scanning at
     * @return the first full slot index, or -1 if there is none
     */
    int nextFull(int from)
    {
        int i = Math.max(from, 0);
        while (i < capacity)
        {
            int pos = i & ~7;
            long full = matchFull(word(pos));
            if (pos < i)
            {
                // partial word: ignore the slots before the requested start
                full >>>= 8 * (i - pos);
            }
            if (full != 0)
            {
                int idx = i + lowestFlagByte(full);
                // flags past the end of the table come from the cloned bytes
                // of the last group window; they mean there is nothing left
                return idx < capacity ? idx : -1;
            }
            i = pos + 8;
        }
        return -1;
    }

    /**
     * Number of stored elements.
     *
     * @return the size
     */
    int size()
    {
        return size;
    }

    private void rehashOrGrow()
    {
        // Many tombstones: rehash at the same size to squeeze them out.
        // Otherwise double the capacity.
        resize((long) size * 32L <= (long) capacity * 25L ? capacity : capacity * 2);
    }

    private void resize(int newCapacity)
    {
        byte[] oldCtrl = ctrl;
        Object[] oldSlots = slots;
        int oldCapacity = capacity;

        capacity = newCapacity;
        mask = newCapacity - 1;
        ctrl = new byte[newCapacity + GROUP];
        Arrays.fill(ctrl, EMPTY);
        slots = new Object[withValues ? newCapacity << 1 : newCapacity];

        for (int i = 0; i < oldCapacity; i++)
        {
            if (oldCtrl[i] >= 0)
            {
                Object key;
                Object val;
                if (withValues)
                {
                    key = oldSlots[i << 1];
                    val = oldSlots[(i << 1) + 1];
                }
                else
                {
                    key = oldSlots[i];
                    val = null;
                }
                int h = hash(key);
                int idx = findFirstNonFull(h);
                setCtrl(idx, (byte) (h & 0x7F));
                if (withValues)
                {
                    slots[idx << 1] = key;
                    slots[(idx << 1) + 1] = val;
                }
                else
                {
                    slots[idx] = key;
                }
            }
        }
        growthLeft = growth(capacity) - size;
        modCount++;
    }

    /**
     * Validates the structural invariants of the table. Intended for tests.
     *
     * @throws AssertionError if any invariant is broken
     */
    void checkInvariants()
    {
        // 1. capacity is a power of two >= 16 and mask = capacity - 1.
        if (capacity < MIN_CAP || Integer.bitCount(capacity) != 1)
        {
            throw new AssertionError("capacity is not a power of two >= 16: " + capacity);
        }
        if (mask != capacity - 1)
        {
            throw new AssertionError("mask does not match capacity: " + mask);
        }
        // 2. ctrl length and cloned bytes.
        if (ctrl.length != capacity + GROUP)
        {
            throw new AssertionError("ctrl length is " + ctrl.length + " expected " + (capacity + GROUP));
        }
        for (int j = 0; j < GROUP; j++)
        {
            if (ctrl[capacity + j] != ctrl[j])
            {
                throw new AssertionError("cloned byte mismatch at " + j);
            }
        }
        if (slots.length != (withValues ? capacity << 1 : capacity))
        {
            throw new AssertionError("slots length does not match capacity");
        }
        // 3, 4, 5 and 7 in a single pass.
        int full = 0;
        int deleted = 0;
        for (int i = 0; i < capacity; i++)
        {
            if (ctrl[i] >= 0)
            {
                full++;
                Object key = keyAt(i);
                if (key == null)
                {
                    throw new AssertionError("full slot " + i + " without key");
                }
                // 7. control byte holds the H2 tag of the stored key.
                if (ctrl[i] != (hash(key) & 0x7F))
                {
                    throw new AssertionError("stale H2 tag at slot " + i);
                }
            }
            else
            {
                if (keyAt(i) != null)
                {
                    throw new AssertionError("free slot " + i + " holding a key");
                }
                if (ctrl[i] == DELETED)
                {
                    deleted++;
                }
            }
        }
        // 4. size counts the full slots.
        if (size != full)
        {
            throw new AssertionError("size " + size + " does not match full slots " + full);
        }
        // 5. growth budget accounting.
        if (growthLeft != growth(capacity) - size - deleted)
        {
            throw new AssertionError("growthLeft " + growthLeft + " does not match "
                    + growth(capacity) + " - " + size + " - " + deleted);
        }
        // 6. every full slot is reachable through find, and 8. there is always
        // at least one EMPTY so probes terminate.
        for (int i = nextFull(0); i >= 0; i = nextFull(i + 1))
        {
            if (find(keyAt(i), hash(keyAt(i))) != i)
            {
                throw new AssertionError("key at slot " + i + " is not findable");
            }
        }
        boolean hasEmpty = false;
        for (int i = 0; i < capacity && !hasEmpty; i++)
        {
            hasEmpty = ctrl[i] == EMPTY;
        }
        if (!hasEmpty)
        {
            throw new AssertionError("table without any EMPTY slot");
        }
    }
}
