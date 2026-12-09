/*
 * Copyright (C) 2026 francitoshi@gmail.com
 * SPDX-License-Identifier: GPL-3.0-or-later
 * See LICENSE file in the project root for full license text.
 */
package io.github.francitoshi.nut.base.collections;

import java.util.AbstractSet;
import java.util.Iterator;
import java.util.Objects;

/**
 * A {@link java.util.Set} backed by a Swiss table: an open-addressing hash
 * table with control bytes and 16-slot groups, the algorithm behind Abseil's
 * {@code flat_hash_set} and Rust's {@code hashbrown}. Typically faster and
 * more cache friendly than {@link java.util.HashSet}, at the cost of a
 * pseudo-random iteration order.
 * <p>
 * Null elements are not supported ({@code NullPointerException}). Not thread
 * safe; iterators are fail-fast.
 * <p>
 * JMH benchmarks on x86-64 (JDK 25) show that, against {@link java.util.HashSet},
 * {@code contains} with a present element is on par or faster from ~100k
 * elements on (up to ~2x faster) and set iteration is faster, while failed
 * lookups run 1.2x&ndash;4x slower (a {@link java.util.HashSet} miss is a single
 * null-bucket check); results are platform dependent, so measure before
 * adopting.
 *
 * @param <K> the type of elements maintained by this set
 * @author francitoshi@gmail.com
 */
public class SwissSet<K> extends AbstractSet<K>
{
    final SwissTable core;

    /**
     * Constructs a new, empty SwissSet.
     */
    public SwissSet()
    {
        this.core = new SwissTable(0, false);
    }

    /**
     * Constructs a new, empty SwissSet able to hold {@code expectedSize}
     * elements without resizing.
     *
     * @param expectedSize the expected number of elements
     */
    public SwissSet(int expectedSize)
    {
        if (expectedSize < 0)
        {
            throw new IllegalArgumentException("negative expectedSize: " + expectedSize);
        }
        this.core = new SwissTable(expectedSize, false);
    }

    @Override
    public int size()
    {
        return core.size;
    }

    @Override
    public void clear()
    {
        core.clear();
    }

    @Override
    public boolean add(K k)
    {
        Objects.requireNonNull(k);
        int h = SwissTable.hash(k);
        int r = core.findOrPrepareInsert(k, h);
        if (r >= 0)
        {
            return false;
        }
        core.insertAt(~r, k, null, h);
        return true;
    }

    @Override
    public boolean contains(Object k)
    {
        Objects.requireNonNull(k);
        return core.find(k, SwissTable.hash(k)) >= 0;
    }

    @Override
    public boolean remove(Object k)
    {
        Objects.requireNonNull(k);
        int idx = core.find(k, SwissTable.hash(k));
        if (idx < 0)
        {
            return false;
        }
        core.erase(idx);
        return true;
    }

    @Override
    public Iterator<K> iterator()
    {
        return new SetIterator();
    }

    private final class SetIterator extends SwissTableIterator<K>
    {
        SetIterator()
        {
            attach(SwissSet.this.core);
        }

        @Override
        public K next()
        {
            return (K) core.keyAt(nextIndex());
        }
    }
}
