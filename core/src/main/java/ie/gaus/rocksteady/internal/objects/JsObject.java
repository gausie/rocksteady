package ie.gaus.rocksteady.internal.objects;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.runtime.Values.number;

import ie.gaus.rocksteady.internal.binary.TypedArray;
import ie.gaus.rocksteady.internal.builtins.JsProxy;
import ie.gaus.rocksteady.internal.modules.ModuleNamespace;
import ie.gaus.rocksteady.internal.runtime.BindingCell;
import ie.gaus.rocksteady.internal.runtime.Errors.ErrorConstructor;
import ie.gaus.rocksteady.internal.runtime.Functions.Builtin;
import ie.gaus.rocksteady.internal.runtime.Functions.Closure;
import ie.gaus.rocksteady.internal.runtime.GuestException;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import ie.gaus.rocksteady.internal.runtime.Scopes;
import ie.gaus.rocksteady.internal.runtime.Values;
import java.util.*;

/** Ordinary JavaScript object storage, prototype lookup and property operations. */
public class JsObject {
  public Map<Object, PropertyAttributes> flags;

  public void setAttributes(Object key, PropertyAttributes attr) {
    if (flags == null) flags = new HashMap<>();
    flags.put(key, attr);
    attributesChanged();
  }

  // A for-in loop keeps proofs about the attributes of prototypes, which this change can make
  // false.
  void attributesChanged() {
    if (owner != null) owner.attributeChanges++;
  }

  public PropertyAttributes attributes(Object key) {
    if (flags != null && flags.get(key) instanceof PropertyAttributes set) return set;
    if (array && key.equals("length")) return PropertyAttributes.LENGTH;
    if (this instanceof Closure && (key.equals("name") || key.equals("length")))
      return PropertyAttributes.INFO;
    if (this instanceof Builtin || this instanceof ErrorConstructor) {
      if (key.equals("length") || key.equals("name")) return PropertyAttributes.INFO;
      if (key.equals("prototype")) return PropertyAttributes.FIXED;
    }
    if (properties.get(key) instanceof BindingCell c && c.constant) return PropertyAttributes.FIXED;
    return PropertyAttributes.DEFAULT;
  }

  public void materializePrototype(Object key) {
    if (this instanceof Closure && key.equals("prototype")) get(key);
  }

  public boolean owns(Object key) {
    return this instanceof TypedArray typed && typed.indexed(key)
        ? typed.validIndex(key)
        : properties.containsKey(key);
  }

  public boolean writable(Object key) {
    for (JsObject current = this; current != null; current = current.prototype)
      if (current instanceof TypedArray t && t.indexed(key)) return !t.buffer.immutable;
      else if (current.properties.containsKey(key)) return current.attributes(key).writable();
    return true;
  }

  public void remove(Object key) {
    // A global binding goes with its property, whatever deletes the property.
    if (properties.remove(key) instanceof BindingCell cell && this == owner.globalObject)
      Scopes.globalRemoved(owner, key, cell);
    if (flags != null && flags.remove(key) != null) attributesChanged();
    // A function's name and length have implicit attributes, which a new property must not get.
    if (attributes(key) != PropertyAttributes.DEFAULT)
      setAttributes(key, PropertyAttributes.DEFAULT);
  }

  public final RuntimeRealm owner;
  public JsObject prototype;
  public boolean array;
  public boolean extensible = true;

  public static long index(Object value) {
    if (!(value instanceof String key)) return -1;
    if (key.isEmpty() || key.length() > 10 || (key.length() > 1 && key.charAt(0) == '0')) return -1;
    long n = 0;
    for (int i = 0; i < key.length(); i++) {
      char c = key.charAt(i);
      if (c < '0' || c > '9') return -1;
      n = n * 10 + c - '0';
    }
    return n < 4294967295L ? n : -1;
  }

  public void write(Object key, Object value) {
    write(key, value, true);
  }

  // Returns false if a non-strict write failed.
  public boolean write(Object key, Object value, boolean strict) {
    if (this instanceof Builtin && key.equals("prototype") && !properties.containsKey(key))
      setAttributes(key, PropertyAttributes.DEFAULT);
    if (array) {
      if (key.equals("length")) {
        if (!attributes("length").writable()) {
          arrayLength(value);
          if (strict) throw new GuestException("TypeError", "Read-only length");
          return false;
        }
        return writeLength(value, strict);
      } else {
        long i = index(key);
        if (i >= (double) properties.get("length")) {
          // An index at or past a read-only length cannot be added at all.
          if (!attributes("length").writable()) {
            if (strict) throw new GuestException("TypeError", "Read-only array length");
            return false;
          }
          properties.put("length", i + 1d);
        }
      }
    }
    putOwn(key, value);
    return true;
  }

