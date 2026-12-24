package ie.gaus.rocksteady.internal.objects;

import java.util.*;

/**
 * Own properties of an ordinary object: values in slots, keys in a shared {@link Shape}. A key the
 * shape cannot hold, or any removal, moves the properties to an ordinary hash table for good.
 * Iteration follows insertion order either way. Only a plain {@link JsObject} or a literal holds
 * this map, so the property caches need no test of the class of an object that has one.
 */
public final class ShapedMap extends AbstractMap<Object, Object> {
  // Null once the properties live in the table instead.
  Shape shape;
  Object[] slots;
  // Literals start with their compiled values. Copy them before the first write.
  private boolean shared;
  private LinkedHashMap<Object, Object> table;
  // True for good once an index key was added. A hole in an array reads through a prototype, so
  // the array fast paths need to know that no prototype has an index.
  private boolean indexed;

  public ShapedMap() {
    shape = Shape.ROOT;
    slots = EMPTY;
  }

  ShapedMap(Shape shape, Object[] values) {
    this.shape = shape;
    this.slots = values;
    shared = true;
  }

  private static final Object[] EMPTY = new Object[0];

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
  }

  private LinkedHashMap<Object, Object> table() {
    if (table == null) {
      int size = shape.count;
      table = LinkedHashMap.newLinkedHashMap(Math.max(8, size * 2));
      for (int i = 0; i < size; i++) table.put(shape.key(i), slots[i]);
      shape = null;
      slots = null;
    }
    return table;
  }

  @Override
  public int size() {
    return table != null ? table.size() : shape.count;
  }

  @Override
  public Object get(Object key) {
    if (table != null) return table.get(key);
    int i = shape.index(key);
    return i < 0 ? null : slots[i];
  }

  @Override
  public boolean containsKey(Object key) {
    return table != null ? table.containsKey(key) : shape.index(key) >= 0;
  }

  @Override
  public Object put(Object key, Object value) {
    if (table != null) {
      watch(key);
      return table.put(key, value);
    }
    int i = shape.index(key);
    if (i >= 0) {
      if (shared) unshare();
      Object old = slots[i];
      slots[i] = value;
      return old;
    }
    Shape next = key instanceof String name ? shape.with(name) : null;
    if (next == null) {
      watch(key);
      return table().put(key, value);
    }
    int size = shape.count;
    if (shared || size == slots.length) {
      slots = Arrays.copyOf(slots, Math.max(4, size * 2));
      shared = false;
    }
    slots[size] = value;
    shape = next;
    return null;
  }

  // An add that a cache proved: the next shape is this shape and the key.
  void append(Shape next, Object value) {
    int size = shape.count;
    if (shared || size == slots.length) {
      slots = Arrays.copyOf(slots, Math.max(4, size * 2));
      shared = false;
    }
    slots[size] = value;
    shape = next;
  }

  @Override
  public Object remove(Object key) {
    if (table == null && shape.index(key) < 0) return null;
    return table().remove(key);
  }

  @Override
  public void clear() {
    table = null;
    shape = Shape.ROOT;
    slots = EMPTY;
    shared = false;
  }

  @Override
  public Set<Entry<Object, Object>> entrySet() {
    if (table != null) return table.entrySet();
    return new AbstractSet<>() {
      @Override
      public int size() {
        return ShapedMap.this.size();
      }

      @Override
      public Iterator<Entry<Object, Object>> iterator() {
        if (table != null) return table.entrySet().iterator();
        // The shape cannot change underneath: a new key makes a new shape.
        Shape keys = shape;
        return new Iterator<>() {
          int next;
          String last;

          @Override
          public boolean hasNext() {
            return next < keys.count;
          }

          @Override
          public Entry<Object, Object> next() {
            if (next >= keys.count) throw new NoSuchElementException();
            String key = keys.key(next++);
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
