package ie.gaus.rocksteady.internal.objects;

import ie.gaus.rocksteady.Engine;
import ie.gaus.rocksteady.internal.binary.TypedArray;
import ie.gaus.rocksteady.internal.builtins.JsProxy;
import ie.gaus.rocksteady.internal.modules.ModuleNamespace;
import ie.gaus.rocksteady.internal.regexp.RegExp;
import ie.gaus.rocksteady.internal.runtime.Activation;
import ie.gaus.rocksteady.internal.runtime.BindingCell;
import ie.gaus.rocksteady.internal.runtime.Frame;
import ie.gaus.rocksteady.internal.runtime.Functions.Builtin;
import ie.gaus.rocksteady.internal.runtime.Functions.Closure;
import ie.gaus.rocksteady.internal.runtime.HandoverStats;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import ie.gaus.rocksteady.internal.runtime.Values;
import java.lang.invoke.*;
import java.util.*;

// Plain objects keep their own properties in shaped slots. A site remembers the slot of its
// key for the last shape it saw. The per-site cache retains no object, property value or realm.
public final class PropertyCache {
  public static final class Layout {
    private final List<String> keys;
    private final Object[] values;
    private Shape shape;
    private boolean unshaped;

    public Layout(List<String> keys, Object[] values) {
      this.keys = keys;
      this.values = values;
    }

    public List<String> keys() {
      return keys;
    }

    public Object[] values() {
      return values;
    }

    // Racing threads compute the same shape.
    Shape shape() {
      Shape s = shape;
      if (s != null || unshaped) return s;
      s = Shape.of(keys);
      if (s == null) unshaped = true;
      return shape = s;
    }

    public Literal instantiate(RuntimeRealm realm) {
      realm.charge(2 * keys.size());
      return new Literal(realm, this);
    }
  }

  public record Elements(Object[] items) {
    public Map<Object, Object> instantiate(RuntimeRealm realm) {
      Object[] values = new Object[items.length];
      for (int i = 0; i < items.length; i++) {
        realm.charge(2);
        values[i] = items[i] instanceof Layout fields ? fields.instantiate(realm) : items[i];
      }
      return new ArrayMap(values, values.length);
    }
  }

  // Functions initially expose only length and name. Reuse the same copy-on-write storage
  // as literals so an anonymous callback needs no hash table unless it gains properties.
  private static final List<String> FUNCTION_KEYS = List.of("length", "name");

  private static final class Anonymous {
    static final Layout[] layouts = new Layout[8];

    static {
      for (int i = 0; i < layouts.length; i++) layouts[i] = functionLayout(i, "");
    }
  }

  private static Layout functionLayout(int arity, String name) {
    return new Layout(FUNCTION_KEYS, new Object[] {Values.boxedNumber(arity), name});
  }

  public static Map<Object, Object> functionFields(int arity, String name) {
    return new Fields(
        "".equals(name) && arity >= 0 && arity < Anonymous.layouts.length
            ? Anonymous.layouts[arity]
            : functionLayout(arity, name));
  }

  // A simple literal starts with immutable values from its compiled body. The map
  // gains its own storage before a mutation or before handing out live entries.
  private static final class Fields extends AbstractMap<Object, Object> {
    private Layout initial;
    private Map<Object, Object> mutable;

    Fields(Layout initial) {
      this.initial = initial;
    }

    private Map<Object, Object> materialize() {
      if (mutable == null) {
        mutable = LinkedHashMap.newLinkedHashMap(initial.keys().size());
        for (int i = 0; i < initial.keys().size(); i++)
          mutable.put(initial.keys().get(i), initial.values()[i]);
        initial = null;
      }
      return mutable;
    }

    @Override
    public int size() {
      return initial != null ? initial.keys().size() : mutable.size();
    }

    @Override
    public Object get(Object key) {
      if (initial == null) return mutable.get(key);
      int slot = initial.keys().indexOf(key);
      return slot < 0 ? null : initial.values()[slot];
    }

    @Override
    public boolean containsKey(Object key) {
      return initial != null ? initial.keys().indexOf(key) >= 0 : mutable.containsKey(key);
    }

    @Override
    public Object put(Object key, Object value) {
      return materialize().put(key, value);
    }

    @Override
    public Object remove(Object key) {
      return materialize().remove(key);
    }