  // Built-ins and host wrappers can start without an own property table.
  // A derived class field may be the first write to the returned object.
  public void putOwn(Object key, Object value) {
    if (properties == EMPTY_PROPERTIES) properties = new LinkedHashMap<>();
    properties.put(key, value);
  }

  // False if the length is read-only, or if a non-configurable element stopped the truncation.
  public boolean writeLength(Object value, boolean strict) {
    double length = arrayLength(value);
    if (!attributes("length").writable()) return false;
    return setLength(length, strict, false);
  }

  static double arrayLength(Object value) {
    if (value instanceof Double d && d >= 0 && d <= 4294967295L && d == Math.floor(d))
      return d + 0d;
    double size = Integer.toUnsignedLong(RuntimeRealm.int32(number(value)));
    if (size != number(value)) throw new GuestException("RangeError", "Invalid array length");
    return size;
  }

  boolean setLength(Object value, boolean strict, boolean lock) {
    double size = (double) value;
    if (size < (double) properties.get("length")) {
      long barrier = -1;
      if (flags != null)
        for (var attr : flags.entrySet())
          if (!attr.getValue().configurable()) barrier = Math.max(barrier, index(attr.getKey()));
      double limit = Math.max(size, barrier + 1);
      if (properties instanceof ArrayMap elements) elements.truncate(limit);
      else properties.keySet().removeIf(k -> index(k) >= limit);
      if (flags != null && flags.keySet().removeIf(k -> index(k) >= limit)) attributesChanged();
      if (limit > size) {
        properties.put("length", limit);
        if (lock) setAttributes("length", PropertyAttributes.FIXED);
        if (strict) throw new GuestException("TypeError", "Cannot delete array element");
        return false;
      }
    }
    properties.put("length", size + 0d);
    return true;
  }

  public static final Map<Object, Object> EMPTY_PROPERTIES = Collections.emptyMap();
  public Map<Object, Object> properties;

  public JsObject(RuntimeRealm owner, JsObject prototype) {
    this(owner, prototype, new LinkedHashMap<>());
  }

  // The shape and the slots of properties, if it is a shaped map that this object owns, else
  // null. The map keeps them current. A property site then reads a slot with 2 loads from the
  // object, not 4 through the map.
  Shape shape;
  Object[] slots;

  /// The own data value of "prototype" if it is an object in a slot of this object, else null. The
  /// general read gives the same object, so a construction can skip it.
  ///
  /// @return the prototype for objects that this function constructs, or null
  public final JsObject ownPrototype() {
    Shape s = shape;
    if (s == null) return null;
    int slot = s.prototypeSlot();
    return slot >= 0 && slots[slot] instanceof JsObject proto ? proto : null;
  }

  /// The number of string keys in the slots of this object, or 0 if it has no shape of its own.
  ///
  /// @return the number of keys that the shape of this object holds
  public final int shapedCount() {
    Shape s = shape;
    return s == null ? 0 : s.count;
  }

  public JsObject(RuntimeRealm owner, JsObject prototype, Map<Object, Object> properties) {
    this.owner = owner;
    this.prototype = prototype;
    this.properties = properties;
    if (properties instanceof ShapedMap map) map.own(this);
  }

  public List<String> ownNames() {
    if (this instanceof Closure) get("prototype");
    List<String> names = new ArrayList<>(properties.size());
    // Indices come first, in numeric order. Most objects have no indices, so they need no sort.
    List<String> indices = null;
    for (Object key : properties.keySet())
      if (key instanceof String name) {
        if (index(name) < 0) names.add(name);
        else {
          if (indices == null) indices = new ArrayList<>();
          indices.add(name);
        }
      }
    if (indices == null) return names;
    indices.sort(Comparator.comparingLong(JsObject::index));
    indices.addAll(names);
    return indices;
  }

  public boolean enumerable(Object key) {
    return properties.containsKey(key) && attributes(key).enumerable();
  }

