package ie.gaus.rocksteady.internal.objects;

import ie.gaus.rocksteady.internal.runtime.Values;
import java.util.*;

/**
 * Own properties of an array: elements below a dense limit in a plain array, length in a field,
 * everything else (named keys and far-off indices) in a shaped table. A null element is a hole, and
 * the map stores a guest null as a marker. Iteration gives length, then the dense elements in index
 * order, then the table in insertion order.
 */
public final class ArrayMap extends AbstractMap<Object, Object> {
  private static final Object[] NONE = new Object[0];
  private static final Object NULL = new Object();

  private static Object store(Object value) {
    return value == null ? NULL : value;
  }

  private static Object load(Object item) {
    return item == NULL ? null : item;
  }

  private Object[] items = NONE;
  // Indices below count live in items, all others in the table.
  private int count;
  private int present;
  private Object length;
  // Length equals count and is boxed only when read, so appends need not allocate.
  private boolean counted;
  // Its shapes come from their own root, so a property site can prove with a shape that an array
  // has no own named key.
  private ShapedMap table;
  // Index keys in the table. Growing the dense part must move them across.
  private int stray;

  public ArrayMap() {}

  /** An array of the given values, with no holes. The array is not copied. */
  public ArrayMap(Object[] values, int size) {
    for (int i = 0; i < size; i++) values[i] = store(values[i]);
    items = values;
    count = present = size;
    counted = true;
  }

  // The value of length. A property site reads it without the test of the key in get.
  Object length() {
    if (counted) {
      counted = false;
      length = Values.boxedNumber(count);
    }
    return length;
  }

  /**
   * The element at a dense index, or null for a hole, a guest null or an index outside the dense
   * part. Callers take the general path on null.
   */
  public Object at(int index) {
    if (index < 0 || index >= count) return null;
    Object item = items[index];
    return item == NULL ? null : item;
  }

  /**
   * Whether the dense part has an element at the index. When [#at] gives null, this tells a guest
   * null from a hole. Thus code that reads or writes a null element needs no general path.
   */
  public boolean present(int index) {
    return index >= 0 && index < count && items[index] != null;
  }

  /** Replaces an element already present in the dense part. */
  public void set(int index, Object value) {
    items[index] = store(value);
  }

  /** Whether every index below length is a dense element, with no holes and no strays. */
  public boolean packed() {
    return stray == 0 && present == count && (counted || length instanceof Double d && d == count);
  }

  public int count() {
    return count;
  }

  /**
   * The shape of the own keys that are not length and not an index, or null if they have no shape.
   */
  Shape namedShape() {
    return table == null ? Shape.ARRAYS : table.shape;
  }

  /** The map of the own keys that {@link #namedShape()} describes, or null if there are none. */
  ShapedMap named() {
    return table;
  }

  /** Whether any own property has an index key. */
  public boolean indexed() {
    return present > 0 || stray > 0;
  }

  /** Appends at the end of a packed array, keeping length in step. */
  public void append(Object value) {
    grow(count + 1);
    items[count++] = store(value);
    present++;
    counted = true;
  }

  /**
   * Removes the last element of a packed array that is not empty, and gives it. Length stays equal
   * to the element count, so pop does not box a length or write one.
   */
  public Object pop() {
    Object item = items[--count];
    items[count] = null;
    present--;
    counted = true;
    return load(item);
  }

  /** Adds an element just past the dense part of an array with no holes or strays. */
  public boolean appendAt(long index, Object value) {
    if (index != count || present != count || stray != 0 || count == Integer.MAX_VALUE - 8)
      return false;
    boolean tracks = counted || length instanceof Double d && d <= count;
    grow(count + 1);
    items[count++] = store(value);
    present++;
    if (tracks) counted = true;
    return true;
  }

  /**
   * Replaces removed elements of a packed array at start with values from offset, and moves the
   * elements after them. Length stays equal to the element count.
   */
  public void splice(int start, int removed, Object[] values, int offset, int added) {
    int size = count - removed + added;
    grow(size);
    System.arraycopy(items, start + removed, items, start + added, count - start - removed);
    for (int i = 0; i < added; i++) items[start + i] = store(values[offset + i]);
    Arrays.fill(items, size, Math.max(size, count), null);
    count = present = size;
    counted = true;
  }

  private void grow(int size) {
    if (size > items.length)
      items = Arrays.copyOf(items, Math.max(size, Math.max(8, items.length + (items.length >> 1))));
  }