    @Override
    public Set<Entry<Object, Object>> entrySet() {
      return materialize().entrySet();
    }
  }

  // Generated classes, and so their sites, are shared by code with the same instructions but
  // different property names, so a hit names its key.
  private record Hit(Shape shape, String key, int slot) {}

  /** An object from a literal. Its own properties are shaped from the start. */
  public static final class Literal extends JsObject {
    private static final Layout ITERATION = new Layout(List.of("value", "done"), new Object[0]);

    // Iterator results have the same two own data properties until the guest mutates them.
    public static Literal iteration(RuntimeRealm owner, Object value, boolean done) {
      return new Literal(owner, ITERATION, new Object[] {value, done});
    }

    public Literal(RuntimeRealm owner) {
      super(owner, owner.objectPrototype, new ShapedMap());
    }

    private Literal(RuntimeRealm owner, Layout initial) {
      this(owner, initial, initial.values);
    }

    private Literal(RuntimeRealm owner, Layout initial, Object[] values) {
      super(
          owner,
          owner.objectPrototype,
          initial.shape() != null
              ? new ShapedMap(initial.shape(), values)
              : new Fields(new Layout(initial.keys, values)));
    }
  }

  // Ordinary objects whose own properties are plain data in shaped slots. Other kinds of
  // object can intercept reads and writes.
  private static ShapedMap shaped(Object receiver) {
    return receiver instanceof JsObject obj
            && (obj instanceof Literal || obj.getClass() == JsObject.class)
            && obj.properties instanceof ShapedMap map
            && map.shape != null
        ? map
        : null;
  }

  // The elements of an ordinary array or of an arguments object, whose own data properties a read
  // can take as they are. A mapped index is a cell, which plain refuses.
  private static ArrayMap elementsOf(JsObject obj) {
    return (obj.array && obj.getClass() == JsObject.class || obj instanceof ArgumentsObject)
            && obj.properties instanceof ArrayMap elements
        ? elements
        : null;
  }

  private static boolean plain(Object value) {
    return !(value instanceof PropertyAccessor || value instanceof BindingCell);
  }

  public static CallSite linkRead(MethodHandles.Lookup ignored, String name, MethodType type)
      throws ReflectiveOperationException {
    if (name.startsWith("framelessPutAt")) {
      var target = MethodHandles.lookup().findStatic(WriteSite.class, "assignAt", type);
      return new ConstantCallSite(target);
    }
    if (name.startsWith("framelessPut")) {
      var target = MethodHandles.lookup().findVirtual(WriteSite.class, "assign", type);
      return new ConstantCallSite(target.bindTo(new WriteSite()));
    }
    if (name.startsWith("write")) {
      var target = MethodHandles.lookup().findVirtual(WriteSite.class, "write", type);
      return new ConstantCallSite(target.bindTo(new WriteSite()));
    }
    // Reads from code that has no frame. The site keeps its own shape.
    String method =
        name.startsWith("framelessAt")
            ? "computed"
            : name.startsWith("frameless") ? "named" : "read";
    if (HandoverStats.ON && !method.equals("read")) method += "Counted";
    var target = MethodHandles.lookup().findVirtual(ReadSite.class, method, type);
    return new ConstantCallSite(target.bindTo(new ReadSite()));
  }

  // An assignment to an existing own data property that every attribute allows, or one that adds
  // a property to an ordinary object.
  private static final class WriteSite {
    private volatile Hit last;

    // The assignment write makes without opPUT, on values in JVM locals. False if it did nothing.
    boolean assign(
        RuntimeRealm realm, Activation f, Object receiver, String key, Object value, int pc) {
      ShapedMap map = shaped(receiver);
      if (map == null)
        return receiver instanceof RegExp rx && lastIndex(realm, f, rx, key, value, pc);
      if (((JsObject) receiver).flags != null) return false;
      Shape shape = map.shape;
      Hit hit = last;
      boolean known = hit != null && hit.shape == shape && hit.key.equals(key);
      int slot = known ? hit.slot : shape.index(key);
      if (!known) {
        last = new Hit(shape, key, slot);
        realm.cacheMisses++;
      }
      if (slot < 0) return add(realm, f, (JsObject) receiver, map, key, value, pc, known);
      if (!plain(map.slots[slot])) return false;
      if (known) realm.cacheHits++;
      if (!realm.payAt(f, pc)) return false;
      map.setSlot(slot, value);
      return true;
    }

