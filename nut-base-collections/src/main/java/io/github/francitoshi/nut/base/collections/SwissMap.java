/*
 * Copyright (C) 2026 francitoshi@gmail.com
 * SPDX-License-Identifier: GPL-3.0-or-later
 * See LICENSE file in the project root for full license text.
 */
package io.github.francitoshi.nut.base.collections;

import java.util.AbstractMap;
import java.util.AbstractCollection;
import java.util.AbstractSet;
import java.util.Collection;
import java.util.Iterator;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * A {@link Map} backed by a Swiss table: an open-addressing hash table with
 * control bytes and 16-slot groups, the algorithm behind Abseil's
 * {@code flat_hash_map} and Rust's {@code hashbrown}. Lookup, insertion and
 * removal are typically faster and more cache friendly than
 * {@link java.util.HashMap}, at the cost of a pseudo-random iteration order.
 * <p>
 * Null keys are not supported ({@code NullPointerException}); {@code null}
 * values are allowed. Not thread safe; iterators are fail-fast.
 * <p>
 * JMH benchmarks on x86-64 (JDK 25) show that, against {@link java.util.HashMap},
 * {@code get} with an existing key and {@code put} are on par or faster from
 * ~100k entries on, while failed lookups run 1.2x&ndash;4x slower (a
 * {@link java.util.HashMap} miss is a single null-bucket check) and entry-set iteration
 * runs slower because of the per-entry view objects; results are
 * platform dependent, so measure before adopting.
 *
 * @param <K> the type of keys maintained by this map
 * @param <V> the type of mapped values
 * @author francitoshi@gmail.com
 */
public class SwissMap<K, V> extends AbstractMap<K, V>
{
    final SwissTable core;

    /**
     * Constructs a new, empty SwissMap.
     */
    public SwissMap()
    {
        this.core = new SwissTable(0, true);
    }

