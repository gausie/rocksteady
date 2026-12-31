package ie.gaus.rocksteady.internal.objects;

import ie.gaus.rocksteady.Engine;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import ie.gaus.rocksteady.internal.runtime.Values;
import java.util.*;

// Objects whose own properties start in shaped slots: literals, iterator results and functions.
// A literal site keeps its layout in the compiled body, so all realms share the keys and values.
public final class ObjectLiterals {
  private ObjectLiterals() {}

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

    // Threads that race compute the same shape.
    Shape shape() {
      Shape s = shape;
      if (s != null || unshaped) return s;
      s = Shape.of(keys);
      if (s == null) unshaped = true;
      return shape = s;
    }

    public Literal instantiate(RuntimeRealm realm) {
      realm.charge(2 * keys.size());
      return Literal.of(realm, this, values, true);
    }
  }

  /// The keys of a literal whose values the code computes. Each key is a string that a shape can
  /// hold, and no key comes twice. The object starts with all of the keys, so that each definition
  /// only sets a slot. Nothing can see the object before the last definition.
  public static final class Keys {
    private final List<String> keys;
    private Shape shape;
    private boolean unshaped;

    public Keys(List<String> keys) {
      this.keys = keys;
    }

    public List<String> keys() {
      return keys;
    }

    // Threads that race compute the same shape.
    private Shape shape() {
      Shape s = shape;
      if (s != null || unshaped) return s;
      s = Shape.of(keys);
      if (s == null) unshaped = true;
      return shape = s;
    }

    public Literal instantiate(RuntimeRealm realm) {
      Shape s = shape();
      if (s == null) return new Literal(realm);
      var values = new Object[s.size()];
      Arrays.fill(values, Engine.UNDEFINED);
      return new Literal(realm, s, values, false);
    }
  }

  public record Elements(Object[] items) {
    // One charge for all of the elements gives the same steps as one charge for each, as with a
    // layout. Each charge also tests for an interrupt, so one is less work.
    public Map<Object, Object> instantiate(RuntimeRealm realm) {
      realm.charge(2 * items.length);
      Object[] values = items.clone();
      for (int i = 0; i < values.length; i++)
        if (values[i] instanceof Layout fields) values[i] = fields.instantiate(realm);
      return new ArrayMap(values, values.length);
    }
  }

  // Functions start with only length and name, in shaped slots that the function copies before
  // its first write. Their shapes come from their own root, so a property site can find a method
  // of Function.prototype for a function receiver with shapes alone.
  public static final Shape FUNCTION_KEYS = Shape.FUNCTIONS.with("length").with("name");

  private static final class Anonymous {
    static final Object[][] values = new Object[8][];

    static {
      for (int i = 0; i < values.length; i++) values[i] = new Object[] {Values.boxedNumber(i), ""};
    }
  }

  /// The values of length and name in the slots of [#FUNCTION_KEYS]. Other functions can use the
  /// same array, so a function copies it before its first write.
  ///
  /// @param arity the value of length
  /// @param name the value of name
  /// @return the values in slot order
  public static Object[] functionFields(int arity, String name) {
    return "".equals(name) && arity >= 0 && arity < Anonymous.values.length
        ? Anonymous.values[arity]
        : new Object[] {Values.boxedNumber(arity), name};
  }

  // A simple literal starts with immutable values from its compiled body. The map gets its own
  // storage before a mutation or before it gives live entries to a caller.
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

  /** An object from a literal. Its own properties have a shape from the start. */
  public static final class Literal extends JsObject {
    private static final Layout ITERATION = new Layout(List.of("value", "done"), new Object[0]);

    // Iterator results have the same two own data properties until the guest mutates them.
    public static Literal iteration(RuntimeRealm owner, Object value, boolean done) {
      return of(owner, ITERATION, new Object[] {value, done}, false);
    }

    public Literal(RuntimeRealm owner) {
      super(owner, owner.objectPrototype, Shape.ROOT, 0);
    }

    private Literal(RuntimeRealm owner, Shape shape, Object[] values, boolean shared) {
      super(owner, owner.objectPrototype, shape, values, shared);
    }

    private Literal(RuntimeRealm owner, Map<Object, Object> fields) {
      super(owner, owner.objectPrototype, fields);
    }

    // shared tells if other objects use the values too.
    private static Literal of(RuntimeRealm owner, Layout initial, Object[] values, boolean shared) {
      Shape shape = initial.shape();
      return shape != null
          ? new Literal(owner, shape, values, shared)
          : new Literal(owner, new Fields(new Layout(initial.keys, values)));
    }
  }
}
