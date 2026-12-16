package io.github.adamw7.tools.data.structure;

import java.util.AbstractCollection;
import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.Collection;
import java.util.ConcurrentModificationException;
import java.util.Iterator;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.function.IntFunction;

import io.github.adamw7.tools.data.structure.internal.DoubleHashing;
import io.github.adamw7.tools.data.structure.internal.Primes;

/**
 * A {@link Map} using open addressing with double hashing: entries live directly
 * in prime-sized arrays and a removal leaves a tombstone behind. Before an
 * insert would load the table past {@link DoubleHashing#MAX_LOAD_FACTOR} &mdash;
 * counting tombstones, which lengthen probe chains as live entries do &mdash; it
 * is rehashed, growing only when the live entries need the room.
 *
 * <p>Keys, values and the keys' hash codes live in parallel arrays rather than in a
 * node object per entry, so a slot costs two references and an {@code int}, and an
 * entry allocates nothing of its own. The stored hash spares a rehash from asking
 * every key for its hash again, and a probe from calling {@code equals} on a key
 * that cannot match:
 * a removal keeps the key in its slot and marks the value with a private sentinel,
 * which is what lets a later put of the same key revive that slot in place. The
 * {@link Entry entries} the views hand out are made on demand by the iterator.
 *
 * <p>It extends {@link AbstractMap}, so {@code equals}, {@code hashCode} and
 * {@code toString} are the ones {@link Map} specifies over {@link #entrySet()} —
 * a map holding the same entries as a {@link java.util.HashMap} compares equal
 * to it.
 *
 * <p>{@code null} values are stored faithfully; {@code null} <em>keys</em> are
 * not supported. Per the {@code Map} contract {@link #put} rejects one with a
 * {@link NullPointerException}, while {@link #containsKey}, {@link #get} and
 * {@link #remove} simply answer {@code false}/{@code null} for a key the map
 * cannot hold.
 *
 * <p>The iterators of all three views are <em>fail-fast</em>: a structural
 * modification made through anything but the iterator's own {@code remove()}
 * makes the next {@code next()} or {@code remove()} throw
 * {@link ConcurrentModificationException}. That is a best-effort check, so it
 * must not be relied on for correctness. Not thread-safe.
 */
public class OpenAddressingMap<K, V> extends AbstractMap<K, V> {

	static final int DEFAULT_SIZE = DoubleHashing.DEFAULT_SIZE;
	int prime;

	/**
	 * Marks a tombstone in {@link #values}: the slot's key stays put so the same key can
	 * revive it, but the entry is gone. Private, so no caller can store it as a value.
	 */
	private static final Object REMOVED = new Object();

	/** The key of each slot; {@code null} for a slot never used. */
	private Object[] keys;

	/** The value of each slot, or {@link #REMOVED} for a tombstone. */
	private Object[] values;

	/** The {@code hashCode} of each slot's key, kept from when it was put. */
	private int[] hashes;

	protected int size;

	/** The slots no longer empty: the live entries plus the tombstones among them. */
	private int occupied;

	/**
	 * Counts the structural modifications — an insertion, a removal, a rehash or a
	 * clear, but not the overwrite of an existing key — so the view iterators can
	 * tell that the table changed underneath them.
	 */
	private int modCount;

	public OpenAddressingMap(int size) {
		initArray(size);
	}

	private void initArray(int size) {
		int newSize = DoubleHashing.tableSize(size);
		keys = new Object[newSize];
		values = new Object[newSize];
		hashes = new int[newSize];
		prime = Primes.findMaxSmallerThan(newSize);
		occupied = 0;
	}

	public OpenAddressingMap() {
		this(DEFAULT_SIZE);
	}

	@Override
	public int size() {
		return size;
	}

	@Override
	public boolean isEmpty() {
		return size() == 0;
	}

	/** The current backing-array length; exposed for tests that assert growth behaviour. */
	int capacity() {
		return keys.length;
	}

	@Override
	public boolean containsKey(Object key) {
		return find(key) >= 0;
	}

	@Override
	public boolean containsValue(Object value) {
		return values().contains(value);
	}

	@Override
	public V get(Object key) {
		int slot = find(key);
		return slot < 0 ? null : valueAt(slot);
	}

