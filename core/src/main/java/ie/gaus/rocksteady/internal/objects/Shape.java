package ie.gaus.rocksteady.internal.objects;

import java.lang.ref.WeakReference;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The ordered own string keys of an object, shared by every object that gained the same keys in the
 * same order. Objects with the same shape keep the same key in the same slot, so a cache can
 * remember a slot for a shape. Shapes hold nothing but strings, so one tree serves all realms.
 */
public final class Shape {
  // Beyond these an object keeps its properties in a hash table instead. They bound the tree
  // when objects are used as dictionaries with arbitrary keys.
  static final int MAX_KEYS = 48, MAX_TRANSITIONS = 64;

  public static final Shape ROOT = new Shape(new String[0]);

  final String[] keys;
  // Children are weak, so shapes no live object or cache uses can be collected.
  private final ConcurrentHashMap<String, WeakReference<Shape>> transitions =
      new ConcurrentHashMap<>(4);

  private Shape(String[] keys) {
    this.keys = keys;
  }

  public int size() {
    return keys.length;
  }

  public int index(Object key) {
    String[] k = keys;
    for (int i = 0; i < k.length; i++) if (k[i] == key) return i;
    if (!(key instanceof String)) return -1;
    for (int i = 0; i < k.length; i++) if (k[i].equals(key)) return i;
    return -1;
  }

  /** The shape after adding a key this shape lacks, or null if the object should stop sharing. */
  Shape with(String key) {
    if (keys.length >= MAX_KEYS || JsObject.index(key) >= 0) return null;
    var ref = transitions.get(key);
    Shape next = ref == null ? null : ref.get();
    if (next != null) return next;
    synchronized (this) {
      ref = transitions.get(key);
      next = ref == null ? null : ref.get();
      if (next != null) return next;
      if (transitions.size() >= MAX_TRANSITIONS) {
        transitions.values().removeIf(r -> r.get() == null);
        if (transitions.size() >= MAX_TRANSITIONS) return null;
      }
      String[] grown = java.util.Arrays.copyOf(keys, keys.length + 1);
      grown[keys.length] = key;
      next = new Shape(grown);
      transitions.put(key, new WeakReference<>(next));
      return next;
    }
  }

  /** The shape with these keys in this order, or null if they cannot share one. */
  public static Shape of(java.util.List<String> keys) {
    Shape shape = ROOT;
    for (String key : keys) {
      if (shape.index(key) >= 0) return null;
      shape = shape.with(key);
      if (shape == null) return null;
    }
    return shape;
  }
}
