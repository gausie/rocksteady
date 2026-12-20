package ie.gaus.rocksteady.nativeapi;

import ie.gaus.rocksteady.JsFrame;
import ie.gaus.rocksteady.internal.builtins.JsProxy;
import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.runtime.GuestException;
import ie.gaus.rocksteady.internal.runtime.HostAbort;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import ie.gaus.rocksteady.internal.runtime.Values;
import java.util.*;

/**
 * Explicit guest value operations shared by one realm and its native callbacks. Guest handles keep
 * their identity and belong to this realm.
 */
public final class NativeContext {
  final RuntimeRealm realm;
  private final NativeArguments emptyArguments = new NativeArguments(this, Values.NO_ARGUMENTS);
  private IdentityHashMap<NativeType<?>, NativeType.Installed<?>> types;
  private IdentityHashMap<Key<?>, Object> bindings;

  /** An identity key for Java state shared by native callbacks in one realm. */
  public static final class Key<T> {
    public Key() {}
  }

  /**
   * Associate host state with a reusable native definition. This realm keeps a strong reference to
   * the state. It is never automatically exported to JavaScript.
   */
  public <T> void bind(Key<T> key, T value) {
    realm.check();
    Objects.requireNonNull(key);
    Objects.requireNonNull(value);
    if (bindings == null) bindings = new IdentityHashMap<>();
    if (bindings.putIfAbsent(key, value) != null)
      throw new IllegalStateException("Native key already bound");
  }

  /** Return this realm's state, failing if the host has not bound the key. */
  @SuppressWarnings("unchecked")
  public <T> T get(Key<T> key) {
    realm.check();
    Objects.requireNonNull(key);
    var value = bindings == null ? null : bindings.get(key);
    if (value == null) throw new IllegalStateException("Unbound native key");
    return (T) value;
  }

  NativeContext(RuntimeRealm realm) {
    this.realm = realm;
  }

  NativeArguments arguments(Object[] values) {
    return values.length == 0 ? emptyArguments : new NativeArguments(this, values);
  }

  void trim() {
    if (types != null) types.values().forEach(NativeType.Installed::trim);
  }

  @SuppressWarnings("unchecked")
  <T> NativeType.Installed<T> type(NativeType<T> type) {
    realm.check();
    if (types == null) types = new IdentityHashMap<>();
    return (NativeType.Installed<T>) types.computeIfAbsent(type, t -> type.install(this));
  }

  /**
   * Reuses the live JS object for this registration and Java object identity in this realm. A
   * wrapper holds its Java value strongly. Keeping only the Java value allows the wrapper and any
   * JS properties added to it to be collected.
   */
  public <T> Object wrap(NativeType<T> type, T value) {
    return type(type).wrap(value);
  }

  /** Snapshot of the current guest call stack when captureStack is enabled. */
  public List<JsFrame> stackTrace() {
    realm.check();
    return realm.stackTrace();
  }

  /** Creation stack of a guest Error, without executing any user-defined getters. */
  public List<JsFrame> stackTrace(Object value) {
    realm.check();
    return realm.errorStack(realm.importValue(value));
  }

  public Object constructor(NativeType<?> type) {
    return type(type).constructor;
  }

  /** Recover a host object only when both the realm and the registration match. */
  public <T> T unwrap(NativeType<T> type, Object value) {
    realm.check();
    return type.unwrap(this, value);
  }

  /**
   * Recover a payload from any of the supplied registrations. Returns null for other values,
   * including wrappers from another realm. For repeated calls pass an immutable set created with
   * Set.of or Set.copyOf.
   */
  @SuppressWarnings("unchecked")
  public <T> T unwrapOrNull(Set<? extends NativeType<? extends T>> types, Object value) {
    realm.check();
    Objects.requireNonNull(types);
    // Use registration identity even for a caller's set with a custom comparator.
    if (value instanceof NativeType.Wrapper w
        && w.owner == realm
        && Set.copyOf(types).contains(w.binding.type)) return (T) w.value;
    return null;
  }

  public boolean isInstance(NativeType<?> type, Object value) {
    realm.check();
    return value instanceof NativeType.Wrapper w && w.owner == realm && w.binding.type == type;
  }

  public boolean isArray(Object value) {
    realm.check();
    return JsProxy.isArray(realm.importValue(value));
  }

  public boolean isCallable(Object value) {
    realm.check();
    return Values.typeOf(realm.importValue(value)).equals("function");
  }

  /**
   * Invoke a guest callback with undefined as its receiver. A nested call shares the current
   * execution budget. Returning a promise does not drain jobs or wait for completion.
   */
  public Object call(Object function, Object... args) {
    return realm.call(function, args);
  }

  public boolean isObject(Object value) {
    realm.check();
    return realm.importValue(value) instanceof JsObject;
  }

