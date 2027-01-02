package ie.gaus.rocksteady.internal.objects;

import java.lang.ref.WeakReference;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The ordered own string keys of an object, shared by every object that gained the same keys in the
 * same order. Objects with the same shape keep the same key in the same slot, so a cache can
 * remember a slot for a shape. Shapes hold nothing but strings, so one tree serves all realms.
 */
public final class Shape {
  public static final Shape ROOT = root();

  // Each kind of object below has its own tree, so a shape also tells the kind of the object.
  // Thus a site entry for one kind never matches an object of another kind.
  /** The root for the own properties of functions. */
  public static final Shape FUNCTIONS = root();

  /** The root for the named own properties of arrays, which have no index keys and no length. */
  public static final Shape ARRAYS = root();

  /** The root for the own properties of regular expressions. */
  public static final Shape REGEXPS = root();

  /** The mark of a primitive string receiver. It never gets keys. */
  public static final Shape STRINGS = root();

  private static Shape root() {
    return new Shape(new Keys(new String[4], 0), 0, null);
  }

  // A shape and the first child that adds a key share one key array, and the child only adds a
  // key at the end. A chain of n adds thus keeps n keys, not n * n / 2.
  final Keys table;
  // The first keys of the table that belong to this shape.
  final int count;
  // The shape with no keys at the start of the tree of this shape.
  final Shape root;
  // The key array of the table when this shape was made. A later add can replace the array of the
  // table, but the first count keys stay the same in both arrays. A final field lets a site read a
  // key without the volatile read of the table.
  final String[] keys;
  // Children are weak, so shapes no live object or cache uses can be collected.
  private final ConcurrentHashMap<String, WeakReference<Shape>> transitions =
      new ConcurrentHashMap<>(4);

  private Shape(Keys table, int count, Shape parent) {
    this.table = table;
    this.count = count;
    this.root = parent == null ? this : parent.root;
    this.keys = table.keys;
  }

  // Whether this shape has the key in the slot. A site that reads one key from many shapes at the
  // same slot tests this in place of a test of each shape.
  boolean has(int slot, String key) {
    return slot < count && keys[slot] == key;
  }

  public int size() {
    return count;
  }

  /** The key in a slot of this shape. */
  public String key(int slot) {
    return table.keys[slot];
  }

  /** The keys in slot order. */
  public List<String> keys() {
    return Arrays.asList(table.keys).subList(0, count);
  }

  // The slot of "prototype", or -1. A construction reads the prototype of its function on each
  // new object, and index costs more. Shapes are shared, so this is the same for all realms. A
  // race only computes the same value again.
  private int prototypeSlot = UNKNOWN;

  private static final int UNKNOWN = -2;

  /** The slot of "prototype" in this shape, or -1. */
  int prototypeSlot() {
    int slot = prototypeSlot;
    return slot != UNKNOWN ? slot : findPrototype();
  }

  private int findPrototype() {
    return prototypeSlot = index("prototype");
  }

  public int index(Object key) {
    if (count > CachePolicy.LINEAR_KEYS) return table.find(key, count);
    String[] k = table.keys;
    for (int i = 0; i < count; i++) if (k[i] == key) return i;
    if (!(key instanceof String)) return -1;
    for (int i = 0; i < count; i++) if (k[i].equals(key)) return i;
    return -1;
  }

  /** The shape after adding a key this shape lacks, or null if the object should stop sharing. */
  Shape with(String key) {
    var ref = transitions.get(key);
    Shape next = ref == null ? null : ref.get();
    if (next != null) return next;
    if (count >= CachePolicy.SHAPE_KEYS || JsObject.index(key) >= 0) return null;
    synchronized (this) {
      ref = transitions.get(key);
      next = ref == null ? null : ref.get();
      if (next != null) return next;
      int limit = count == 0 ? CachePolicy.ROOT_TRANSITIONS : CachePolicy.SHAPE_TRANSITIONS;
      if (transitions.size() >= limit) {
        transitions.values().removeIf(r -> r.get() == null);
        if (transitions.size() >= limit) return null;
      }
      // Generated code pushes its keys as class constants, which the JVM interns. A shape key that
      // is the same object lets a site compare keys by reference.
      next = new Shape(table.extend(count, key.intern()), count + 1, this);
      transitions.put(key, new WeakReference<>(next));
      return next;
    }
  }

  /** The shape with these keys in this order, or null if they cannot share one. */
  public static Shape of(List<String> keys) {
    Shape shape = ROOT;
    for (String key : keys) {
      if (shape.index(key) >= 0) return null;
      shape = shape.with(key);
      if (shape == null) return null;
    }
    return shape;
  }

  /**
   * Keys that shapes share. Only the shape whose count is the size adds a key. The keys below the
   * size do not change, so a shape can read its keys without a lock. The code completes a larger
   * array or index before it publishes it.
   */
  static final class Keys {
    volatile String[] keys;
    // Position + 1 of each key, by hash, once there are more keys than a linear scan suits.
    private volatile int[] index;
    private int size;

    Keys(String[] keys, int size) {
      this.keys = keys;
      this.size = size;
      if (size > CachePolicy.LINEAR_KEYS) index = indexOf(keys, size);
    }

    int find(Object key, int count) {
      if (!(key instanceof String name)) return -1;
      int[] at = index;
      String[] k = keys;
      int mask = at.length - 1;
      for (int h = spread(name.hashCode()) & mask; ; h = (h + 1) & mask) {
        int p = at[h] - 1;
        if (p < 0) return -1;
        // A position at or past the count is a key that a later shape added.
        if (p < count && (k[p] == name || name.equals(k[p]))) return p;
      }
    }

    // The table for a shape with count keys and then the key. The same table if the shape is the
    // last to add a key, or if the next key is already this key.
    synchronized Keys extend(int count, String key) {
      if (count < size) {
        if (key.equals(keys[count])) return this;
        return new Keys(Arrays.copyOf(keys, Math.max(4, count * 2 + 2)), count).extend(count, key);
      }
      String[] k = keys;
      if (size == k.length) k = Arrays.copyOf(k, size * 2);
      k[size] = key;
      int[] at = index;
      if (at != null && (size + 1) * 2 > at.length) at = null;
      if (at == null && size + 1 > CachePolicy.LINEAR_KEYS) {
        // Make it complete before the code publishes it. The new key is in it.
        keys = k;
        index = indexOf(k, size + 1);
      } else if (at != null) {
        insert(at, key, size);
        keys = k;
      } else keys = k;
      size++;
      return this;
    }

    private static int[] indexOf(String[] keys, int size) {
      int[] at = new int[Integer.highestOneBit(Math.max(4, size) * 4 - 1)];
      for (int i = 0; i < size; i++) insert(at, keys[i], i);
      return at;
    }

    private static void insert(int[] at, String key, int position) {
      int mask = at.length - 1;
      int h = spread(key.hashCode()) & mask;
      while (at[h] != 0) h = (h + 1) & mask;
      at[h] = position + 1;
    }

    private static int spread(int h) {
      return h ^ (h >>> 16);
    }
  }
}
