/*
 * Copyright (C) 2026 francitoshi@gmail.com
 * SPDX-License-Identifier: GPL-3.0-or-later
 * See LICENSE file in the project root for full license text.
 */
package io.github.francitoshi.nut.base.collections;

import java.util.ConcurrentModificationException;
import java.util.Iterator;
import java.util.NoSuchElementException;

/**
 * Base iterator walking the full slots of a {@link SwissTable}. Fail-fast:
 * any structural modification of the backing table (including a resize
 * triggered from the outside) invalidates the iterator.
 * <p>
 * {@link #remove()} erases the last returned slot in place; erasing never
 * moves other elements, so iteration can safely continue afterwards.
 *
 * @param <T> the type returned by {@link #next()}
 */
abstract class SwissTableIterator<T> implements Iterator<T>
{
    SwissTable core;
    int expectedModCount;
    int next;
    int last;

    /**
     * Binds the iterator to a table. Called from subclass constructors after
     * {@code super()}, since referencing an outer field is not allowed in
     * the {@code super(...)} argument list.
     *
     * @param core the table to walk
     */
    final void attach(SwissTable core)
    {
        this.core = core;
        this.expectedModCount = core.modCount;
        this.next = core.nextFull(0);
        this.last = -1;
    }

    final void checkForComodification()
    {
        if (core.modCount != expectedModCount)
        {
            throw new ConcurrentModificationException();
        }
    }

    /**
     * Advances to the next full slot and returns its index.
     *
     * @return the index of the next full slot
     */
    final int nextIndex()
    {
        checkForComodification();
        if (next < 0)
        {
            throw new NoSuchElementException();
        }
        int idx = next;
        last = idx;
        next = core.nextFull(idx + 1);
        return idx;
    }

    @Override
    public final boolean hasNext()
    {
        return next >= 0;
    }

    @Override
    public final void remove()
    {
        checkForComodification();
        if (last < 0)
        {
            throw new IllegalStateException();
        }
        core.erase(last);
        last = -1;
        expectedModCount = core.modCount;
    }
}
