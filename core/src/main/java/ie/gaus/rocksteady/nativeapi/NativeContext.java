package ie.gaus.rocksteady.nativeapi;

import ie.gaus.rocksteady.JsException;
import ie.gaus.rocksteady.JsFrame;
import ie.gaus.rocksteady.internal.builtins.JsProxy;
import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.runtime.GuestException;
import ie.gaus.rocksteady.internal.runtime.HostAbort;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import ie.gaus.rocksteady.internal.runtime.Values;
import java.util.*;

/// Creates, inspects and calls JavaScript values from Java, for one realm.
///
/// Native callbacks receive the context of the realm they run in. Java code outside a callback can
/// get it with [ie.gaus.rocksteady.Realm#nativeContext()]. A context belongs to its realm's thread,
/// and values it returns belong to its realm.
///
/// {@snippet :
/// var ctx = realm.nativeContext();
/// var order = ctx.copyToGuest(Map.of("lines", List.of(Map.of("sku", "tea", "quantity", 3))));
/// var total = realm.call(priceOrder, order);
/// }
///
/// Methods that read properties or convert values run JavaScript, such as getters, proxy traps and
/// `toString` methods. They count against the step budget and can throw [JsException].
///
/// The context also carries per-realm Java state for native callbacks, stored under a [Key]. This
/// lets one [NativeModule] definition serve many realms, each with its own state.
///
/// {@snippet :
/// var session = new NativeContext.Key<Session>();
/// var api = NativeModule.builder()
///     .function("user", 0, (ctx, args) -> ctx.get(session).userName())
///     .build();
/// realm.nativeContext().bind(session, currentSession);
/// realm.nativeGlobals(api);
/// }
public final class NativeContext {
  final RuntimeRealm realm;
  private final NativeArguments emptyArguments = new NativeArguments(this, Values.NO_ARGUMENTS);
  private IdentityHashMap<NativeType<?>, NativeType.Installed<?>> types;
  private IdentityHashMap<Key<?>, Object> bindings;

  /// Identifies a piece of per-realm Java state. Keys are compared by identity, so create one per
  /// kind of state and share it.
  ///
  /// @param <T> the type of the state
  public static final class Key<T> {
    /// Creates a key.
    public Key() {}
  }

  /// Stores Java state for this realm under `key`. The realm keeps the value alive; scripts cannot
  /// see it.
  ///
  /// @param <T> the type of the state
  /// @param key the key
  /// @param value the state
  /// @throws IllegalStateException if the key is already bound in this realm
  public <T> void bind(Key<T> key, T value) {
    realm.check();
    Objects.requireNonNull(key);
    Objects.requireNonNull(value);
    if (bindings == null) bindings = new IdentityHashMap<>();
    if (bindings.putIfAbsent(key, value) != null)
      throw new IllegalStateException("Native key already bound");
  }

  /// Returns the Java state stored under `key` in this realm.
  ///
  /// @param <T> the type of the state
  /// @param key the key
  /// @return the state
  /// @throws IllegalStateException if the key is not bound in this realm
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

  /// Returns the JavaScript object for a Java object, as an instance of a native type.
  ///
  /// The same Java object gets the same wrapper while the wrapper is reachable; see [NativeType].
  /// The type does not need to be registered in the realm first.
  ///
  /// @param <T> the Java type
  /// @param type the native type
  /// @param value the Java object
  /// @return the wrapper
  /// @throws NullPointerException if `value` is null
  public <T> Object wrap(NativeType<T> type, T value) {
    return type(type).wrap(value);
  }

  /// Returns the current JavaScript call stack, innermost call first. Empty unless the realm was
  /// built with [ie.gaus.rocksteady.Realm.Builder#captureStack()].
  ///
  /// @return the call stack
  public List<JsFrame> stackTrace() {
    realm.check();
    return realm.stackTrace();
  }