    // A regular expression keeps lastIndex as an own data property, which code that matches
    // from a position sets before each match.
    private static boolean lastIndex(
        RuntimeRealm realm, Activation f, RegExp rx, String key, Object value, int pc) {
      if (!key.equals("lastIndex")
          || !(rx.properties.get(key) instanceof Object old && plain(old))
          || !rx.attributes(key).writable()
          || !realm.payAt(f, pc)) return false;
      rx.properties.put(key, value);
      return true;
    }

    // The assignment to a computed key that write makes without opPUT: an element an ordinary
    // array has or appends, or a string key of a shaped object. A computed key can change on
    // each run, so this keeps no cache. False if it did nothing.
    static boolean assignAt(
        RuntimeRealm realm, Activation f, Object receiver, Object raw, Object value, int pc) {
      if (!(receiver instanceof JsObject obj) || obj.flags != null) return false;
      if (raw instanceof Double n) {
        int index = n.intValue();
        if (index < 0
            || index != n
            || !obj.array
            || obj.getClass() != JsObject.class
            || !(obj.properties instanceof ArrayMap elements)) return false;
        if (elements.at(index) instanceof Object item && plain(item)) {
          if (!realm.payAt(f, pc)) return false;
          elements.set(index, value);
          return true;
        }
        // An element past the end, as opPUT adds it when no prototype has the index.
        if (index != elements.count() || !elements.packed() || !obj.extensible) return false;
        String key = Values.integerString(index);
        for (JsObject proto = obj.prototype; proto != null; proto = proto.prototype)
          if (proto instanceof JsProxy
              || proto instanceof TypedArray
              || proto instanceof ModuleNamespace
              || proto.properties.containsKey(key)) return false;
        if (!realm.payAt(f, pc)) return false;
        elements.appendAt(index, value);
        return true;
      }
      if (!(raw instanceof String key) || JsObject.index(key) >= 0) return false;
      ShapedMap map = shaped(receiver);
      if (map == null) return false;
      int slot = map.shape.index(key);
      if (slot < 0) return add(realm, f, obj, map, key, value, pc, false);
      if (!plain(map.slots[slot])) return false;
      if (!realm.payAt(f, pc)) return false;
      map.setSlot(slot, value);
      return true;
    }

    // A new own property, as opPUT adds it when no prototype has the key, or when the first one
    // that has it has a data property that permits writes. A setter or a read-only value needs
    // opPUT.
    private static boolean add(
        RuntimeRealm realm,
        Activation f,
        JsObject receiver,
        ShapedMap map,
        String key,
        Object value,
        int pc,
        boolean known) {
      if (!receiver.extensible) return false;
      for (JsObject proto = receiver.prototype; proto != null; proto = proto.prototype) {
        if (proto instanceof JsProxy
            || proto instanceof TypedArray
            || proto instanceof ModuleNamespace) return false;
        Object found = proto.properties.get(key);
        if (found == null && !proto.properties.containsKey(key)) continue;
        if (!plain(found) || !proto.attributes(key).writable()) return false;
        break;
      }
      if (known) realm.cacheHits++;
      if (!realm.payAt(f, pc)) return false;
      map.put(key, value);
      return true;
    }

    void write(RuntimeRealm realm, Frame f) {
      var i = f.code.instructions().get(f.pc);
      if (i.dest() == 0 && i.data() instanceof String key) {
        Object receiver = f.regs[i.left()];
        ShapedMap map = shaped(receiver);
        if (map != null && ((JsObject) receiver).flags == null) {
          Shape shape = map.shape;
          Hit hit = last;
          int slot;
          if (hit != null && hit.shape == shape && hit.key.equals(key)) {
            slot = hit.slot;
            realm.cacheHits++;
          } else {
            slot = shape.index(key);
            last = new Hit(shape, key, slot);
            realm.cacheMisses++;
          }
          if (slot >= 0 && plain(map.slots[slot])) {
            realm.next(f);
            map.setSlot(slot, f.regs[i.right()]);
            return;
          }
        }
      }
      realm.opPUT(f);
    }
  }

  private static final class SmallKeys {
    static final String[] characters = new String[256];

