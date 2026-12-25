package ie.gaus.rocksteady.internal.builtins;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.objects.JsObject.EMPTY_PROPERTIES;
import static ie.gaus.rocksteady.internal.runtime.Values.arg;
import static ie.gaus.rocksteady.internal.runtime.Values.number;
import static ie.gaus.rocksteady.internal.runtime.Values.propertyKey;
import static ie.gaus.rocksteady.internal.runtime.Values.truth;
import static ie.gaus.rocksteady.internal.runtime.Values.typeOf;

import ie.gaus.rocksteady.JsException;
import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.objects.PropertyAccessor;
import ie.gaus.rocksteady.internal.objects.PropertyAttributes;
import ie.gaus.rocksteady.internal.objects.Symbol;
import ie.gaus.rocksteady.internal.runtime.Functions.Builtin;
import ie.gaus.rocksteady.internal.runtime.Functions.TargetConstructor;
import ie.gaus.rocksteady.internal.runtime.GuestException;
import ie.gaus.rocksteady.internal.runtime.HostFunction;
import ie.gaus.rocksteady.internal.runtime.Rope;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm.Cursor;
import java.util.*;

/** Hash lookup and an insertion-order chain. Cursors survive deletion and reinsertion. */
public final class KeyedCollection extends JsObject {
  private static final class Entry {
    Object key, value;
    Entry prev, next;
    boolean removed;
  }

  private final boolean map, weak;
  private final Map<Object, Entry> lookup;
  private final Entry first = new Entry();
  private Entry last = first;

  private KeyedCollection(RuntimeRealm r, JsObject proto, boolean map, boolean weak) {
    super(r, proto, EMPTY_PROPERTIES);
    this.map = map;
    this.weak = weak;
    lookup = weak ? new WeakHashMap<>() : new HashMap<>();
  }

  private static GuestException invalid() {
    return new GuestException("TypeError", "Invalid keyed collection operation");
  }

  private static Object normalize(Object k) {
    if (k instanceof Rope rope) return rope.toString();
    return k instanceof Double d && d == 0 ? 0d : k;
  }

  private void checkKey(Object key) {
    if (weak
        && !(key instanceof JsObject
            || key instanceof Symbol symbol && !symbol.registered
            || key instanceof HostFunction)) throw invalid();
  }

  private void put(Object key, Object value) {
    checkKey(key);
    Entry e = lookup.get(key);
    if (e == null) {
      e = new Entry();
      lookup.put(key, e);
      if (!weak) {
        e.key = key;
        e.prev = last;
        last.next = e;
        last = e;
      }
    }
    e.value = map ? value : UNDEFINED;
  }

  private boolean delete(Object key) {
    Entry e = lookup.remove(key);
    if (e == null) return false;
    if (!weak) {
      e.prev.next = e.next;
      if (e.next == null) last = e.prev;
      else e.next.prev = e.prev;
      // Follow predecessors to the next live node, even if the tail was removed.
      e.removed = true;
      e.key = e.value = null;
      e.next = null;
    }
    return true;
  }

  private Entry after(Entry e) {
    while (e.removed) {
      owner.tick();
      e = e.prev;
    }
    return e.next;
  }

  public final class KeyIterator extends JsObject {
    private Entry position = first;
    private final String mode;
    private final Builtin intrinsicNext;

    KeyIterator(String mode, JsObject prototype, Builtin intrinsicNext) {
      super(KeyedCollection.this.owner, prototype);
      this.mode = mode;
      this.intrinsicNext = intrinsicNext;
    }

    boolean isMap() {
      return map;
    }

    public boolean usesIntrinsicNext(RuntimeRealm realm, Object method) {
      return owner == realm && intrinsicNext.owner == realm && method == intrinsicNext;
    }

    public boolean exhausted() {
      return position == null;
    }

    public Object nextValue() {
      if (position != null) position = after(position);
      Entry e = position;
      if (e == null) return UNDEFINED;
      Object value = map ? e.value : e.key;
      return switch (mode) {
        case "keys" -> e.key;
        case "entries" -> owner.elements(new Object[] {e.key, value});
        default -> value;
      };
    }
  }

  private static KeyedCollection require(Object o, boolean map, boolean weak) {
    if (o instanceof KeyedCollection k && k.map == map && k.weak == weak) return k;
    throw invalid();
  }

