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
import ie.gaus.rocksteady.internal.runtime.Rope;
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

  // Functions start with only length and name, in shaped slots that the function copies before
  // its first write. Their shapes come from their own root, so a property site can find a method
  // of Function.prototype for a function receiver with shapes alone.
  private static final Shape FUNCTION_KEYS = Shape.FUNCTIONS.with("length").with("name");

  private static final class Anonymous {
    static final Object[][] values = new Object[8][];

    static {
      for (int i = 0; i < values.length; i++) values[i] = new Object[] {Values.boxedNumber(i), ""};
    }
  }

  public static Map<Object, Object> functionFields(int arity, String name) {
    return new ShapedMap(
        FUNCTION_KEYS,
        "".equals(name) && arity >= 0 && arity < Anonymous.values.length
            ? Anonymous.values[arity]
            : new Object[] {Values.boxedNumber(arity), name});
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

    // The object that holds the key, from the first object after the receiver. If no object has
    // the key, the result is END. Null if a shape on the way is different.
    Object holder(JsObject p) {
      JsObject last = null;
      for (Shape s : chain) {
        if (p == null || shapeOf(p) != s) return null;
        last = p;
        p = p.prototype;
      }
      return slot >= 0 ? last : p == null ? END : null;
    }

    // The value this entry finds, or MISS. Accessors and binding cells need the general path.
    // The walk starts at next, the first object after the receiver.
    Object read(JsObject next, ShapedMap map) {
      Object value;
      if (chain != null) {
        Object holder = holder(next);
        if (holder == null) return MISS;
        if (holder == END) return Engine.UNDEFINED;
        JsObject h = (JsObject) holder;
        value = h.slots != null ? h.slots[slot] : named(h).slots[slot];
      } else value = map.slots[slot];
      return value instanceof PropertyAccessor || value instanceof BindingCell ? MISS : value;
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

  private static final Object MISS = new Object(), END = new Object();

  // A function has attributes for some keys without flags, so only a plain object can skip the
  // attributes.
  private static boolean writable(JsObject holder, Object value, String key) {
    return plain(value)
        && (holder.flags == null
                && (holder.getClass() == JsObject.class || holder instanceof Literal)
            || holder.attributes(key).writable());
  }

  // The shape that proves which string keys an object on the way to a holder has, or null. The
  // root of a shape tells the kind of object, so a shape that matches an entry also proves the
  // kind. For an array, the shape proves the named keys, which excludes length and the indices.
  public static Shape shapeOf(JsObject p) {
    if (p.shape != null) return p.shape;
    Map<Object, Object> own = p.properties;
    if (own instanceof ShapedMap map) return map.shape;
    if (own instanceof ArrayMap elements && p.array && p.getClass() == JsObject.class)
      return elements.namedShape();
    return null;
  }

  // The shape of an object on the way to a holder for a site with this key, or null if the
  // shape cannot prove what the object has.
  private static Shape shapeOf(JsObject p, String key) {
    if (p.properties instanceof ArrayMap && (key.equals("length") || JsObject.index(key) >= 0))
      return null;
    return shapeOf(p);
  }

  // The slots of an object whose shape an entry matched.
  private static ShapedMap named(JsObject holder) {
    return holder.properties instanceof ShapedMap map
        ? map
        : ((ArrayMap) holder.properties).named();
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

  // A key that a function without its own property of that name gives in a special way.
  private static boolean special(JsObject obj, String key) {
    return (obj instanceof Closure || obj instanceof Builtin)
        && (key.equals("prototype") || key.equals("caller") || key.equals("arguments"))
        && !obj.properties.containsKey(key);
  }

  // Objects whose reads are ordinary and whose own string keys a shape proves. A function needs
  // a test of special first.
  private static ShapedMap readable(Object receiver) {
    return receiver instanceof JsObject obj
            && (obj instanceof Literal
                || obj.getClass() == JsObject.class
                || obj instanceof RegExp
                || obj instanceof Closure
                || obj instanceof Builtin)
            && obj.properties instanceof ShapedMap map
            && map.shape != null
        ? map
        : null;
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
  static ArrayMap elementsOf(JsObject obj) {
    return (obj.array && obj.getClass() == JsObject.class || obj instanceof ArgumentsObject)
            && obj.properties instanceof ArrayMap elements
        ? elements
        : null;
  }

  static boolean plain(Object value) {
    return !(value instanceof PropertyAccessor || value instanceof BindingCell);
  }

  public static CallSite linkRead(MethodHandles.Lookup ignored, String name, MethodType type)
      throws ReflectiveOperationException {
    // Element sites whose key is a double.
    if (name.startsWith("putIndex"))
      return new ConstantCallSite(
          MethodHandles.lookup().findStatic(ElementSites.class, "write", type));
    if (name.startsWith("index"))
      return new ConstantCallSite(
          MethodHandles.lookup().findStatic(ElementSites.class, "read", type));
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
            : name.startsWith("framelessMethod")
                ? "method"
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
    // C2 copies this method into each site, so it tests only the first entry for a write to an
    // own slot. The other cases, adds too, are in entry, which is too large for C2 to copy.
    boolean assign(
        RuntimeRealm realm, Activation f, Object receiver, String key, Object value, int pc) {
      Entry e = entries;
      if (receiver instanceof JsObject obj
          && obj.flags == null
          && e != null
          && obj.shape == e.shape
          && e.next == null
          && e.key == key
          && !(obj.slots[e.slot] instanceof PropertyAccessor)
          && !(obj.slots[e.slot] instanceof BindingCell)) realm.cacheHits++;
      else if ((e = entry(realm, receiver, key)) == null)
        return assignOther(realm, f, receiver, key, value, pc);
      if (realm.exact && !realm.payAt(f, pc)) return false;
      e.apply((ShapedMap) ((JsObject) receiver).properties, value);
      return true;
    }

    // An assignment that no entry can make.
    private static boolean assignOther(
        RuntimeRealm realm, Activation f, Object receiver, String key, Object value, int pc) {
      ShapedMap map = shaped(receiver);
      if (map == null)
        return receiver instanceof RegExp rx && lastIndex(realm, f, rx, key, value, pc);
      JsObject obj = (JsObject) receiver;
      if (obj.flags != null || map.shape.index(key) >= 0) return false;
      return add(realm, f, obj, map, key, value, pc, false);
    }

    // The entry that applies to the receiver now, from the entries or learned now, or null. A
    // learned entry is for a write to an own data property, or for an add: each prototype on the
    // way is shaped, and none has the key or the first that has it has data that permits writes.
    // A matched entry for an add proves that the prototypes still allow it. Attributes are not in
    // the shape, so they are read again.
    private Entry entry(RuntimeRealm realm, Object receiver, String key) {
      if (!(receiver instanceof JsObject obj)
          || !(obj.properties instanceof ShapedMap map)
          || obj.flags != null) return null;
      Shape shape = map.shape;
      for (Entry e = entries; e != null; e = e.rest)
        if (e.shape == shape && e.names(key)) {
          boolean writes;
          if (e.next == null) writes = plain(map.slots[e.slot]);
          else if (!obj.extensible) writes = false;
          else {
            Object holder = e.holder(obj.prototype);
            writes =
                holder == END
                    || holder != null
                        && writable((JsObject) holder, named((JsObject) holder).slots[e.slot], key);
          }
          if (writes) {
            realm.cacheHits++;
            return e;
          }
          break;
        }
      if (shaped(receiver) == null) return null;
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
          || realm.exact && !realm.payAt(f, pc)) return false;
      rx.properties.put(key, value);
      return true;
    }

    // The assignment to a computed key that write makes without opPUT: an element an ordinary
    // array has or appends, or a string key of a shaped object. A computed key can change on
    // each run, so this keeps no cache. False if it did nothing.
    static boolean assignAt(
        RuntimeRealm realm, Activation f, Object receiver, Object raw, Object value, int pc) {
      if (raw instanceof Double n) return ElementSites.write(realm, f, receiver, n, value, pc);
      if (!(receiver instanceof JsObject obj) || obj.flags != null) return false;
      if (!(raw instanceof String key) || JsObject.index(key) >= 0) return false;
      ShapedMap map = shaped(receiver);
      if (map == null) return false;
      int slot = map.shape.index(key);
      if (slot < 0) return add(realm, f, obj, map, key, value, pc, false);
      if (!plain(map.slots[slot])) return false;
      if (realm.exact && !realm.payAt(f, pc)) return false;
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
      if (realm.exact && !realm.payAt(f, pc)) return false;
      map.put(key, value);
      return true;
    }

    void write(RuntimeRealm realm, Frame f) {
      var i = f.code.instructions().get(f.pc);
      if (i.dest() == 0 && i.data() instanceof String key) {
        Object receiver = f.regs[i.left()];
        Entry e = entry(realm, receiver, key);
        if (e != null) {
          realm.next(f);
          e.apply((ShapedMap) ((JsObject) receiver).properties, f.regs[i.right()]);
          return;
        }
      }
      realm.opPUT(f);
    }
  }

  // Gives the string of one character. Most characters need no new string.
  static String character(char ch) {
    return ch < 256 ? SmallKeys.characters[ch] : String.valueOf(ch);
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
      if (raw instanceof Double n) return ElementSites.read(realm, f, receiver, n, pc);
      // An own data property of an ordinary object. Anything else needs opPROPERTY.
      if (raw instanceof String key
          && receiver instanceof JsObject obj
          && (obj.getClass() == JsObject.class || obj instanceof Literal)) {
        Object item = obj.properties.get(key);
        if (item != null && plain(item)) {
          if (realm.exact && !realm.payAt(f, pc)) return RuntimeRealm.DECLINED;
          return item;
        }
      }
      return RuntimeRealm.DECLINED;
    }

    Object methodCounted(RuntimeRealm realm, Activation f, Object receiver, String key, int pc) {
      Object value = method(realm, f, receiver, key, pc);
      if (value == RuntimeRealm.DECLINED) HandoverStats.count("read declined: " + kind(receiver));
      return value;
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

    // A read the entries answer. C2 copies this method into each site, so it tests only the first
    // entry for an own slot, with the shape and slots that the receiver keeps in its fields. The
    // other cases are in find, which is too large for C2 to copy. A test of the prototypes here
    // made Box2D and RayTrace slower on the 4-core VM.
    Object named(RuntimeRealm realm, Activation f, Object receiver, String key, int pc) {
      Entry e = entries;
      Object value = MISS;
      if (receiver instanceof JsObject obj
          && e != null
          && obj.shape == e.shape
          && e.chain == null
          && e.key == key) {
        value = obj.slots[e.slot];
        if (value instanceof PropertyAccessor || value instanceof BindingCell) value = MISS;
        else realm.cacheHits++;
      }
      if (value == MISS) value = find(realm, receiver, key);
      return value != RuntimeRealm.DECLINED && (!realm.exact || realm.payAt(f, pc))
          ? value
          : RuntimeRealm.DECLINED;
    }

    // A read whose value is the callee of a call on the same receiver. Such a read mostly finds
    // a method on the first prototype, so this tests that case first. It is apart from named,
    // because the larger test there made Box2D and RayTrace slower.
    Object method(RuntimeRealm realm, Activation f, Object receiver, String key, int pc) {
      Entry e = entries;
      if (e != null && e.key == key && e.slot >= 0 && e.chain != null && e.chain.length == 1) {
        Object value = MISS;
        if (receiver instanceof JsObject obj) {
          JsObject next = obj.prototype;
          if (obj.shape == e.shape) {
            if (next != null && next.shape == e.chain[0]) value = next.slots[e.slot];
          } else if (obj.array
              && obj.getClass() == JsObject.class
              && obj.properties instanceof ArrayMap elements
              && elements.namedShape() == e.shape) value = e.read(next, null);
        } else if (receiver instanceof String && e.shape == Shape.STRINGS) {
          JsObject next = realm.stringPrototype;
          if (next.shape == e.chain[0]) value = next.slots[e.slot];
        }
        if (value != MISS && !(value instanceof PropertyAccessor || value instanceof BindingCell)) {
          realm.cacheHits++;
          return !realm.exact || realm.payAt(f, pc) ? value : RuntimeRealm.DECLINED;
        }
      }
      return named(realm, f, receiver, key, pc);
    }

    // The value an entry gives for a string or an array receiver, or MISS. A string has no own
    // key that a site entry names, and the shape of an array proves its named keys.
    private Object cachedOther(RuntimeRealm realm, Object receiver, String key) {
      Shape shape;
      JsObject next;
      ShapedMap own = null;
      if (receiver instanceof String || receiver instanceof Rope) {
        shape = Shape.STRINGS;
        next = realm.stringPrototype;
      } else if (receiver instanceof JsObject obj
          && obj.array
          && obj.getClass() == JsObject.class
          && obj.properties instanceof ArrayMap elements) {
        shape = elements.namedShape();
        own = elements.named();
        next = obj.prototype;
      } else return MISS;
      for (Entry e = entries; e != null; e = e.rest)
        if (e.shape == shape && e.names(key)) return e.read(next, own);
      return MISS;
    }

    // What opPROPERTY finds, or DECLINED if finding it could run anything. Takes no step. The
    // entries answer first. Else a receiver gets an entry if a shape proves its own keys and each
    // object on the way to the holder is shaped.
    private Object find(RuntimeRealm realm, Object receiver, String key) {
      Object hit;
      if (receiver instanceof JsObject obj && obj.properties instanceof ShapedMap map) {
        hit = MISS;
        Shape own = map.shape;
        for (Entry e = entries; e != null; e = e.rest)
          if (e.shape == own && e.names(key)) {
            hit = e.read(obj.prototype, map);
            break;
          }
      } else hit = cachedOther(realm, receiver, key);
      if (hit != MISS) {
        realm.cacheHits++;
        return hit;
      }
      if (receiver instanceof JsObject obj && obj.array && obj.getClass() == JsObject.class) {
        Object item = obj.properties.get(key);
        if (item != null && plain(item)) return item;
      }
      if (receiver instanceof CharSequence text
          && (text instanceof String || text instanceof Rope)
          && "length".equals(key)) return Values.boxedNumber(text.length());
      // The shape that proves the own keys of the receiver, for an entry. Null if none does.
      Shape shape = null;
      // The first object to search. For a receiver with a shape, the receiver lacks the key, so
      // the search starts at its prototype.
      JsObject start;
      ShapedMap map = readable(receiver);
      if (map != null) {
        JsObject obj = (JsObject) receiver;
        // A function without its own prototype, caller or arguments property needs opPROPERTY,
        // which makes the prototype object or gives the legacy values.
        if (special(obj, key)) return RuntimeRealm.DECLINED;
        int slot = map.shape.index(key);
        if (slot >= 0) {
          Object value = map.slots[slot];
          if (!plain(value)) return RuntimeRealm.DECLINED;
          remember(realm, map.shape, key, slot, null);
          return value;
        }
        shape = map.shape;
        start = obj.prototype;
      } else if (receiver instanceof String || receiver instanceof Rope) {
        // A method of a string comes from String.prototype, as opPROPERTY finds it, after the
        // realm has installed the string built-ins. An index key needs opPROPERTY.
        if (!realm.stringsReady || JsObject.index(key) >= 0) return RuntimeRealm.DECLINED;
        shape = Shape.STRINGS;
        start = realm.stringPrototype;
      } else if (receiver instanceof JsObject object
          && (object.getClass() == JsObject.class
              || object instanceof Literal
              || object instanceof RegExp
              || object instanceof Closure
              || object instanceof Builtin)) {
        if (special(object, key)) return RuntimeRealm.DECLINED;
        start = object;
        // The shape of the named keys proves that the array does not have the key, because the
        // check above found no own data property.
        if (object.array
            && object.getClass() == JsObject.class
            && shapeOf(object, key) instanceof Shape named
            && !object.properties.containsKey(key)) {
          shape = named;
          start = object.prototype;
        }
      } else if (receiver instanceof ArgumentsObject arguments) {
        // Only its own data properties. A mapped index is a cell, which plain refuses.
        Object item = arguments.properties.get(key);
        return item == null || !plain(item) ? RuntimeRealm.DECLINED : item;
      } else if (receiver instanceof TypedArray typed
          && key.equals("length")
          && ElementSites.typedLength(typed) instanceof Double length) {
        return length;
      } else return RuntimeRealm.DECLINED;
      // What opPROPERTY finds along the prototypes, unless finding it could run anything.
      Shape[] chain = shape != null ? new Shape[CachePolicy.PROTOTYPE_HOPS] : null;
      int hops = 0, slot = -1;
      Object found = Engine.UNDEFINED;
      for (JsObject current = start; current != null; current = current.prototype) {
        if (current instanceof ModuleNamespace
            || current instanceof TypedArray
            || current instanceof JsProxy) return RuntimeRealm.DECLINED;
        if (current != receiver && special(current, key)) return RuntimeRealm.DECLINED;
        if (chain != null)
          if (hops < chain.length && shapeOf(current, key) instanceof Shape s) chain[hops++] = s;
          else chain = null;
        Object value = current.properties.get(key);
        if (value == null && !current.properties.containsKey(key)) continue;
        if (!plain(value)) return RuntimeRealm.DECLINED;
        found = value;
        if (chain != null) slot = chain[hops - 1].index(key);
        break;
      }
      if (chain != null) remember(realm, shape, key, slot, Arrays.copyOf(chain, hops));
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
          if (receiver instanceof JsObject obj && elementsOf(obj) instanceof ArrayMap elements) {
            Object item = elements.at(index);
            if (item != null ? plain(item) : elements.present(index)) {
              realm.next(f);
              f.regs[i.dest()] = item;
              return;
            }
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
      if (receiver instanceof TypedArray typed
          && "length".equals(i.data())
          && i.right() == 0
          && ElementSites.typedLength(typed) instanceof Double length) {
        realm.next(f);
        f.regs[i.dest()] = length;
        return;
      }
      if (i.data() instanceof String key && i.right() == 0) {
        Object value = find(realm, receiver, key);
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