  // Dense if the index extends the dense part without leaving a long run of holes.
  private boolean denseAt(long index) {
    return index < count + 16 + (count >> 1) && index < Integer.MAX_VALUE - 8;
  }

  private void extend(int size) {
    grow(size);
    for (int i = count; i < size; i++) {
      String key = stray > 0 ? Values.integerString(i) : null;
      if (key != null && table.containsKey(key)) {
        stray--;
        items[i] = store(table.remove(key));
        present++;
      }
    }
    count = size;
  }

  private static long index(Object key) {
    return key instanceof String ? JsObject.index(key) : -1;
  }

  @Override
  public int size() {
    return (counted || length != null ? 1 : 0) + present + (table == null ? 0 : table.size());
  }

  @Override
  public Object get(Object key) {
    if ("length".equals(key)) return length();
    long i = index(key);
    if (i >= 0 && i < count) return load(items[(int) i]);
    return table == null ? null : table.get(key);
  }

  @Override
  public boolean containsKey(Object key) {
    if ("length".equals(key)) return counted || length != null;
    long i = index(key);
    if (i >= 0 && i < count) return items[(int) i] != null;
    return table != null && table.containsKey(key);
  }

  @Override
  public Object put(Object key, Object value) {
    Object old = length();
    if ("length".equals(key)) {
      length = value;
      return old;
    }
    long i = index(key);
    if (i >= 0 && (i < count || denseAt(i))) {
      if (i >= count) extend((int) i + 1);
      Object previous = items[(int) i];
      if (previous == null) present++;
      items[(int) i] = store(value);
      return load(previous);
    }
    if (table == null) table = new ShapedMap(Shape.ARRAYS);
    if (i >= 0 && !table.containsKey(key)) stray++;
    return table.put(key, value);
  }

  @Override
  public Object remove(Object key) {
    Object old = length();
    if ("length".equals(key)) {
      length = null;
      return old;
    }
    long i = index(key);
    if (i >= 0 && i < count) {
      Object item = items[(int) i];
      if (item != null) {
        items[(int) i] = null;
        present--;
        // Keep the dense part ending in an element, so appends stay cheap after pops.
        if (i == count - 1) while (count > 0 && items[count - 1] == null) count--;
      }
      return load(item);
    }
    if (table == null || !table.containsKey(key)) return null;
    if (i >= 0) stray--;
    return table.remove(key);
  }

  /** Removes every index at or above the limit. */
  public void truncate(double limit) {
    length();
    int keep = (int) Math.min(limit, count);
    for (int i = keep; i < count; i++) items[i] = null;
    if (keep < count) {
      count = keep;
      present = 0;
      for (int i = 0; i < count; i++) if (items[i] != null) present++;
      while (count > 0 && items[count - 1] == null) count--;
    }
    if (stray > 0) {
      var keys = table.keySet().iterator();
      while (keys.hasNext())
        if (index(keys.next()) >= limit) {
          keys.remove();
          stray--;
        }
    }
  }

  @Override
  public void clear() {
    counted = false;
    items = NONE;
    count = present = stray = 0;
    length = null;
    table = null;
  }

  private List<Object> keys() {
    List<Object> keys = new ArrayList<>(size());
    if (counted || length != null) keys.add("length");
    for (int i = 0; i < count; i++) if (items[i] != null) keys.add(Values.integerString(i));
    if (table != null) keys.addAll(table.keySet());
    return keys;
  }

  // Entries are live views over a snapshot of the keys, so callers may change the map while
  // they iterate.
  @Override
  public Set<Entry<Object, Object>> entrySet() {
    return new AbstractSet<>() {
      @Override
      public int size() {
        return ArrayMap.this.size();
      }

      @Override
      public Iterator<Entry<Object, Object>> iterator() {
        Iterator<Object> keys = keys().iterator();
        return new Iterator<>() {
          Object last;

          @Override
          public boolean hasNext() {
            return keys.hasNext();
          }

          @Override
          public Entry<Object, Object> next() {
            Object key = keys.next();
            last = key;
            return new Entry<>() {
              @Override
              public Object getKey() {
                return key;
              }

              @Override
              public Object getValue() {
                return ArrayMap.this.get(key);
              }

              @Override
              public Object setValue(Object value) {
                return ArrayMap.this.put(key, value);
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
            ArrayMap.this.remove(last);
            last = null;
          }
        };
      }
    };
  }
}