    static {
      for (int i = 0; i < 256; i++) {
        characters[i] = String.valueOf((char) i);
      }
    }
  }

  private static final class ReadSite {
    private volatile Hit last;

    // The reads below are the ones read answers without opPROPERTY, on values in JVM locals.
    // They take the same step at the same pc, or answer DECLINED having done nothing.
    Object computed(RuntimeRealm realm, Activation f, Object receiver, Object raw, int pc) {
      if (raw instanceof Double n) {
        int index = n.intValue();
        if (index >= 0 && index == n) {
          if (receiver instanceof String text && index < text.length()) {
            if (!realm.payAt(f, pc)) return RuntimeRealm.DECLINED;
            char ch = text.charAt(index);
            return ch < 256 ? SmallKeys.characters[ch] : String.valueOf(ch);
          }
          if (receiver instanceof TypedArray typed && index < typed.count()) {
            if (!realm.payAt(f, pc)) return RuntimeRealm.DECLINED;
            return typed.readIndex(index);
          }
          if (receiver instanceof JsObject obj
              && elementsOf(obj) instanceof ArrayMap elements
              && elements.at(index) instanceof Object item
              && plain(item)) {
            if (!realm.payAt(f, pc)) return RuntimeRealm.DECLINED;
            return item;
          }
          raw = Values.integerString(index);
        }
      }
      if (raw instanceof String key
          && receiver instanceof JsObject obj
          && (obj.array && obj.getClass() == JsObject.class || obj instanceof Literal)) {
        Object item = obj.properties.get(key);
        if (item != null && plain(item)) {
          if (!realm.payAt(f, pc)) return RuntimeRealm.DECLINED;
          return item;
        }
      }
      return RuntimeRealm.DECLINED;
    }

    Object namedCounted(RuntimeRealm realm, Activation f, Object receiver, String key, int pc) {
      Object value = named(realm, f, receiver, key, pc);
      if (value == RuntimeRealm.DECLINED) HandoverStats.count("read declined: " + kind(receiver));
      return value;
    }

    Object computedCounted(RuntimeRealm realm, Activation f, Object receiver, Object raw, int pc) {
      Object value = computed(realm, f, receiver, raw, pc);
      if (value == RuntimeRealm.DECLINED)
        HandoverStats.count(
            "read declined at a computed key: "
                + kind(receiver)
                + "["
                + (raw == null ? "null" : raw.getClass().getSimpleName())
                + "]");
      return value;
    }

    private static String kind(Object receiver) {
      if (receiver instanceof JsObject obj)
        return obj.getClass().getSimpleName()
            + (obj.array ? " array" : "")
            + " "
            + obj.properties.getClass().getSimpleName()
            + (shaped(obj) == null ? "" : " shaped");
      return receiver == null ? "null" : receiver.getClass().getSimpleName();
    }

