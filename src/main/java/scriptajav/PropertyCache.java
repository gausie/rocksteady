package scriptajav;

import java.lang.invoke.*;
import java.util.*;

// Only literal objects participate. A shape describes ordered own string keys.
// The per-site cache retains no object, property value or realm.
final class PropertyCache {
  private record Layout(List<String> keys, Object[] values) {}

  private record Hit(List<String> keys, String key, int slot) {}

  static final class Literal extends JsObject {
    Layout layout;
    int reads;

    void invalidate() {
      layout = null;
      reads = 0;
    }

    Literal(Realm owner) {
      super(owner, owner.objectPrototype);
    }

    Layout layout() {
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
    void write(Object key, Object value) {
      invalidate();
      super.write(key, value);
    }

    @Override
    void remove(Object key) {
      invalidate();
      super.remove(key);
    }
  }

  static CallSite linkRead(MethodHandles.Lookup ignored, String name, MethodType type)
      throws ReflectiveOperationException {
    var target = MethodHandles.lookup().findVirtual(ReadSite.class, "read", type);
    return new ConstantCallSite(target.bindTo(new ReadSite()));
  }

  private static final class SmallKeys {
    static final String[] indices = new String[256], characters = new String[256];

    static {
      for (int i = 0; i < 256; i++) {
        indices[i] = Integer.toString(i);
        characters[i] = String.valueOf((char) i);
      }
    }
  }

  private static final class ReadSite {
    private volatile Hit last;

    void read(Realm realm, Frame f) {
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
          if (index < 256) raw = SmallKeys.indices[index];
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