	/**
	 * Probes the double-hashing sequence for {@code key} and returns its live
	 * slot, or {@code -1} when the key is absent. An empty (never-used) slot
	 * ends the search: {@link #put} always fills the first such slot, so the key
	 * cannot lie beyond it. Tombstones ({@link #REMOVED}) are skipped rather than
	 * treated as terminal, because live entries may sit past them.
	 *
	 * <p>A {@code null} key never reaches the probe: the map cannot hold one, so
	 * it is absent by definition and the lookups built on this method answer
	 * {@code false}/{@code null} instead of throwing, as {@link Map} requires.
	 */
	private int find(Object key) {
		if (key == null) {
			return -1;
		}
		int hash = key.hashCode();
		DoubleHashing.Probe probe = probe(hash);
		for (int i = 0; i < keys.length; ++i) {
			int slot = probe.slot(i);
			if (keys[slot] == null) {
				return -1;
			}
			if (live(slot) && holds(slot, key, hash)) {
				return slot;
			}
		}
		return -1;
	}

	private DoubleHashing.Probe probe(int hash) {
		return DoubleHashing.sequence(hash, prime, keys.length);
	}

	/** Whether {@code slot} holds {@code key}: the stored hash rules most others out without {@code equals}. */
	private boolean holds(int slot, Object key, int hash) {
		return hashes[slot] == hash && keys[slot].equals(key);
	}

	/**
	 * Stores {@code value} under {@code key}. A live entry for the key is overwritten
	 * in place and never triggers a rehash; the key's own tombstone is revived, which
	 * occupies no further slot; only filling an empty slot can overload the table,
	 * and that rehashes it first.
	 */
	@Override
	public V put(K key, V value) {
		Objects.requireNonNull(key, "Key is null");
		int hash = key.hashCode();
		int slot = slotFor(key, hash);
		if (slot < 0) {
			rehash(newSize());
			return put(key, value);
		}
		if (live(slot)) {
			return overwrite(slot, value);
		}
		if (keys[slot] == null && DoubleHashing.overloaded(occupied + 1, keys.length)) {
			rehash(DoubleHashing.rehashedSize(keys.length, size));
			return put(key, value);
		}
		return insert(slot, key, value, hash);
	}

	/**
	 * The slot {@code key} belongs in: the one already holding it, live or tombstoned,
	 * else the first empty slot of its probe chain. Tombstones of other keys are
	 * skipped, because the key may still sit further along. {@code -1} when the chain
	 * meets neither, which the load factor keeps from happening on a prime-sized table.
	 */
	private int slotFor(K key, int hash) {
		DoubleHashing.Probe probe = probe(hash);
		for (int i = 0; i < keys.length; ++i) {
			int slot = probe.slot(i);
			if (keys[slot] == null || holds(slot, key, hash)) {
				return slot;
			}
		}
		return -1;
	}

	private V insert(int slot, K key, V value, int hash) {
		if (keys[slot] == null) {
			occupied++;
		}
		keys[slot] = key;
		values[slot] = value;
		hashes[slot] = hash;
		size++;
		modCount++;
		return null;
	}

	private V overwrite(int slot, V value) {
		V previous = valueAt(slot);
		values[slot] = value;
		return previous;
	}

	/**
	 * Rehashes the live entries into a table of {@code newSize} slots, dropping the
	 * tombstones. It counts as a structural modification in its own right, because it
	 * replaces the array an iterator is walking. The stored hashes place each entry, so
	 * no key is asked for its hash, or compared, again.
	 */
	private void rehash(int newSize) {
		modCount++;
		Object[] oldKeys = keys;
		Object[] oldValues = values;
		int[] oldHashes = hashes;
		initArray(newSize);
		for (int slot = 0; slot < oldKeys.length; ++slot) {
			if (oldKeys[slot] != null && oldValues[slot] != REMOVED) {
				place(oldKeys[slot], oldValues[slot], oldHashes[slot]);
			}
		}
	}

	/**
	 * Puts an entry known to be absent into the first empty slot of its chain. Only a
	 * rehash calls it, on a fresh table sized to hold every live entry, so it needs
	 * neither the search for an existing key nor the check for overload that
	 * {@link #put} makes.
	 */
	private void place(Object key, Object value, int hash) {
		DoubleHashing.Probe probe = probe(hash);
		int i = 0;
		while (keys[probe.slot(i)] != null) {
			++i;
		}
		int slot = probe.slot(i);
		keys[slot] = key;
		values[slot] = value;
		hashes[slot] = hash;
		occupied++;
	}

	@Override
	public V remove(Object key) {
		int slot = find(key);
		return slot < 0 ? null : retire(slot);
	}

	/** Turns the live entry in {@code slot} into a tombstone and answers the value it held. */
	private V retire(int slot) {
		V previous = valueAt(slot);
		values[slot] = REMOVED;
		size--;
		modCount++;
		return previous;
	}

	@Override
	public void putAll(Map<? extends K, ? extends V> map) {
		map.forEach(this::put);
	}

