package ie.gaus.rocksteady.internal.objects;

import ie.gaus.rocksteady.internal.binary.TypedArray;
import ie.gaus.rocksteady.internal.runtime.BindingCell;
import ie.gaus.rocksteady.internal.runtime.Frame;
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
      Object[] values = new Object[items.length + 1];
      values[0] = (double) items.length;
      for (int i = 0; i < items.length; i++) {
        realm.charge(2);
        values[i + 1] = items[i] instanceof Layout fields ? fields.instantiate(realm) : items[i];
      }
      return new Fields(new Layout(new ArrayKeys(items.length), values));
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

  // Slot zero holds length. Generate index strings only when the array needs a map.
  private static final class ArrayKeys extends AbstractList<String> {
    private final int length;

    ArrayKeys(int length) {
      this.length = length;
    }

    public int size() {
      return length + 1;
    }

    public String get(int slot) {
      Objects.checkIndex(slot, size());
      return slot == 0 ? "length" : Values.integerString(slot - 1);
    }

    public int indexOf(Object key) {
      if ("length".equals(key)) return 0;
      long index = JsObject.index(key);
      return index < 0 || index >= length ? -1 : (int) index + 1;
    }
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

  private static boolean plain(Object value) {
    return !(value instanceof PropertyAccessor || value instanceof BindingCell);
  }

  public static CallSite linkRead(MethodHandles.Lookup ignored, String name, MethodType type)
      throws ReflectiveOperationException {
    if (name.startsWith("write")) {
      var target = MethodHandles.lookup().findVirtual(WriteSite.class, "write", type);
      return new ConstantCallSite(target.bindTo(new WriteSite()));
    }
    var target = MethodHandles.lookup().findVirtual(ReadSite.class, "read", type);
    return new ConstantCallSite(target.bindTo(new ReadSite()));
  }

  // An assignment to an existing own data property that every attribute allows.
  private static final class WriteSite {
    private volatile Hit last;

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
              && obj.array
              && obj.properties instanceof Fields fields
              && fields.initial != null
              && index < fields.initial.values.length - 1) {
            realm.next(f);
            f.regs[i.dest()] = fields.initial.values[index + 1];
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