  /** Test for a property as with the JavaScript in operator, including inherited properties. */
  public boolean has(Object value, String name) {
    Objects.requireNonNull(name);
    return realm.boundary(() -> realm.requireObject(realm.importValue(value)).has(name));
  }

  /** Read a named property with ordinary JavaScript getter and prototype semantics. */
  public Object get(Object value, String name) {
    Objects.requireNonNull(name);
    return realm.boundary(() -> realm.read(realm.requireObject(realm.importValue(value)), name));
  }

  /** Create a guest array, accepting the same values as a host callback may return. */
  public Object array(List<?> elements) {
    realm.check();
    var array = realm.array(elements.size());
    int i = 0;
    for (Object element : elements)
      array.putOwn(Values.integerString(i++), realm.importValue(element));
    return array;
  }

  /** Create ordinary data properties. A key named __proto__ has no special effect. */
  public Object object(Map<String, ?> properties) {
    realm.check();
    var result = new JsObject(realm, realm.objectPrototype);
    properties.forEach(
        (key, value) -> result.putOwn(Objects.requireNonNull(key), realm.importValue(value)));
    return result;
  }

  /**
   * Copy a graph of Java lists and string-keyed maps to guest arrays and ordinary objects. Shared
   * children and cycles are preserved within the copy. Other values follow the usual callback
   * return rules, including same-realm guest handles. No Java members are discovered.
   */
  public Object copyToGuest(Object value) {
    return realm.boundary(() -> new GuestCopy().copy(value));
  }

  // Allocate each container before filling it. A work list handles deeply nested and cyclic data
  // without using the Java call stack or calling equals/hashCode on the host's containers.
  private final class GuestCopy {
    private final IdentityHashMap<Object, JsObject> copies = new IdentityHashMap<>();
    private final ArrayDeque<Object> pending = new ArrayDeque<>();

    Object copy(Object root) {
      Object result = convert(root);
      while (!pending.isEmpty()) {
        Object source = pending.removeLast();
        var target = copies.get(source);
        if (source instanceof List<?> list) {
          int i = 0;
          for (Object item : list) {
            realm.tick();
            target.putOwn(Values.integerString(i++), convert(item));
          }
        } else {
          for (var entry : ((Map<?, ?>) source).entrySet()) {
            realm.tick();
            if (!(entry.getKey() instanceof String name))
              throw new IllegalArgumentException("Expected a string property name");
            target.putOwn(name, convert(entry.getValue()));
          }
        }
      }
      return result;
    }

    private Object convert(Object value) {
      if (!(value instanceof List<?> || value instanceof Map<?, ?>))
        return realm.importValue(value);
      var known = copies.get(value);
      if (known != null) return known;
      var target =
          value instanceof List<?> list
              ? realm.array(list.size())
              : new JsObject(realm, realm.objectPrototype);
      copies.put(value, target);
      pending.add(value);
      return target;
    }
  }

  /** Snapshot indexed reads in order, including holes as observed through the prototype. */
  public List<Object> elements(Object value) {
    return realm.boundary(
        () -> {
          var array = realm.requireObject(realm.importValue(value));
          if (!JsProxy.isArray(array)) throw typeError("Expected array");
          long length = realm.lengthOf(array);
          if (length > Integer.MAX_VALUE)
            throw new GuestException("RangeError", "Array exceeds Java list size");
          realm.requireSteps((int) length);
          var result = new ArrayList<Object>((int) Math.min(length, 1024));
          for (int i = 0; i < length; i++) {
            realm.tick();
            result.add(realm.read(array, Values.integerString(i)));
          }
          return result;
        });
  }

  /** Snapshot enumerable own string properties in JavaScript order, invoking getters once. */
  public Map<String, Object> properties(Object value) {
    return realm.boundary(
        () -> {
          var object = realm.requireObject(realm.importValue(value));
          var result = new LinkedHashMap<String, Object>();
          for (var key : object.ownNames()) {
            realm.tick();
            if (object.enumerable(key)) result.put(key, realm.read(object, key));
          }
          return result;
        });
  }

  /** Apply JavaScript ToString, including user-defined conversion hooks. */
  public String string(Object value) {
    return realm.boundary(() -> Values.string(realm.importValue(value)));
  }

  /** Create a catchable guest error with an explicitly chosen message. */
  public ie.gaus.rocksteady.JsException error(String detail) {
    return new GuestException("Error", detail);
  }

  /**
   * Throw the result from a callback to bypass guest catch clauses, run synchronous finally blocks
   * under the remaining budget, and retire this realm on exit.
   */
  public ie.gaus.rocksteady.JsException abort(String detail) {
    return new HostAbort(Objects.requireNonNull(detail), stackTrace());
  }

  public ie.gaus.rocksteady.JsException typeError(String detail) {
    return new GuestException("TypeError", detail);
  }
}
