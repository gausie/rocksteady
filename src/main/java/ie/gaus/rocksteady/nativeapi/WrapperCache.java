package ie.gaus.rocksteady.nativeapi;

import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.nativeapi.NativeType.Wrapper;
import java.lang.ref.WeakReference;
import java.util.*;

/** Weak identity index for one native type registration in one realm. */
abstract class WrapperCache<T> extends NativeType.Binding<T> {
  WrapperCache(NativeType<T> type, JsObject prototype) {
    super(type, prototype);
  }

  // The index must have no strong path to either the wrapper or its Java payload,
  // including payloads which themselves reference JS objects.
  private static final class Entry extends WeakReference<Wrapper> {
    final int hash;

    Entry(Wrapper wrapper, int hash) {
      super(wrapper);
      this.hash = hash;
    }
  }

  // Each wrapper keeps its part of the identity index alive. Installed only has
  // weak references to these partitions. A burst of temporaries can therefore
  // lose its lookup storage even while a wrapper in another partition survives.
  private static final class Partition extends WeakReference<Index<?>> {
    int entries;

    Partition(Index<?> index) {
      super(index);
    }
  }

  private static final class Index<T> extends NativeType.Binding<T> {
    private static final int MIN_CAPACITY = 16;
    private static final int MAX_INITIAL_CAPACITY = 2048;
    final Partition partition = new Partition(this);
    private Entry[] wrappers;
    private Entry recent;

    Index(NativeType<T> type, JsObject prototype, Partition previous) {
      super(type, prototype);
      // Only the count survives GC. Leave room for the next burst without
      // repeatedly doubling and rehashing from the minimum on every collection.
      int seen = previous == null ? 0 : Math.min(previous.entries, MAX_INITIAL_CAPACITY / 8);
      wrappers = new Entry[Math.max(MIN_CAPACITY, Integer.highestOneBit(seen) * 8)];
    }

    Object wrap(Object host, int hash) {
      int mask = wrappers.length - 1;
      int i = hash & mask;
      // Keep probing past cleared entries. A colliding live key can follow one.
      for (; wrappers[i] != null; i = (i + 1) & mask) {
        Entry e = wrappers[i];
        if (e.hash != hash) continue;
        Wrapper live = e.get();
        if (live != null && live.value == host) return live;
      }
      Wrapper wrapper = new Wrapper(this, host);
      recent = new Entry(wrapper, hash);
      wrappers[i] = recent;
      if (++partition.entries >= wrappers.length / 2) compact();
      return wrapper;
    }

    // At a job checkpoint, only scan a partition if its last insertion has
    // already been collected. Ordinary wrapping also compacts at half capacity.
    void trim() {
      if (recent != null && recent.refersTo(null)) {
        recent = null;
        compact();
      }
    }

    private void compact() {
      int live = 0;
      for (Entry e : wrappers) if (e != null && !e.refersTo(null)) live++;
      // Restore a power-of-two table with at least half its slots free.
      int capacity = Math.max(MIN_CAPACITY, Integer.highestOneBit(live) * 4);
      Entry[] next = new Entry[capacity];
      partition.entries = 0;
      for (Entry e : wrappers) {
        if (e != null && !e.refersTo(null)) {
          int i = e.hash & (capacity - 1);
          while (next[i] != null) i = (i + 1) & (capacity - 1);
          next[i] = e;
          partition.entries++;
        }
      }
      wrappers = next;
    }
  }

  private static final int PARTITION_BITS = 8;
  private Partition[] indexes;

  Object wrap(T host) {
    if (host instanceof NativeObject object) {
      WeakReference<Wrapper> ref = object.primary();
      Wrapper live = ref == null ? null : ref.get();
      // A shallow Java clone may have copied the original's weak link.
      if (live != null && live.binding == this && live.value == host) return live;
      // Another realm can race to publish the first wrapper. Once we have an
      // index, a cleared primary might still have a live secondary here.
      if (ref == null || live == null && indexes == null) {
        Wrapper wrapper = new Wrapper(this, host);
        if (object.link(ref, wrapper)) return wrapper;
      }
    }
    return indexed(host);
  }

  private Object indexed(T host) {
    int hash = System.identityHashCode(Objects.requireNonNull(host));
    if (indexes == null) indexes = new Partition[1 << PARTITION_BITS];
    int slot = hash & (indexes.length - 1);
    Partition ref = indexes[slot];
    Index<?> index = ref == null ? null : ref.get();
    if (index == null) {
      index = new Index<>(type, prototype, ref);
      indexes[slot] = index.partition;
    }
    return index.wrap(host, hash >>> PARTITION_BITS);
  }

  void trim() {
    if (indexes == null) return;
    for (Partition ref : indexes) {
      Index<?> index = ref == null ? null : ref.get();
      if (index != null) index.trim();
    }
  }
}
