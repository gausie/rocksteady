package ie.gaus.rocksteady.internal.objects;

import ie.gaus.rocksteady.Engine;
import java.util.*;

/**
 * Own properties of an object: values in slots, string keys in a shared {@link Shape}, and other
 * keys in a side table. An index key, too many keys or the removal of a string key moves the
 * properties to an ordinary hash table for good. Iteration gives the string keys in insertion order
 * and then the other keys in insertion order, which is the order of the specification. The root of
 * the shape tells the kind of object that holds the map.
 */
public final class ShapedMap extends AbstractMap<Object, Object> {
  // Null once the properties live in the table instead.
  Shape shape;
  Object[] slots;
  // Literals start with their compiled values. Copy them before the first write.
  private boolean shared;
  // With a shape: the symbol keys, or null. A class that sets Symbol.iterator on its prototype
  // thus keeps the shape that the property sites need. Without a shape: all the properties. One
  // field serves both, so that each object stays small.
  private LinkedHashMap<Object, Object> table;
  // True for good once the map gets an index key. A hole in an array reads through a prototype, so
  // the array fast paths need to know that no prototype has an index.
  private boolean indexed;
  // The object that keeps a copy of shape and slots for the property sites, or null. Each change
  // of the two fields goes to the copy also.
  private JsObject owner;

  public ShapedMap() {
    this(Shape.ROOT);
  }

  /** An empty map whose shapes come from the tree of the given root. */
  public ShapedMap(Shape root) {
    shape = root;
    slots = EMPTY;
  }

  /**
   * An empty plain map with slots for the given number of keys. A constructor that adds that many
   * keys then does not copy the slots.
   */
  public ShapedMap(int capacity) {
    shape = Shape.ROOT;
    slots = capacity == 0 ? EMPTY : new Object[capacity];
  }

  ShapedMap(Shape shape, Object[] values) {
    this.shape = shape;
    this.slots = values;
    shared = true;
  }

  private static final Object[] EMPTY = new Object[0];

  /** A map with the keys of a shape, each with the value undefined, in slots of its own. */
  static ShapedMap unset(Shape shape) {
    var values = new Object[shape.count];
    Arrays.fill(values, Engine.UNDEFINED);
    var map = new ShapedMap(shape, values);
    map.shared = false;
    return map;
  }

  // Only the first object gets the copy. A second object that uses the same map has no copy, so
  // its property sites use the map.
  void own(JsObject obj) {
    if (owner != null) return;
    owner = obj;
    copy();
  }

  private void copy() {
    if (owner != null) {
      owner.shape = shape;
      owner.slots = slots;
    }
  }

  public boolean indexed() {
    return indexed;
  }

  private void watch(Object key) {
    if (!indexed && JsObject.index(key) >= 0) indexed = true;
  }

  /** The keys in insertion order, or null once the properties live in a table. */
  public List<String> shapedKeys() {
    return shape == null ? null : shape.keys();
  }

  public Shape shape() {
    return shape;
  }

  /** The value in a slot of the current shape. */
  public Object slot(int index) {
    return slots[index];
  }

  public void setSlot(int index, Object value) {
    if (shared) unshare();
    slots[index] = value;
  }

  private void unshare() {
    slots = slots.clone();
    shared = false;
    copy();
  }

  private LinkedHashMap<Object, Object> table() {
    if (shape != null) {
      int size = shape.count;
      var all = LinkedHashMap.<Object, Object>newLinkedHashMap(Math.max(8, size * 2));
      for (int i = 0; i < size; i++) all.put(shape.key(i), slots[i]);
      if (table != null) all.putAll(table);
      table = all;
      shape = null;
      slots = null;
      copy();
    }
    return table;
  }

  @Override
  public int size() {
    if (shape == null) return table.size();
    return shape.count + (table == null ? 0 : table.size());
  }