  static JsObject group(RuntimeRealm r, JsObject mapPrototype, Object[] args) {
    Object items = arg(args, 0), fn = arg(args, 1);
    if (items == UNDEFINED || items == null || !typeOf(fn).equals("function")) throw invalid();
    var groups = new LinkedHashMap<Object, List<Object>>();
    var it = r.new Cursor(items, false);
    try {
      for (long i = 0; ; i++) {
        Object value = it.step(false);
        if (it.done) break;
        Object key = r.invokeCallback(fn, UNDEFINED, value, (double) i);
        key = mapPrototype == null ? propertyKey(key) : normalize(key);
        groups.computeIfAbsent(key, k -> new ArrayList<>()).add(value);
      }
    } catch (GuestException e) {
      it.closeAbrupt(e);
      throw e;
    }
    JsObject out =
        mapPrototype == null
            ? new JsObject(r, null)
            : new KeyedCollection(r, mapPrototype, true, false);
    groups.forEach(
        (key, values) -> {
          JsObject array = r.elements(values.toArray());
          if (out instanceof KeyedCollection map) map.put(key, array);
          else out.properties.put(key, array);
        });
    return out;
  }

  public String intrinsicName() {
    return (weak ? "Weak" : "") + (map ? "Map" : "Set");
  }

  public static void install(RuntimeRealm r, String name) {
    boolean map = name.endsWith("Map"), weak = name.startsWith("Weak");
    JsObject p = new JsObject(r, r.objectPrototype);
    r.recordPrototype(name, p);
    Builtin c =
        new Builtin(
            r,
            name,
            0,
            (s, a) -> {
              throw invalid();
            });
    r.install(name, c);
    if (map && !weak) r.method(c, "groupBy", 2, (s, args) -> group(r, p, args));
    c.properties.put("prototype", p);
    p.properties.put("constructor", c);
    p.setAttributes("constructor", PropertyAttributes.METHOD);
    p.properties.put(r.tagKey, name);
    p.setAttributes(r.tagKey, PropertyAttributes.INFO);
    String add = map ? "set" : "add";
    c.construct =
        (TargetConstructor)
            (s, a) -> {
              JsObject proto = p;
              if (s instanceof JsObject target && target != c)
                proto =
                    r.read(target, "prototype") instanceof JsObject obj
                        ? obj
                        : RuntimeRealm.functionRealm(target).intrinsicPrototype(name);
              KeyedCollection out = new KeyedCollection(r, proto, map, weak);
              Object source = arg(a, 0);
              if (source == UNDEFINED || source == null) return out;
              Object adder = r.read(out, add);
              if (!typeOf(adder).equals("function")) throw invalid();
              var cursor = r.new Cursor(source, false);
              while (true) {
                Object v = cursor.step(false);
                if (cursor.done) return out;
                try {
                  if (map) {
                    JsObject pair = r.requireObject(v);
                    r.invokeCallback(adder, out, r.read(pair, "0"), r.read(pair, "1"));
                  } else r.invokeCallback(adder, out, v);
                } catch (GuestException error) {
                  try {
                    cursor.close();
                  } catch (GuestException close) {
                    if (close.kind() == JsException.Kind.CANCELLED) throw close;
                  }
                  throw error;
                }
              }
            };
    r.method(
        p,
        add,
        map ? 2 : 1,
        (s, a) -> {
          KeyedCollection k = require(s, map, weak);
          k.put(normalize(arg(a, 0)), arg(a, 1));
          return k;
        });
    r.method(p, "has", 1, (s, a) -> require(s, map, weak).lookup.containsKey(normalize(arg(a, 0))));
    r.method(p, "delete", 1, (s, a) -> require(s, map, weak).delete(normalize(arg(a, 0))));
    if (map) {
      r.method(
          p,
          "get",
          1,
          (s, a) -> {
            Entry e = require(s, true, weak).lookup.get(normalize(arg(a, 0)));
            return e == null ? UNDEFINED : e.value;
          });
      for (String method : List.of("getOrInsert", "getOrInsertComputed")) {
        r.method(
            p,
            method,
            2,
            (s, a) -> {
              KeyedCollection k = require(s, true, weak);
              Object key = normalize(arg(a, 0)), value = arg(a, 1);
              boolean computed = method.endsWith("Computed");
              if (computed && !typeOf(value).equals("function")) throw invalid();
              k.checkKey(key);
              Entry e = k.lookup.get(key);
              if (e != null) return e.value;
              if (computed) value = r.invokeCallback(value, UNDEFINED, key);
              k.put(key, value);
              return value;
            });
      }
    }
    if (weak) return;
    c.properties.put(
        r.speciesKey,
        new PropertyAccessor(new Builtin(r, "get [Symbol.species]", 0, (s, a) -> s), null));
    c.setAttributes(r.speciesKey, PropertyAttributes.INFO);
    p.properties.put(
        "size",
        new PropertyAccessor(
            new Builtin(r, "get size", 0, (s, a) -> (double) require(s, map, false).lookup.size()),
            null));
    p.setAttributes("size", PropertyAttributes.INFO);
    r.method(
        p,
        "clear",
        0,
        (s, a) -> {
          KeyedCollection k = require(s, map, false);
          while (k.last != k.first) {
            r.tick();
            k.delete(k.last.key);
          }
          return UNDEFINED;
        });
    r.method(
        p,
        "forEach",
        1,
        (s, a) -> {
          KeyedCollection k = require(s, map, false);
          Object fn = arg(a, 0);
          if (!typeOf(fn).equals("function")) throw invalid();
          for (Entry e = k.first.next; e != null; e = k.after(e)) {
            r.tick();
            r.invokeCallback(fn, arg(a, 1), map ? e.value : e.key, e.key, k);
          }
          return UNDEFINED;
        });
    JsObject iteratorProto = new JsObject(r, r.iterators());
    r.method(
        iteratorProto,
        "next",
        0,
        (s, a) -> {
          if (!(s instanceof KeyIterator it) || it.isMap() != map) throw invalid();
          return it.owner.iteration(it.nextValue(), it.exhausted());
        });
    Builtin next = (Builtin) iteratorProto.get("next");
    iteratorProto.properties.put(r.tagKey, name + " Iterator");
    iteratorProto.setAttributes(r.tagKey, PropertyAttributes.INFO);
    for (String m : List.of("entries", "values", "keys"))
      r.method(p, m, 0, (s, a) -> require(s, map, false).new KeyIterator(m, iteratorProto, next));
    if (!map) p.properties.put("keys", p.get("values"));
    p.properties.put(r.iteratorKey, p.get(map ? "entries" : "values"));
    p.setAttributes(r.iteratorKey, PropertyAttributes.METHOD);
    if (!map)
      for (String m :
          List.of(
              "union",
              "intersection",
              "difference",
              "symmetricDifference",
              "isSubsetOf",
              "isSupersetOf",
              "isDisjointFrom"))
        r.method(
            p, m, 1, (s, a) -> require(s, false, false).combine(p, m, r.requireObject(arg(a, 0))));
  }