  /// Returns the call stack recorded when an `Error` was created, without running any JavaScript.
  /// Empty for other values, and unless the realm was built with
  /// [ie.gaus.rocksteady.Realm.Builder#captureStack()].
  ///
  /// @param value an error from this realm
  /// @return the call stack at creation, innermost call first
  public List<JsFrame> stackTrace(Object value) {
    realm.check();
    return realm.errorStack(realm.importValue(value));
  }

  /// Returns the JavaScript class object for a native type in this realm.
  ///
  /// @param type the native type
  /// @return the constructor function
  public Object constructor(NativeType<?> type) {
    return type(type).constructor;
  }

  /// Returns the Java object behind a native type instance.
  ///
  /// @param <T> the Java type
  /// @param type the native type
  /// @param value a value from this realm
  /// @return the Java object
  /// @throws JsException of kind `TYPE_ERROR` if `value` is not an instance of `type` created in
  ///   this realm
  public <T> T unwrap(NativeType<T> type, Object value) {
    realm.check();
    return type.unwrap(this, value);
  }

  /// Returns the Java object behind an instance of any of several native types, or `null`.
  ///
  /// Use this when several registrations share a Java type. For repeated calls, pass a set made
  /// with [Set#of] or [Set#copyOf], which avoids a copy.
  ///
  /// @param <T> a supertype of the Java types
  /// @param types the accepted native types
  /// @param value a value from this realm
  /// @return the Java object, or `null` if `value` is not an instance of one of `types` created in
  ///   this realm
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

  /// Tells whether a value is an instance of a native type created in this realm.
  ///
  /// @param type the native type
  /// @param value any value
  /// @return `true` if [#unwrap] would succeed
  public boolean isInstance(NativeType<?> type, Object value) {
    realm.check();
    return value instanceof NativeType.Wrapper w && w.owner == realm && w.binding.type == type;
  }

  /// Tells whether a value is a JavaScript array, as `Array.isArray` does.
  ///
  /// @param value a value from this realm
  /// @return `true` for arrays and proxies of arrays
  public boolean isArray(Object value) {
    realm.check();
    return JsProxy.isArray(realm.importValue(value));
  }

  /// Tells whether a value is a function.
  ///
  /// @param value a value from this realm
  /// @return `true` if `typeof value` is `"function"`
  public boolean isCallable(Object value) {
    realm.check();
    return Values.typeOf(realm.importValue(value)).equals("function");
  }

  /// Calls a function with `this` set to `undefined`. A call made from inside a callback shares the
  /// budget of the running script. A returned promise is not awaited.
  ///
  /// @param function a function from this realm
  /// @param args the arguments
  /// @return the result
  /// @throws JsException of kind `TYPE_ERROR` if `function` is not callable, or any error it throws
  public Object call(Object function, Object... args) {
    return realm.call(function, args);
  }

  /// Tells whether a value is an object, including arrays and functions.
  ///
  /// @param value a value from this realm
  /// @return `true` for objects
  public boolean isObject(Object value) {
    realm.check();
    return realm.importValue(value) instanceof JsObject;
  }

  /// Tells whether an object has a property, own or inherited, like `name in value`. Use this to
  /// tell a missing property from one set to `undefined`.
  ///
  /// @param value an object from this realm
  /// @param name the property name
  /// @return `true` if the property exists
  /// @throws JsException of kind `TYPE_ERROR` if `value` is not an object
  public boolean has(Object value, String name) {
    Objects.requireNonNull(name);
    return realm.boundary(() -> realm.requireObject(realm.importValue(value)).has(name));
  }

  /// Reads a property, like `value[name]`. Getters run and prototypes are followed.
  ///
  /// @param value an object from this realm
  /// @param name the property name
  /// @return the value, or [ie.gaus.rocksteady.Engine#UNDEFINED] if there is no such property
  /// @throws JsException of kind `TYPE_ERROR` if `value` is not an object, or any error a getter
  ///   throws
  public Object get(Object value, String name) {
    Objects.requireNonNull(name);
    return realm.boundary(() -> realm.read(realm.requireObject(realm.importValue(value)), name));
  }