	/** Empties the map and keeps its current capacity, as {@link java.util.HashMap#clear()} does. */
	@Override
	public void clear() {
		initArray(keys.length);
		size = 0;
		modCount++;
	}

	private int newSize() {
		return DoubleHashing.grownSize(keys.length);
	}

	@Override
	public Set<K> keySet() {
		return new KeySetView();
	}

	@Override
	public Collection<V> values() {
		return new ValuesView();
	}

	@Override
	public Set<Entry<K, V>> entrySet() {
		return new EntrySetView();
	}

	private boolean live(int slot) {
		return keys[slot] != null && values[slot] != REMOVED;
	}

	/** Only {@link #put} writes {@link #keys}, and only with a {@code K}. */
	@SuppressWarnings("unchecked")
	private K keyAt(int slot) {
		return (K) keys[slot];
	}

	/** Only {@link #put} writes a live slot of {@link #values}, and only with a {@code V}. */
	@SuppressWarnings("unchecked")
	private V valueAt(int slot) {
		return (V) values[slot];
	}

	private final class KeySetView extends AbstractSet<K> {

		@Override
		public Iterator<K> iterator() {
			return new LiveEntryIterator<>(OpenAddressingMap.this::keyAt);
		}

		@Override
		public int size() {
			return OpenAddressingMap.this.size();
		}

		@Override
		public boolean contains(Object key) {
			return containsKey(key);
		}
	}

	private final class ValuesView extends AbstractCollection<V> {

		@Override
		public Iterator<V> iterator() {
			return new LiveEntryIterator<>(OpenAddressingMap.this::valueAt);
		}

		@Override
		public int size() {
			return OpenAddressingMap.this.size();
		}
	}

	private final class EntrySetView extends AbstractSet<Entry<K, V>> {

		@Override
		public Iterator<Entry<K, V>> iterator() {
			return new LiveEntryIterator<>(SlotEntry::new);
		}

		@Override
		public int size() {
			return OpenAddressingMap.this.size();
		}
	}

	/**
	 * An entry handed out by the entry-set iterator, made when it is reached rather
	 * than stored, so the table holds no node per entry. {@link #setValue} writes
	 * through to the map while the key is still in it, as {@link Entry} requires;
	 * {@code equals}, {@code hashCode} and {@code toString} are the ones every
	 * {@link Entry} shares.
	 */
	private final class SlotEntry extends SimpleEntry<K, V> {

		private static final long serialVersionUID = 1L;

		private SlotEntry(int slot) {
			super(keyAt(slot), valueAt(slot));
		}

		@Override
		public V setValue(V value) {
			int slot = find(getKey());
			if (slot >= 0) {
				overwrite(slot, value);
			}
			return super.setValue(value);
		}
	}

	/**
	 * Walks the live slots of the backing arrays, mapping each slot to the view's
	 * element type. {@code remove()} retires the entry returned last, so
	 * the views are writable and the bulk operations inherited from
	 * {@code AbstractCollection} (removeAll, retainAll, removeIf) really mutate
	 * the map instead of a throwaway copy. Any other structural modification made
	 * while the walk is in progress is refused with a
	 * {@link ConcurrentModificationException} rather than silently yielding
	 * entries from a stale table.
	 */
	private final class LiveEntryIterator<T> implements Iterator<T> {

		private static final int NONE = -1;

		private final IntFunction<T> mapper;
		private int nextIndex;
		private int lastReturned = NONE;
		private int expectedModCount;

		private LiveEntryIterator(IntFunction<T> mapper) {
			this.mapper = mapper;
			this.expectedModCount = modCount;
			this.nextIndex = nextValidFrom(0);
		}

		@Override
		public boolean hasNext() {
			return nextIndex < keys.length;
		}

		@Override
		public T next() {
			checkForComodification();
			if (!hasNext()) {
				throw new NoSuchElementException();
			}
			lastReturned = nextIndex;
			nextIndex = nextValidFrom(nextIndex + 1);
			return mapper.apply(lastReturned);
		}

		@Override
		public void remove() {
			if (lastReturned == NONE) {
				throw new IllegalStateException("next() has not been called since the last remove()");
			}
			checkForComodification();
			retire(lastReturned);
			expectedModCount = modCount;
			lastReturned = NONE;
		}

		private void checkForComodification() {
			if (modCount != expectedModCount) {
				throw new ConcurrentModificationException();
			}
		}

		private int nextValidFrom(int index) {
			int i = index;
			while (i < keys.length && !live(i)) {
				++i;
			}
			return i;
		}
	}

}
