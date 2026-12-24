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

// Plain objects keep their own properties in shaped slots. A site remembers, for a few receiver
// shapes, where its key is: an own slot, or a slot of a prototype that the shapes on the way
// prove. The per-site cache retains no object, property value or realm.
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

  // What a site knows for one receiver shape. A shape fixes the own keys of an object, so shapes
  // alone prove where a key is along the prototypes, whatever the objects are. An entry holds
  // shapes and strings only. Baseline classes are shared by code with different property names,
  // so an entry names its key.
  private static final class Entry {
    final Shape shape;
    final String key;
    // The slot in the holder, or -1 if no object on the way has the key.
    final int slot;
    // The shapes of the prototypes after the receiver, up to the holder or to the end of the
    // chain. Null if the receiver has the key.
    final Shape[] chain;
    // The shape after an add, or null for a write to an existing slot.
    final Shape next;
    final Entry rest;

    Entry(Shape shape, String key, int slot, Shape[] chain, Shape next, Entry rest) {
      this.shape = shape;
      this.key = key;
      this.slot = slot;
      this.chain = chain;
      this.next = next;
      this.rest = rest;
    }

    // The object that holds the key, or the last object if none has it. Null if a shape on the
    // way is different.
    JsObject holder(JsObject obj) {
      JsObject p = obj;
      for (Shape s : chain) {
        p = p.prototype;
        if (p == null || !(p.properties instanceof ShapedMap m) || m.shape != s) return null;
      }
      return slot < 0 && p.prototype != null ? null : p;
    }

    // The value this entry finds, or MISS. Accessors and binding cells need the general path.
    Object read(JsObject obj, ShapedMap map) {
      if (chain != null) {
        JsObject holder = holder(obj);
        if (holder == null) return MISS;
        if (slot < 0) return Engine.UNDEFINED;
        map = (ShapedMap) holder.properties;
      }
      Object value = map.slots[slot];
      return value instanceof PropertyAccessor || value instanceof BindingCell ? MISS : value;
    }

    // True if this write entry applies to the object now. An add can shadow a data property of a
    // prototype that permits writes. Attributes are not in the shape, so they are read again.
    boolean writes(JsObject obj, ShapedMap map) {
      if (next == null) return plain(map.slots[slot]);
      if (!obj.extensible) return false;
      JsObject holder = holder(obj);
      if (holder == null) return false;
      return slot < 0 || writable(holder, ((ShapedMap) holder.properties).slots[slot], key);
    }

    void apply(ShapedMap map, Object value) {
      if (next == null) map.setSlot(slot, value);
      else map.append(next, value);
    }

    boolean names(String other) {
      return key == other || key.equals(other);
    }

    // This entry in front of the others, without an older entry for the same shape and key.
    Entry before(Entry others) {
      Entry[] kept = new Entry[CachePolicy.SITE_ENTRIES - 1];
      int n = 0;
      for (Entry e = others; e != null && n < kept.length; e = e.rest)
        if (e.shape != shape || !e.names(key)) kept[n++] = e;
      Entry list = null;
      while (n > 0) {
        Entry e = kept[--n];
        list = new Entry(e.shape, e.key, e.slot, e.chain, e.next, list);
      }
      return new Entry(shape, key, slot, chain, next, list);
    }
  }

  private static final Object MISS = new Object();

  private static boolean writable(JsObject holder, Object value, String key) {
    return plain(value) && (holder.flags == null || holder.attributes(key).writable());
  }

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
    private Entry entries;

    // The assignment write makes without opPUT, on values in JVM locals. False if it did nothing.
    // This part is small so that C2 inlines it into each site.
    boolean assign(
        RuntimeRealm realm, Activation f, Object receiver, String key, Object value, int pc) {
      Entry e = cached(receiver, key);
      if (e == null || !realm.payAt(f, pc)) return assignSlow(realm, f, receiver, key, value, pc);
      realm.cacheHits++;
      e.apply((ShapedMap) ((JsObject) receiver).properties, value);
      return true;
    }

    // The entry for the receiver that applies now, or null.
    private Entry cached(Object receiver, String key) {
      if (receiver instanceof JsObject obj
          && obj.properties instanceof ShapedMap map
          && obj.flags == null) {
        Shape shape = map.shape;
        for (Entry e = entries; e != null; e = e.rest)
          if (e.shape == shape && e.names(key)) return e.writes(obj, map) ? e : null;
      }
      return null;
    }

    private boolean assignSlow(
        RuntimeRealm realm, Activation f, Object receiver, String key, Object value, int pc) {
      ShapedMap map = shaped(receiver);
      if (map == null)
        return receiver instanceof RegExp rx && lastIndex(realm, f, rx, key, value, pc);
      JsObject obj = (JsObject) receiver;
      if (obj.flags != null) return false;
      Entry e = learn(realm, obj, map, key);
      if (e != null) {
        if (!realm.payAt(f, pc)) return false;
        e.apply(map, value);
        return true;
      }
      if (map.shape.index(key) >= 0) return false;
      return add(realm, f, obj, map, key, value, pc, false);
    }

    // An entry for a write to an own data property, or for an add: each prototype on the way is
    // shaped, and none has the key or the first that has it has data that permits writes. Null
    // if the write needs a closer look.
    private Entry learn(RuntimeRealm realm, JsObject obj, ShapedMap map, String key) {
      Shape shape = map.shape;
      int slot = shape.index(key);
      if (slot >= 0)
        return plain(map.slots[slot]) ? remember(realm, shape, key, slot, null, null) : null;
      if (!obj.extensible) return null;
      Shape[] chain = new Shape[CachePolicy.PROTOTYPE_HOPS];
      int hops = 0;
      for (JsObject p = obj.prototype; p != null; p = p.prototype) {
        if (hops == chain.length || !(p.properties instanceof ShapedMap m) || m.shape == null)
          return null;
        chain[hops++] = m.shape;
        slot = m.shape.index(key);
        if (slot >= 0) {
          if (!writable(p, m.slots[slot], key)) return null;
          break;
        }
      }
      Shape next = shape.with(key);
      if (next == null) return null;
      return remember(realm, shape, key, slot, Arrays.copyOf(chain, hops), next);
    }

    private Entry remember(
        RuntimeRealm realm, Shape shape, String key, int slot, Shape[] chain, Shape next) {
      realm.cacheMisses++;
      Entry e = new Entry(shape, key, slot, chain, next, null).before(entries);
      entries = e;
      return e;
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
        Entry e = cached(receiver, key);
        if (e != null) realm.cacheHits++;
        else {
          ShapedMap map = shaped(receiver);
          if (map != null && ((JsObject) receiver).flags == null)
            e = learn(realm, (JsObject) receiver, map, key);
        }
        if (e != null) {
          realm.next(f);
          e.apply((ShapedMap) ((JsObject) receiver).properties, f.regs[i.right()]);
          return;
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
    private Entry entries;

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

    // A read the entries answer. This part is small so that C2 inlines it into each site.
    Object named(RuntimeRealm realm, Activation f, Object receiver, String key, int pc) {
      Object value = cached(receiver, key);
      if (value == MISS) return namedSlow(realm, f, receiver, key, pc);
      if (!realm.payAt(f, pc)) return RuntimeRealm.DECLINED;
      realm.cacheHits++;
      return value;
    }

    // The value an entry gives for the receiver, or MISS.
    private Object cached(Object receiver, String key) {
      if (receiver instanceof JsObject obj && obj.properties instanceof ShapedMap map) {
        Shape shape = map.shape;
        for (Entry e = entries; e != null; e = e.rest)
          if (e.shape == shape && e.names(key)) return e.read(obj, map);
      }
      return MISS;
    }

    private Object namedSlow(
        RuntimeRealm realm, Activation f, Object receiver, String key, int pc) {
      Object value = resolve(realm, receiver, key);
      if (value == RuntimeRealm.DECLINED || !realm.payAt(f, pc)) return RuntimeRealm.DECLINED;
      return value;
    }

    // What opPROPERTY finds, or DECLINED if finding it could run anything. Takes no step. A
    // shaped receiver gets an entry if every object on the way to the holder is shaped.
    private Object resolve(RuntimeRealm realm, Object receiver, String key) {
      if (receiver instanceof JsObject obj && obj.array && obj.getClass() == JsObject.class) {
        Object item = obj.properties.get(key);
        if (item != null && plain(item)) return item;
      }
      if (receiver instanceof String text && "length".equals(key))
        return Values.boxedNumber(text.length());
      ShapedMap map = shaped(receiver);
      if (map != null) {
        int slot = map.shape.index(key);
        if (slot >= 0) {
          Object value = map.slots[slot];
          if (!plain(value)) return RuntimeRealm.DECLINED;
          remember(realm, map.shape, key, slot, null);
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
        return item == null || !plain(item) ? RuntimeRealm.DECLINED : item;
      } else return RuntimeRealm.DECLINED;
      // Not an own slot: what opPROPERTY finds along the prototypes of an ordinary object,
      // unless finding it could run anything. The shaped receiver does not have the key, so the
      // walk starts at its prototype.
      Shape[] chain = map != null ? new Shape[CachePolicy.PROTOTYPE_HOPS] : null;
      int hops = 0, slot = -1;
      Object found = Engine.UNDEFINED;
      for (JsObject current = map != null ? obj.prototype : obj;
          current != null;
          current = current.prototype) {
        if (current instanceof ModuleNamespace
            || current instanceof TypedArray
            || current instanceof JsProxy) return RuntimeRealm.DECLINED;
        if (chain != null)
          if (hops < chain.length && current.properties instanceof ShapedMap m && m.shape != null)
            chain[hops++] = m.shape;
          else chain = null;
        Object value = current.properties.get(key);
        if (value == null && !current.properties.containsKey(key)) continue;
        if (!plain(value)) return RuntimeRealm.DECLINED;
        found = value;
        if (chain != null) slot = chain[hops - 1].index(key);
        break;
      }
      if (chain != null) remember(realm, map.shape, key, slot, Arrays.copyOf(chain, hops));
      return found;
    }

    private void remember(RuntimeRealm realm, Shape shape, String key, int slot, Shape[] chain) {
      realm.cacheMisses++;
      entries = new Entry(shape, key, slot, chain, null, null).before(entries);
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
        Object value = cached(receiver, key);
        if (value != MISS) realm.cacheHits++;
        else value = resolve(realm, receiver, key);
        if (value != RuntimeRealm.DECLINED) {
          realm.next(f);
          f.regs[i.dest()] = value;
          return;
        }
      }
      realm.opPROPERTY(f);
    }
  }
}