  public Iterator<String> enumerate() {
    // An ordinary object or array whose own keys are all enumerable, below prototypes that have
    // no enumerable string key. The loop then needs neither lists nor attribute reads.
    if (flags == null
        && (getClass() == JsObject.class || this instanceof ObjectLiterals.Literal)
        && owner.quietPrototypes(prototype)) {
      if (properties instanceof ShapedMap map && map.shape != null)
        return new ShapeKeys(this, map, map.shape);
      if (array
          && properties instanceof ArrayMap elements
          && elements.named() == null
          && elements.packed()) return new ElementKeys(this, elements, elements.count());
    }
    List<String> result = new ArrayList<>();
    List<String> own = ownNames();
    for (String name : own) if (enumerable(name)) result.add(name);
    // A name shadows the same name further along the chain. Most prototypes have no enumerable
    // names, so the code makes the set of names only when a prototype has one. Until then, it
    // keeps the lists.
    List<List<String>> earlier = new ArrayList<>();
    earlier.add(own);
    Set<String> seen = null;
    for (JsObject o = prototype; o != null; o = o.prototype) {
      List<String> names = o.ownNames();
      // For these objects, the test of a name has no effect that the script can see.
      boolean plain = o.getClass() == JsObject.class || o instanceof ObjectLiterals.Literal;
      for (int k = 0; k < names.size(); k++) {
        String name = names.get(k);
        if (seen == null) {
          if (plain && !o.enumerable(name)) continue;
          seen = new HashSet<>();
          for (List<String> list : earlier) seen.addAll(list);
          seen.addAll(names.subList(0, k));
        }
        if (seen.add(name) && o.enumerable(name)) result.add(name);
      }
      if (seen == null) earlier.add(names);
    }
    // The loop skips a name that is gone when the loop reaches it.
    Iterator<String> names = result.iterator();
    return new Iterator<>() {
      private String next;

      @Override
      public boolean hasNext() {
        while (next == null && names.hasNext()) {
          String name = names.next();
          if (has(name)) next = name;
        }
        return next != null;
      }

      @Override
      public String next() {
        if (!hasNext()) throw new NoSuchElementException();
        String name = next;
        next = null;
        return name;
      }
    };
  }

  // The keys of a shape in order. A key is still there if the shape did not change. If it did,
  // the loop skips a key that is gone.
  private static final class ShapeKeys implements Iterator<String> {
    private final JsObject obj;
    private final ShapedMap map;
    private final Shape shape;
    private int next;
    private String pending;

    ShapeKeys(JsObject obj, ShapedMap map, Shape shape) {
      this.obj = obj;
      this.map = map;
      this.shape = shape;
    }

    @Override
    public boolean hasNext() {
      while (pending == null && next < shape.count) {
        String key = shape.key(next++);
        if (map.shape == shape || obj.has(key)) pending = key;
      }
      return pending != null;
    }

    @Override
    public String next() {
      if (!hasNext()) throw new NoSuchElementException();
      String key = pending;
      pending = null;
      return key;
    }
  }

  // The indices of an array with no holes and no other keys but length, in order. The loop skips
  // an element that is gone, and does not visit an element added after the start.
  private static final class ElementKeys implements Iterator<String> {
    private final JsObject obj;
    private final ArrayMap elements;
    private final int count;
    private int next;
    private String pending;

    ElementKeys(JsObject obj, ArrayMap elements, int count) {
      this.obj = obj;
      this.elements = elements;
      this.count = count;
    }

    @Override
    public boolean hasNext() {
      while (pending == null && next < count) {
        int index = next++;
        if (obj.properties == elements && elements.present(index)) {
          pending = Values.integerString(index);
        } else {
          String key = Values.integerString(index);
          if (obj.has(key)) pending = key;
        }
      }
      return pending != null;
    }

    @Override
    public String next() {
      if (!hasNext()) throw new NoSuchElementException();
      String key = pending;
      pending = null;
      return key;
    }
  }

  public boolean has(Object key) {
    for (JsObject current = this; current != null; current = current.prototype) {
      if (current instanceof ModuleNamespace ns) ns.observe(key);
      if (current instanceof JsProxy proxy) return proxy.has(key);
      if (current.properties.containsKey(key)) return true;
    }
    return false;
  }

  public Object get(Object key) {
    return lookup(key, this);
  }

  public Object lookup(Object key, Object receiver) {
    for (JsObject current = this; current != null; current = current.prototype) {
      if (current instanceof ModuleNamespace ns) ns.observe(key);
      if (current instanceof TypedArray t && t.indexed(key)) return t.get(key);
      if (current instanceof JsProxy proxy) return proxy.fetch(key, receiver);
      if (current.properties.containsKey(key)) return current.properties.get(key);
    }
    return UNDEFINED;
  }

  public String toString() {
    return "[object Object]";
  }
}