    /**
     * Constructs a new, empty SwissMap able to hold {@code expectedSize}
     * entries without resizing.
     *
     * @param expectedSize the expected number of entries
     */
    public SwissMap(int expectedSize)
    {
        if (expectedSize < 0)
        {
            throw new IllegalArgumentException("negative expectedSize: " + expectedSize);
        }
        this.core = new SwissTable(expectedSize, true);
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
    public V get(Object key)
    {
        Objects.requireNonNull(key);
        int idx = core.find(key, SwissTable.hash(key));
        return idx < 0 ? null : (V) core.valAt(idx);
    }

    @Override
    public V getOrDefault(Object key, V defaultValue)
    {
        Objects.requireNonNull(key);
        int idx = core.find(key, SwissTable.hash(key));
        return idx < 0 ? defaultValue : (V) core.valAt(idx);
    }

    @Override
    public boolean containsKey(Object key)
    {
        Objects.requireNonNull(key);
        return core.find(key, SwissTable.hash(key)) >= 0;
    }

    @Override
    public V put(K key, V value)
    {
        Objects.requireNonNull(key);
        int h = SwissTable.hash(key);
        int r = core.findOrPrepareInsert(key, h);
        if (r >= 0)
        {
            V old = (V) core.valAt(r);
            core.setValAt(r, value);
            return old;
        }
        core.insertAt(~r, key, value, h);
        return null;
    }

    @Override
    public V putIfAbsent(K key, V value)
    {
        Objects.requireNonNull(key);
        int h = SwissTable.hash(key);
        int r = core.findOrPrepareInsert(key, h);
        if (r >= 0)
        {
            V old = (V) core.valAt(r);
            if (old != null)
            {
                return old;
            }
            core.setValAt(r, value);
            return null;
        }
        core.insertAt(~r, key, value, h);
        return null;
    }

    @Override
    public V computeIfAbsent(K key, Function<? super K, ? extends V> mappingFunction)
    {
        Objects.requireNonNull(key);
        Objects.requireNonNull(mappingFunction);
        int h = SwissTable.hash(key);
        int r = core.findOrPrepareInsert(key, h);
        if (r >= 0)
        {
            V old = (V) core.valAt(r);
            if (old != null)
            {
                return old;
            }
        }
        V newValue = mappingFunction.apply(key);
        if (newValue == null)
        {
            return null;
        }
        if (r >= 0)
        {
            core.setValAt(r, newValue);
        }
        else
        {
            core.insertAt(~r, key, newValue, h);
        }
        return newValue;
    }

    @Override
    public V merge(K key, V value, BiFunction<? super V, ? super V, ? extends V> remappingFunction)
    {
        Objects.requireNonNull(key);
        Objects.requireNonNull(value);
        Objects.requireNonNull(remappingFunction);
        int h = SwissTable.hash(key);
        int r = core.findOrPrepareInsert(key, h);
        if (r >= 0)
        {
            V old = (V) core.valAt(r);
            V merged = old == null ? value : remappingFunction.apply(old, value);
            if (merged == null)
            {
                core.erase(r);
                return null;
            }
            core.setValAt(r, merged);
            return merged;
        }
        core.insertAt(~r, key, value, h);
        return value;
    }

    @Override
    public V remove(Object key)
    {
        Objects.requireNonNull(key);
        int idx = core.find(key, SwissTable.hash(key));
        if (idx < 0)
        {
            return null;
        }
        V old = (V) core.valAt(idx);
        core.erase(idx);
        return old;
    }

    @Override
    public boolean containsValue(Object value)
    {
        for (int i = core.nextFull(0); i >= 0; i = core.nextFull(i + 1))
        {
            Object v = core.valAt(i);
            if (value == v || (value != null && value.equals(v)))
            {
                return true;
            }
        }
        return false;
    }

    @Override
    public Set<Map.Entry<K, V>> entrySet()
    {
        return new EntrySet();
    }

    @Override
    public Set<K> keySet()
    {
        return new KeySet();
    }

    @Override
    public Collection<V> values()
    {
        return new Values();
    }

    private V removeMapping(Object key)
    {
        Objects.requireNonNull(key);
        int idx = core.find(key, SwissTable.hash(key));
        if (idx < 0)
        {
            return null;
        }
        V old = (V) core.valAt(idx);
        core.erase(idx);
        return old;
    }

    private final class EntryIterator extends SwissTableIterator<Map.Entry<K, V>>
    {
        EntryIterator()
        {
            attach(SwissMap.this.core);
        }

        @Override
        public Map.Entry<K, V> next()
        {
            int idx = nextIndex();
            return new MapEntry((K) core.keyAt(idx), idx);
        }
    }

    private final class KeyIterator extends SwissTableIterator<K>
    {
        KeyIterator()
        {
            attach(SwissMap.this.core);
        }

        @Override
        public K next()
        {
            return (K) core.keyAt(nextIndex());
        }
    }

    private final class ValueIterator extends SwissTableIterator<V>
    {
        ValueIterator()
        {
            attach(SwissMap.this.core);
        }

        @Override
        public V next()
        {
            return (V) core.valAt(nextIndex());
        }
    }

    /**
     * View entry that keeps its key and the slot it was seen at. The slot is
     * validated on every value access with a cheap identity check; when the
     * table was structurally modified the entry re-locates itself by key, so
     * it stays correct across resizes, rehashes and other changes.
     */
    private final class MapEntry implements Map.Entry<K, V>
    {
        final K key;
        int slot;

        MapEntry(K key, int slot)
        {
            this.key = key;
            this.slot = slot;
        }

        @Override
        public K getKey()
        {
            return key;
        }

        @Override
        public V getValue()
        {
            return (V) core.valAt(locate());
        }

        @Override
        public V setValue(V value)
        {
            int idx = locate();
            V old = (V) core.valAt(idx);
            core.setValAt(idx, value);
            return old;
        }

        /**
         * Returns the slot currently holding this key. If the cached slot no
         * longer holds it (resize, rehash, removal) the key is looked up
         * again. Since keys are unique, a slot reused by an equal key still
         * yields the correct mapping, so a plain identity check suffices.
         */
        private int locate()
        {
            int idx = slot;
            if (idx < 0 || core.keyAt(idx) != key)
            {
                idx = core.find(key, SwissTable.hash(key));
                if (idx < 0)
                {
                    throw new IllegalStateException("entry was removed: " + key);
                }
                slot = idx;
            }
            return idx;
        }

        @Override
        public boolean equals(Object o)
        {
            if (!(o instanceof Map.Entry))
            {
                return false;
            }
            Map.Entry<?, ?> e = (Map.Entry<?, ?>) o;
            return Objects.equals(key, e.getKey()) && Objects.equals(getValue(), e.getValue());
        }

        @Override
        public int hashCode()
        {
            return Objects.hashCode(key) ^ Objects.hashCode(getValue());
        }

        @Override
        public String toString()
        {
            return key + "=" + getValue();
        }
    }

    private final class EntrySet extends AbstractSet<Map.Entry<K, V>>
    {
        @Override
        public Iterator<Map.Entry<K, V>> iterator()
        {
            return new EntryIterator();
        }

        @Override
        public int size()
        {
            return core.size;
        }

        @Override
        public void clear()
        {
            SwissMap.this.clear();
        }

        @Override
        public boolean contains(Object o)
        {
            if (!(o instanceof Map.Entry))
            {
                return false;
            }
            Map.Entry<?, ?> e = (Map.Entry<?, ?>) o;
            Object key = e.getKey();
            if (key == null || !containsKey(key))
            {
                return false;
            }
            return Objects.equals(get(key), e.getValue());
        }

        @Override
        public boolean remove(Object o)
        {
            if (!(o instanceof Map.Entry))
            {
                return false;
            }
            Map.Entry<?, ?> e = (Map.Entry<?, ?>) o;
            Object key = e.getKey();
            if (key == null || !containsKey(key))
            {
                return false;
            }
            if (Objects.equals(get(key), e.getValue()))
            {
                removeMapping(key);
                return true;
            }
            return false;
        }
    }

    private final class KeySet extends AbstractSet<K>
    {
        @Override
        public Iterator<K> iterator()
        {
            return new KeyIterator();
        }

        @Override
        public int size()
        {
            return core.size;
        }

        @Override
        public void clear()
        {
            SwissMap.this.clear();
        }

        @Override
        public boolean contains(Object o)
        {
            return containsKey(o);
        }

        @Override
        public boolean remove(Object o)
        {
            Objects.requireNonNull(o);
            if (core.find(o, SwissTable.hash(o)) < 0)
            {
                return false;
            }
            removeMapping(o);
            return true;
        }
    }

    private final class Values extends AbstractCollection<V>
    {
        @Override
        public Iterator<V> iterator()
        {
            return new ValueIterator();
        }

        @Override
        public int size()
        {
            return core.size;
        }

        @Override
        public void clear()
        {
            SwissMap.this.clear();
        }

        @Override
        public boolean contains(Object o)
        {
            return containsValue(o);
        }
    }
}