  private void copyInto(KeyedCollection out) {
    for (Entry e = first.next; e != null; e = e.next) {
      owner.tick();
      out.put(e.key, UNDEFINED);
    }
  }

  private Object combine(JsObject intrinsic, String op, JsObject other) {
    double size = number(owner.read(other, "size"));
    if (Double.isNaN(size)) throw invalid();
    if (size <= -1) throw new GuestException("RangeError", "Negative set size");
    Object has = owner.read(other, "has");
    if (!typeOf(has).equals("function")) throw invalid();
    Object keys = owner.read(other, "keys");
    if (!typeOf(keys).equals("function")) throw invalid();
    boolean subset = op.equals("isSubsetOf"),
        superset = op.equals("isSupersetOf"),
        disjoint = op.equals("isDisjointFrom"),
        intersection = op.equals("intersection"),
        difference = op.equals("difference");
    if (subset && lookup.size() > size || superset && lookup.size() < size) return false;
    KeyedCollection out = new KeyedCollection(owner, intrinsic, false, false);
    if (difference) copyInto(out);
    if (subset || ((disjoint || intersection || difference) && lookup.size() <= size)) {
      KeyedCollection source = difference ? out : this;
      for (Entry e = source.first.next; e != null; e = source.after(e)) {
        owner.tick();
        Object key = e.key;
        boolean found = truth(owner.invokeCallback(has, other, key));
        if (subset && !found || disjoint && found) return false;
        if (found) {
          if (intersection) out.put(key, UNDEFINED);
          if (difference) out.delete(key);
        }
      }
    } else {
      JsObject iter = owner.requireObject(owner.invokeCallback(keys, other));
      Object next = owner.read(iter, "next");
      if (op.equals("union") || op.equals("symmetricDifference")) copyInto(out);
      while (true) {
        owner.tick();
        JsObject item = owner.requireObject(owner.invokeCallback(next, iter));
        if (truth(owner.read(item, "done"))) break;
        Object key = normalize(owner.read(item, "value"));
        boolean found = lookup.containsKey(key);
        if (superset && !found || disjoint && found) {
          Object stop = owner.read(iter, "return");
          if (stop != UNDEFINED && stop != null)
            owner.requireObject(owner.invokeCallback(stop, iter));
          return false;
        }
        if (difference || op.equals("symmetricDifference") && found) out.delete(key);
        else if (!superset && !disjoint && (!intersection || found)) out.put(key, UNDEFINED);
      }
    }
    return op.startsWith("is") ? true : out;
  }
}
