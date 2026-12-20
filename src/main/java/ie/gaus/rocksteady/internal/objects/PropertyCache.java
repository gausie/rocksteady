package ie.gaus.rocksteady.internal.objects;

import ie.gaus.rocksteady.internal.binary.TypedArray;
import ie.gaus.rocksteady.internal.runtime.BindingCell;
import ie.gaus.rocksteady.internal.runtime.Frame;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import ie.gaus.rocksteady.internal.runtime.Values;
import java.lang.invoke.*;
import java.util.*;

// Only literal objects participate. A shape describes ordered own string keys.
// The per-site cache retains no object, property value or realm.
public final class PropertyCache {
  public record Layout(List<String> keys, Object[] values) {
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

  private record Hit(List<String> keys, String key, int slot) {}

  public static final class Literal extends JsObject {
    private static final List<String> ITERATION_KEYS = List.of("value", "done");

    // Iterator results have the same two own data properties until the guest mutates them.
    public static Literal iteration(RuntimeRealm owner, Object value, boolean done) {
      return new Literal(owner, new Layout(ITERATION_KEYS, new Object[] {value, done}));
    }

    Layout layout;
    int reads;

    public void invalidate() {
      layout = null;
      reads = 0;
    }

    public Literal(RuntimeRealm owner) {
      super(owner, owner.objectPrototype);
    }

    private Literal(RuntimeRealm owner, Layout initial) {
      super(owner, owner.objectPrototype, new Fields(initial));
    }

    Layout layout() {
      if (properties instanceof Fields fields && fields.initial != null) return fields.initial;
      if (layout != null) return layout;
      // A single lookup costs less than materializing the ordered slots.
      if (properties.size() > 16 || reads > 2) return null;
      if (reads++ < 2) return null;
      List<String> names = new ArrayList<>();
      for (Object k : properties.keySet()) {
        if (!(k instanceof String name) || name.length() > 128) return null;
        names.add(name);
      }
      var keys = owner.shapes.computeIfAbsent(List.copyOf(names), x -> x);
      if (owner.shapes.size() > 256) owner.shapes.pollFirstEntry();
      return layout = new Layout(keys, properties.values().toArray());
    }

    @Override
    public void write(Object key, Object value) {
      invalidate();
      super.write(key, value);
    }

    @Override
    public void remove(Object key) {
      invalidate();
      super.remove(key);
    }
  }

  public static CallSite linkRead(MethodHandles.Lookup ignored, String name, MethodType type)
      throws ReflectiveOperationException {
    var target = MethodHandles.lookup().findVirtual(ReadSite.class, "read", type);
    return new ConstantCallSite(target.bindTo(new ReadSite()));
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
      if (i.data() instanceof String key && receiver instanceof Literal obj) {
        Layout layout = obj.layout();
        if (layout != null) {
          Hit hit = last;
          int slot;
          if (hit != null && hit.keys == layout.keys && hit.key.equals(key)) {
            slot = hit.slot;
            realm.cacheHits++;
          } else {
            slot = layout.keys.indexOf(key);
            if (slot >= 0) last = new Hit(layout.keys, key, slot);
          }
          if (slot >= 0
              && !(layout.values[slot] instanceof PropertyAccessor
                  || layout.values[slot] instanceof BindingCell)) {
            realm.next(f);
            f.regs[i.dest()] = layout.values[slot];
            return;
          }
        }
      }
      realm.opPROPERTY(f);
    }
  }
}