  /// Creates an array from a list. Elements are converted as callback results are; nested lists are
  /// not copied. Use [#copyToGuest] for nested data.
  ///
  /// @param elements the elements
  /// @return a new array
  /// @throws IllegalArgumentException if an element has no JavaScript representation
  public Object array(List<?> elements) {
    realm.check();
    var array = realm.array(elements.size());
    int i = 0;
    for (Object element : elements)
      array.putOwn(Values.integerString(i++), realm.importValue(element));
    return array;
  }

  /// Creates a plain object from a map. Values are converted as callback results are; nested maps
  /// are not copied. A `__proto__` key is an ordinary property. Use [#copyToGuest] for nested data.
  ///
  /// @param properties the properties, in the map's iteration order
  /// @return a new object
  /// @throws IllegalArgumentException if a value has no JavaScript representation
  public Object object(Map<String, ?> properties) {
    realm.check();
    var result = new JsObject(realm, realm.objectPrototype);
    properties.forEach(
        (key, value) -> result.putOwn(Objects.requireNonNull(key), realm.importValue(value)));
    return result;
  }

  /// Deeply copies Java lists and string-keyed maps into JavaScript arrays and objects.
  ///
  /// A list or map that appears several times, including in a cycle, becomes one shared JavaScript
  /// object. Other values are converted as callback results are, so values from this realm and
  /// [#wrap]ped objects keep their identity. Other Java objects are rejected.
  ///
  /// @param value a list, map or any value a callback may return
  /// @return the copy
  /// @throws IllegalArgumentException if a map key is not a string or a value has no JavaScript
  ///   representation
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

  /// Copies an array's elements into a Java list. Elements are read like `value[i]`, so holes read
  /// through the prototype and getters run. Nested values are not copied.
  ///
  /// @param value an array from this realm
  /// @return a new list of the elements
  /// @throws JsException of kind `TYPE_ERROR` if `value` is not an array, or `RANGE_ERROR` if it is
  ///   too long for a Java list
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

  /// Copies an object's enumerable own string-keyed properties into a Java map, in JavaScript
  /// property order. Getters run once each. Nested values are not copied.
  ///
  /// @param value an object from this realm
  /// @return a new map of the properties
  /// @throws JsException of kind `TYPE_ERROR` if `value` is not an object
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

  /// Converts a value to a string as JavaScript's `String(value)` does, running `toString` and
  /// `Symbol.toPrimitive` methods. For diagnostics that must not run JavaScript, use
  /// [ie.gaus.rocksteady.Engine#display].
  ///
  /// @param value a value from this realm
  /// @return the string
  /// @throws JsException if a conversion method throws, or `TypeError` for a symbol
  public String string(Object value) {
    return realm.boundary(() -> Values.string(realm.importValue(value)));
  }

  /// Creates a JavaScript `Error` for a callback to throw. Scripts can catch it.
  ///
  /// {@snippet :
  /// if (stock < 1) throw ctx.error("Out of stock");
  /// }
  ///
  /// @param detail the message scripts see
  /// @return the exception to throw
  public JsException error(String detail) {
    return new GuestException("Error", detail);
  }

  /// Creates an exception that stops the running script, for a callback to throw.
  ///
  /// The abort cannot be caught by the script. Synchronous `finally` blocks still run, within the
  /// budget's cleanup reserve if one is set, and the outer call then throws a [JsException] of kind
  /// `ABORTED`. Discard the realm afterwards.
  ///
  /// @param detail the reason, reported to the host
  /// @return the exception to throw
  public JsException abort(String detail) {
    return new HostAbort(Objects.requireNonNull(detail), stackTrace());
  }

  /// Creates a JavaScript `RangeError` for a callback to throw. Scripts can catch it.
  ///
  /// @param detail the message scripts see
  /// @return the exception to throw
  public JsException rangeError(String detail) {
    return new GuestException("RangeError", detail);
  }

  /// Creates a JavaScript `TypeError` for a callback to throw. Scripts can catch it.
  ///
  /// @param detail the message scripts see
  /// @return the exception to throw
  public JsException typeError(String detail) {
    return new GuestException("TypeError", detail);
  }
}