  @Override
  public Object get(Object key) {
    if (shape == null || !(key instanceof String)) return table == null ? null : table.get(key);
    int i = shape.index(key);
    return i < 0 ? null : slots[i];
  }

  @Override
  public boolean containsKey(Object key) {
    if (shape == null || !(key instanceof String)) return table != null && table.containsKey(key);
    return shape.index(key) >= 0;
  }

  @Override
  public Object put(Object key, Object value) {
    if (shape == null) {
      watch(key);
      return table.put(key, value);
    }
    if (!(key instanceof String name)) {
      if (table == null) table = new LinkedHashMap<>();
      return table.put(key, value);
    }
    int i = shape.index(name);
    if (i >= 0) {
      if (shared) unshare();
      Object old = slots[i];
      slots[i] = value;
      return old;
    }
    Shape next = shape.with(name);
    if (next == null) {
      watch(key);
      return table().put(key, value);
    }
    int size = shape.count;
    if (shared || size == slots.length) grow(size);
    slots[size] = value;
    shape = next;
    copy();
    return null;
  }

  // An add that a cache proved: the next shape is this shape and the key.
  void append(Shape next, Object value) {
    int size = shape.count;
    if (shared || size == slots.length) grow(size);
    slots[size] = value;
    shape = next;
    copy();
  }

  // The same add if a free slot is ready, else false. A site copies this, so it does not copy
  // the slots, which needs much code.
  boolean appendInPlace(Shape next, Object value) {
    int size = shape.count;
    if (shared || size == slots.length) return false;
    slots[size] = value;
    shape = next;
    copy();
    return true;
  }

  private void grow(int size) {
    slots = Arrays.copyOf(slots, Math.max(4, size * 2));
    shared = false;
  }

  @Override
  public Object remove(Object key) {
    if (shape != null && !(key instanceof String)) return table == null ? null : table.remove(key);
    if (shape != null && shape.index(key) < 0) return null;
    return table().remove(key);
  }

  // A map in a table stays in a table, because the root of its shapes is gone.
  @Override
  public void clear() {
    if (shape == null) {
      table.clear();
      return;
    }
    table = null;
    shape = shape.root;
    slots = EMPTY;
    shared = false;
    copy();
  }

  @Override
  public Set<Entry<Object, Object>> entrySet() {
    if (shape == null) return table.entrySet();
    return new AbstractSet<>() {
      @Override
      public int size() {
        return ShapedMap.this.size();
      }

      @Override
      public Iterator<Entry<Object, Object>> iterator() {
        if (shape == null) return table.entrySet().iterator();
        // The shape cannot change underneath: a new key makes a new shape. The symbol keys are
        // a copy, so the caller can change the map while it iterates.
        Shape keys = shape;
        Object[] others = table == null ? EMPTY : table.keySet().toArray();
        return new Iterator<>() {
          int next;
          Object last;

          @Override
          public boolean hasNext() {
            return next < keys.count + others.length;
          }

          @Override
          public Entry<Object, Object> next() {
            if (!hasNext()) throw new NoSuchElementException();
            int at = next++;
            Object key = at < keys.count ? keys.key(at) : others[at - keys.count];
            last = key;
            return new Entry<>() {
              @Override
              public Object getKey() {
                return key;
              }

              @Override
              public Object getValue() {
                return ShapedMap.this.get(key);
              }

              @Override
              public Object setValue(Object value) {
                return ShapedMap.this.put(key, value);
              }

              @Override
              public boolean equals(Object o) {
                return o instanceof Entry<?, ?> e
                    && key.equals(e.getKey())
                    && Objects.equals(getValue(), e.getValue());
              }

              @Override
              public int hashCode() {
                return key.hashCode() ^ Objects.hashCode(getValue());
              }
            };
          }

          @Override
          public void remove() {
            if (last == null) throw new IllegalStateException();
            ShapedMap.this.remove(last);
            last = null;
          }
        };
      }
    };
  }
}
