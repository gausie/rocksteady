package ie.gaus.rocksteady.nativeapi;

import ie.gaus.rocksteady.JsException;
import ie.gaus.rocksteady.JsFrame;
import ie.gaus.rocksteady.internal.builtins.JsProxy;
import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.runtime.GuestException;
import ie.gaus.rocksteady.internal.runtime.HostAbort;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import ie.gaus.rocksteady.internal.runtime.Steps;
import ie.gaus.rocksteady.internal.runtime.Values;
import java.util.*;

/// Lets Java make, examine and call JavaScript values for one realm.
///
/// Native callbacks get the context of the realm that they run in. Java code outside a callback can
/// get the context with [ie.gaus.rocksteady.Realm#nativeContext()]. A context is part of the thread
/// of its realm. The values that it returns are part of its realm.
///
/// {@snippet :
/// var ctx = realm.nativeContext();
/// var order = ctx.copyToGuest(Map.of("lines", List.of(Map.of("sku", "tea", "quantity", 3))));
/// var total = realm.call(priceOrder, order);
/// }
///
/// Methods that read properties or convert values run JavaScript, for example getters, proxy traps
/// and `toString` methods. These methods use steps from the step budget and can throw
/// [JsException].
///
/// The context also keeps Java state for native callbacks, separately for each realm. It keeps each
/// item of state with a [Key]. Thus, one [NativeModule] definition can operate for many realms, and
/// each realm has its own state.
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

  /// Identifies one item of Java state for each realm. The engine compares keys by identity. Thus,
  /// create one key for each type of state and share it.
  ///
  /// @param <T> the type of the state
  public static final class Key<T> {
    /// Creates a key.
    public Key() {}
  }

  /// Keeps Java state for this realm with `key`. The realm keeps the value alive. Scripts cannot
  /// see the value.
  ///
  /// @param <T> the type of the state
  /// @param key the key
  /// @param value the state
  /// @throws IllegalStateException if the key is bound in this realm already
  public <T> void bind(Key<T> key, T value) {
    realm.check();
    Objects.requireNonNull(key);
    Objects.requireNonNull(value);
    if (bindings == null) bindings = new IdentityHashMap<>();
    if (bindings.putIfAbsent(key, value) != null)
      throw new IllegalStateException("Native key already bound");
  }

  /// Returns the Java state that this realm keeps with `key`.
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
  /// A Java object gets the same wrapper while the wrapper is reachable. See [NativeType]. It is
  /// not necessary to register the type in the realm before this call.
  ///
  /// @param <T> the Java type
  /// @param type the native type
  /// @param value the Java object
  /// @return the wrapper
  /// @throws NullPointerException if `value` is null
  public <T> Object wrap(NativeType<T> type, T value) {
    return type(type).wrap(value);
  }

  /// Returns the current JavaScript call stack, with the innermost call first. The stack is empty
  /// if the realm was not built with [ie.gaus.rocksteady.Realm.Builder#captureStack()].
  ///
  /// @return the call stack
  public List<JsFrame> stackTrace() {
    realm.check();
    return realm.stackTrace();
  }

  /// Returns the call stack that the engine recorded when it created an `Error`. This method does
  /// not run JavaScript. The stack is empty for other values. It is also empty if the realm was not
  /// built with [ie.gaus.rocksteady.Realm.Builder#captureStack()].
  ///
  /// @param value an error from this realm
  /// @return the call stack when the engine created the error, with the innermost call first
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

  /// Returns the Java object of an instance of a native type.
  ///
  /// @param <T> the Java type
  /// @param type the native type
  /// @param value a value from this realm
  /// @return the Java object
  /// @throws JsException of kind `TYPE_ERROR` if `value` is not an instance of `type` that this
  ///   realm created
  public <T> T unwrap(NativeType<T> type, Object value) {
    realm.check();
    return type.unwrap(this, value);
  }

  /// Returns the Java object of an instance of one of many native types, or `null`.
  ///
  /// Use this method if many registrations share a Java type. If you call this method many times,
  /// give a set that [Set#of] or [Set#copyOf] made. Then this method does not copy the set.
  ///
  /// @param <T> a supertype of the Java types
  /// @param types the native types that this method accepts
  /// @param value a value from this realm
  /// @return the Java object, or `null` if `value` is not an instance of one of `types` that this
  ///   realm created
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

  /// Tells if a value is an instance of a native type that this realm created.
  ///
  /// @param type the native type
  /// @param value any value
  /// @return `true` if [#unwrap] can succeed for the value
  public boolean isInstance(NativeType<?> type, Object value) {
    realm.check();
    return value instanceof NativeType.Wrapper w && w.owner == realm && w.binding.type == type;
  }

  /// Tells if a value is a JavaScript array, as `Array.isArray` does.
  ///
  /// @param value a value from this realm
  /// @return `true` for arrays and proxies of arrays
  public boolean isArray(Object value) {
    realm.check();
    return JsProxy.isArray(realm.importValue(value));
  }

  /// Tells if a value is a function.
  ///
  /// @param value a value from this realm
  /// @return `true` if `typeof value` is `"function"`
  public boolean isCallable(Object value) {
    realm.check();
    return Values.typeOf(realm.importValue(value)).equals("function");
  }

  /// Calls a function with `this` set to `undefined`. If a callback makes the call, the call shares
  /// the step budget of the script that runs. If the function returns a promise, this method does
  /// not wait for it.
  ///
  /// @param function a function from this realm
  /// @param args the arguments
  /// @return the result
  /// @throws JsException of kind `TYPE_ERROR` if `function` is not callable, or any error that the
  ///   function throws
  public Object call(Object function, Object... args) {
    return Values.flat(realm.call(function, args));
  }

  /// Tells if a value is an object. Arrays and functions are also objects.
  ///
  /// @param value a value from this realm
  /// @return `true` for objects
  public boolean isObject(Object value) {
    realm.check();
    return realm.importValue(value) instanceof JsObject;
  }

  /// Tells if an object has a property, as `name in value` does. The property can be an own
  /// property or an inherited property. Use this method to find the difference between a missing
  /// property and a property with the value `undefined`.
  ///
  /// @param value an object from this realm
  /// @param name the property name
  /// @return `true` if the property exists
  /// @throws JsException of kind `TYPE_ERROR` if `value` is not an object
  public boolean has(Object value, String name) {
    Objects.requireNonNull(name);
    return realm.boundary(() -> realm.requireObject(realm.importValue(value)).has(name));
  }

  /// Reads a property, as `value[name]` does. This method runs getters and follows prototypes.
  ///
  /// @param value an object from this realm
  /// @param name the property name
  /// @return the value, or [ie.gaus.rocksteady.Engine#UNDEFINED] if there is no such property
  /// @throws JsException of kind `TYPE_ERROR` if `value` is not an object, or any error that a
  ///   getter throws
  public Object get(Object value, String name) {
    Objects.requireNonNull(name);
    return realm.boundary(
        () -> Values.flat(realm.read(realm.requireObject(realm.importValue(value)), name)));
  }

  /// Creates an array from a list. This method converts the elements in the same way as callback
  /// results. It does not copy nested lists. For nested data, use [#copyToGuest].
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

  /// Creates a plain object from a map. This method converts the values in the same way as callback
  /// results. It does not copy nested maps. A `__proto__` key is an ordinary property. For nested
  /// data, use [#copyToGuest].
  ///
  /// @param properties the properties, in the iteration order of the map
  /// @return a new object
  /// @throws IllegalArgumentException if a value has no JavaScript representation
  public Object object(Map<String, ?> properties) {
    realm.check();
    var result = new JsObject(realm, realm.objectPrototype);
    properties.forEach(
        (key, value) -> result.putOwn(Objects.requireNonNull(key), realm.importValue(value)));
    return result;
  }

  /// Copies Java lists and string-keyed maps into JavaScript arrays and objects, at all levels.
  ///
  /// If a list or map occurs many times, also in a cycle, it becomes one shared JavaScript object.
  /// This method converts other values in the same way as callback results. Thus, values from this
  /// realm and [#wrap]ped objects keep their identity. This method rejects other Java objects.
  ///
  /// @param value a list, a map or any value that a callback can return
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

  /// Copies the elements of an array into a Java list. This method reads each element as `value[i]`
  /// does. Thus, it reads holes through the prototype, and it runs getters. It does not copy nested
  /// values.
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
          Steps.requireSteps(realm, (int) length);
          var result = new ArrayList<Object>((int) Math.min(length, 1024));
          for (int i = 0; i < length; i++) {
            realm.tick();
            result.add(Values.flat(realm.read(array, Values.integerString(i))));
          }
          return result;
        });
  }

  /// Copies the enumerable own string-keyed properties of an object into a Java map, in JavaScript
  /// property order. This method runs each getter one time. It does not copy nested values.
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
            if (object.enumerable(key)) result.put(key, Values.flat(realm.read(object, key)));
          }
          return result;
        });
  }

  /// Converts a value to a string, as the JavaScript `String(value)` does. This method runs
  /// `toString` and `Symbol.toPrimitive` methods. For diagnostics that must not run JavaScript, use
  /// [ie.gaus.rocksteady.Engine#display].
  ///
  /// @param value a value from this realm
  /// @return the string
  /// @throws JsException if a conversion method throws, or `TypeError` for a symbol
  public String string(Object value) {
    return realm.boundary(() -> Values.string(realm.importValue(value)));
  }

  /// Creates a JavaScript `Error` that a callback can throw. Scripts can catch it.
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

  /// Creates an exception that a callback can throw to stop the script that runs.
  ///
  /// The script cannot catch the abort. Synchronous `finally` blocks continue to run. If the step
  /// budget has a cleanup reserve, these blocks use only that reserve. Then the outer call throws a
  /// [JsException] of kind `ABORTED`. After the abort, discard the realm.
  ///
  /// @param detail the reason, which the engine reports to the host
  /// @return the exception to throw
  public JsException abort(String detail) {
    return new HostAbort(Objects.requireNonNull(detail), stackTrace());
  }

  /// Creates a JavaScript `RangeError` that a callback can throw. Scripts can catch it.
  ///
  /// @param detail the message scripts see
  /// @return the exception to throw
  public JsException rangeError(String detail) {
    return new GuestException("RangeError", detail);
  }

  /// Creates a JavaScript `TypeError` that a callback can throw. Scripts can catch it.
  ///
  /// @param detail the message scripts see
  /// @return the exception to throw
  public JsException typeError(String detail) {
    return new GuestException("TypeError", detail);
  }
}