    Object named(RuntimeRealm realm, Activation f, Object receiver, String key, int pc) {
      if (receiver instanceof JsObject obj && obj.array && obj.getClass() == JsObject.class) {
        Object item = obj.properties.get(key);
        if (item != null && plain(item)) {
          if (!realm.payAt(f, pc)) return RuntimeRealm.DECLINED;
          return item;
        }
      }
      if (receiver instanceof String text && "length".equals(key)) {
        if (!realm.payAt(f, pc)) return RuntimeRealm.DECLINED;
        return Values.boxedNumber(text.length());
      }
      ShapedMap map = shaped(receiver);
      boolean known = false;
      if (map != null) {
        Shape shape = map.shape;
        Hit hit = last;
        known = hit != null && hit.shape == shape && hit.key.equals(key);
        int slot = known ? hit.slot : shape.index(key);
        if (!known) {
          last = new Hit(shape, key, slot);
          realm.cacheMisses++;
        }
        if (slot >= 0) {
          Object value = map.slots[slot];
          if (!plain(value)) return RuntimeRealm.DECLINED;
          if (known) realm.cacheHits++;
          if (!realm.payAt(f, pc)) return RuntimeRealm.DECLINED;
          return value;
        }
      }
      // A function: its own data properties, then its prototypes. A function without its own
      // prototype, caller or arguments property needs opPROPERTY, which makes the prototype
      // object or gives the legacy values.
      JsObject obj;
      if (receiver instanceof Closure || receiver instanceof Builtin) {
        obj = (JsObject) receiver;
        if (!obj.properties.containsKey(key)
            && (key.equals("prototype") || key.equals("caller") || key.equals("arguments")))
          return RuntimeRealm.DECLINED;
      } else if (receiver instanceof String) {
        // A method of a string comes from String.prototype, as opPROPERTY finds it, after the
        // realm has installed the string built-ins. An index key needs opPROPERTY.
        if (!realm.stringsReady || JsObject.index(key) >= 0) return RuntimeRealm.DECLINED;
        obj = realm.stringPrototype;
      } else if (receiver instanceof JsObject object
          && (object.getClass() == JsObject.class
              || object instanceof Literal
              || object instanceof RegExp)) obj = object;
      else if (receiver instanceof ArgumentsObject arguments) {
        // Only its own data properties. A mapped index is a cell, which plain refuses.
        Object item = arguments.properties.get(key);
        if (item == null || !plain(item) || !realm.payAt(f, pc)) return RuntimeRealm.DECLINED;
        return item;
      } else return RuntimeRealm.DECLINED;
      // Not an own slot: what opPROPERTY finds along the prototypes of an ordinary object,
      // unless finding it could run anything.
      Object found = Engine.UNDEFINED;
      for (JsObject current = obj; current != null; current = current.prototype) {
        if (current instanceof ModuleNamespace
            || current instanceof TypedArray
            || current instanceof JsProxy) return RuntimeRealm.DECLINED;
        Object value = current.properties.get(key);
        if (value == null && !current.properties.containsKey(key)) continue;
        if (!plain(value)) return RuntimeRealm.DECLINED;
        found = value;
        break;
      }
      if (known) realm.cacheHits++;
      if (!realm.payAt(f, pc)) return RuntimeRealm.DECLINED;
      return found;
    }

    void read(RuntimeRealm realm, Frame f) {
      var i = f.code.instructions().get(f.pc);
      Object receiver = f.regs[i.left()];
      Object raw = i.data() instanceof Integer slot ? f.regs[slot] : i.data();
      if (raw instanceof Double n) {
        int index = n.intValue();
        if (index >= 0 && index == n) {
          if (receiver instanceof String text && index < text.length()) {
            realm.next(f);
            char ch = text.charAt(index);
            f.regs[i.dest()] = ch < 256 ? SmallKeys.characters[ch] : String.valueOf(ch);
            return;
          }
          if (receiver instanceof TypedArray typed && index < typed.count()) {
            realm.next(f);
            f.regs[i.dest()] = typed.readIndex(index);
            return;
          }
          if (receiver instanceof JsObject obj
              && elementsOf(obj) instanceof ArrayMap elements
              && elements.at(index) instanceof Object item
              && plain(item)) {
            realm.next(f);
            f.regs[i.dest()] = item;
            return;
          }
          raw = Values.integerString(index);
        }
      }
      if (raw instanceof String key
          && receiver instanceof JsObject obj
          && (obj.array && obj.getClass() == JsObject.class
              || obj instanceof Literal && i.data() instanceof Integer)) {
        // Computed keys can alternate on every iteration. Avoid populating a shape
        // cache on each key change. Missing properties and getters need full lookup.
        Object item = obj.properties.get(key);
        if (item != null && !(item instanceof PropertyAccessor || item instanceof BindingCell)) {
          realm.next(f);
          f.regs[i.dest()] = item;
          return;
        }
      }
      if (receiver instanceof String text && "length".equals(i.data()) && i.right() == 0) {
        realm.next(f);
        f.regs[i.dest()] = Values.boxedNumber(text.length());
        return;
      }
      if (i.data() instanceof String key && i.right() == 0) {
        ShapedMap map = shaped(receiver);
        if (map != null) {
          Shape shape = map.shape;
          Hit hit = last;
          int slot;
          if (hit != null && hit.shape == shape && hit.key.equals(key)) {
            slot = hit.slot;
            realm.cacheHits++;
          } else {
            slot = shape.index(key);
            last = new Hit(shape, key, slot);
            realm.cacheMisses++;
          }
          Object value;
          if (slot >= 0 && plain(value = map.slots[slot])) {
            realm.next(f);
            f.regs[i.dest()] = value;
            return;
          }
        }
      }
      realm.opPROPERTY(f);
    }
  }
}
