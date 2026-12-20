package ie.gaus.rocksteady.nativeapi;

import static ie.gaus.rocksteady.internal.objects.JsObject.EMPTY_PROPERTIES;

import ie.gaus.rocksteady.Engine;
import ie.gaus.rocksteady.internal.builtins.Intrinsics;
import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.objects.PropertyAccessor;
import ie.gaus.rocksteady.internal.objects.PropertyAttributes;
import ie.gaus.rocksteady.internal.runtime.Functions.Builtin;
import ie.gaus.rocksteady.internal.runtime.Functions.TargetConstructor;
import ie.gaus.rocksteady.nativeapi.NativeModule.Function;
import ie.gaus.rocksteady.nativeapi.NativeModule.Member;
import ie.gaus.rocksteady.nativeapi.NativeModule.Overloads;
import java.lang.ref.Reference;
import java.util.*;

/// A JavaScript class backed by a Java type: a constructor, methods and properties that operate on
/// Java objects.
///
/// {@snippet :
/// var counter = NativeType.<AtomicInteger>builder("Counter")
///     .constructor(1, (ctx, args) -> new AtomicInteger(args.getInt(0)))
///     .property("value", (c, ctx, args) -> c.get())
///     .method("increment", 0, (c, ctx, args) -> c.incrementAndGet())
///     .build();
/// var realm = new Realm().nativeModule("counter", NativeModule.builder().type(counter).build());
/// }
///
/// Scripts see each Java object through a wrapper. Within one realm and registration, the same Java
/// object always gets the same wrapper while that wrapper is reachable, so identity and any
/// properties the script adds are preserved. A live wrapper keeps its Java object alive; the
/// reverse does not hold, so a wrapper that the script no longer references can be collected and
/// replaced by a fresh one later.
///
/// The registration, not the Java class, identifies the type. Two registrations for the same class
/// are different JavaScript classes, and an object from one realm is never accepted by another.
///
/// Like [NativeModule], a type is immutable and can be shared by all realms. Exceptions thrown by
/// callbacks reach scripts as described there.
///
/// @param <T> the Java type of the objects
public final class NativeType<T> {
  /// The implementation of a method, getter or setter. A setter receives the new value as its only
  /// argument; its result is ignored.
  ///
  /// @param <T> the Java type of the receiver
  @FunctionalInterface
  public interface Method<T> {
    /// Runs the method on the realm's thread.
    ///
    /// @param receiver the Java object behind `this`
    /// @param context the realm's context
    /// @param arguments the arguments
    /// @return the result
    /// @throws Exception to fail the call
    Object call(T receiver, NativeContext context, NativeArguments arguments) throws Exception;
  }

  /// The implementation of a static getter.
  ///
  /// @param <T> the Java type of the native type
  @FunctionalInterface
  public interface StaticGetter<T> {
    /// Computes the property's value, each time it is read.
    ///
    /// @param context the realm's context
    /// @param type the type the property belongs to, for example to [NativeContext#wrap] an
    ///   instance
    /// @return the value
    /// @throws Exception to fail the read
    Object get(NativeContext context, NativeType<T> type) throws Exception;
  }

  final String name;
  private final boolean sealed;
  private final Map<String, StaticGetter<T>> staticProperties;
  private final Factory<T> factory;
  private final int arity;
  private final Map<String, Member> statics;
  private final Map<String, Property<T>> properties;
  private final Map<String, Overloads<Method<T>>> methods;

  private record Property<T>(Method<T> getter, Method<T> setter) {}

  private NativeType(Builder<T> b) {
    name = b.name;
    sealed = b.sealed;
    staticProperties = Map.copyOf(b.staticProperties);
    factory = b.factory;
    arity = b.arity;
    statics = b.statics.snapshot();
    properties = Map.copyOf(b.properties);
    methods = new LinkedHashMap<>();
    b.methods.forEach((key, value) -> methods.put(key, new Overloads<>(value)));
  }

  /// Starts building a type.
  ///
  /// @param <T> the Java type of the objects
  /// @param name the JavaScript class name
  /// @return a new builder
  public static <T> Builder<T> builder(String name) {
    return new Builder<>(name);
  }

  /// Builds a [NativeType]. Each name may be used once among instance members and once among static
  /// members, except for overloads with different argument counts.
  ///
  /// @param <T> the Java type of the objects
  public static final class Builder<T> {
    private final String name;
    private Factory<T> factory;
    private int arity;
    private boolean sealed;
    private final Map<String, StaticGetter<T>> staticProperties = new LinkedHashMap<>();
    private final NativeModule.Builder statics = NativeModule.builder();
    private final Map<String, Map<Integer, Method<T>>> methods = new LinkedHashMap<>();
    private final Map<String, Property<T>> properties = new LinkedHashMap<>();

    private Builder(String name) {
      this.name = Objects.requireNonNull(name);
    }

    /// Prevents scripts from adding properties to instances. Registered setters still work.
    ///
    /// @return this builder
    public Builder<T> sealed() {
      sealed = true;
      return this;
    }

    /// Lets scripts create instances with `new`. Without a constructor, instances can only come
    /// from Java through [NativeContext#wrap], and calling the class throws a `TypeError`.
    ///
    /// The constructor must be called with exactly `arity` arguments. The type cannot be subclassed
    /// in JavaScript.
    ///
    /// @param arity the number of arguments
    /// @param create creates the Java object
    /// @return this builder
    /// @throws IllegalArgumentException if a constructor is already set or `arity` is negative
    public Builder<T> constructor(int arity, Factory<T> create) {
      if (factory != null || arity < 0) throw new IllegalArgumentException("Invalid constructor");
      Objects.requireNonNull(create);
      this.arity = arity;
      factory = create;
      return this;
    }

    /// Adds an instance method accepting any number of arguments.
    ///
    /// @param name the method name
    /// @param fn the implementation
    /// @return this builder
    /// @throws IllegalArgumentException if the name is taken or is `constructor`
    public Builder<T> method(String name, Method<T> fn) {
      return register(name, -1, fn);
    }

    /// Adds an instance method, or an overload of one, for an exact number of arguments.
    ///
    /// @param name the method name
    /// @param arity the number of arguments this overload accepts
    /// @param fn the implementation
    /// @return this builder
    /// @throws IllegalArgumentException if `arity` is negative, the name is `constructor` or a
    ///   property, has a variable-argument method, or already has this arity
    public Builder<T> method(String name, int arity, Method<T> fn) {
      if (arity < 0) throw new IllegalArgumentException("Negative arity");
      return register(name, arity, fn);
    }

    private Builder<T> register(String name, int arity, Method<T> fn) {
      if (name.equals("constructor") || properties.containsKey(name))
        throw NativeModule.duplicate(name);
      NativeModule.addOverload(methods, name, arity, fn);
      return this;
    }

    /// Adds a read-only instance property. Assigning to it throws a `TypeError`.
    ///
    /// @param name the property name
    /// @param get computes the value on each read
    /// @return this builder
    /// @throws IllegalArgumentException if the name is taken or is `constructor`
    public Builder<T> property(String name, Method<T> get) {
      return property(name, get, null);
    }

    /// Adds an instance property with a getter and an optional setter.
    ///
    /// @param name the property name
    /// @param get computes the value on each read
    /// @param set receives assigned values, or `null` for a read-only property
    /// @return this builder
    /// @throws IllegalArgumentException if the name is taken or is `constructor`
    public Builder<T> property(String name, Method<T> get, Method<T> set) {
      if (name.equals("constructor")
          || methods.containsKey(name)
          || properties.putIfAbsent(name, new Property<>(Objects.requireNonNull(get), set)) != null)
        throw NativeModule.duplicate(name);
      return this;
    }

    /// Adds a static function, on the class itself, accepting any number of arguments.
    ///
    /// @param name the function name
    /// @param fn the implementation
    /// @return this builder
    /// @throws IllegalArgumentException if the name is taken or is `name`, `prototype` or `length`
    public Builder<T> staticFunction(String name, Function fn) {
      checkStatic(name);
      statics.function(name, fn);
      return this;
    }

    /// Adds a static function, or an overload of one, for an exact number of arguments.
    ///
    /// @param name the function name
    /// @param arity the number of arguments this overload accepts
    /// @param fn the implementation
    /// @return this builder
    /// @throws IllegalArgumentException if `arity` is negative, or the name is taken or is `name`,
    ///   `prototype` or `length`
    public Builder<T> staticFunction(String name, int arity, Function fn) {
      checkStatic(name);
      statics.function(name, arity, fn);
      return this;
    }

    /// Adds a read-only static property, computed on each read. The getter receives the type, so it
    /// can return instances of it.
    ///
    /// @param name the property name
    /// @param getter computes the value
    /// @return this builder
    /// @throws IllegalArgumentException if the name is taken or is `name`, `prototype` or `length`
    public Builder<T> staticProperty(String name, StaticGetter<T> getter) {
      checkStatic(name);
      if (statics.contains(name)) throw NativeModule.duplicate(name);
      staticProperties.put(name, Objects.requireNonNull(getter));
      return this;
    }

    /// Adds a static constant. See [NativeModule.Builder#constant] for the allowed values.
    ///
    /// @param name the property name
    /// @param value the value
    /// @return this builder
    /// @throws IllegalArgumentException if the name is taken, is `name`, `prototype` or `length`,
    ///   or the value is not allowed
    public Builder<T> constant(String name, Object value) {
      checkStatic(name);
      statics.constant(name, value);
      return this;
    }

    private void checkStatic(String name) {
      if (Set.of("name", "prototype", "length").contains(name)
          || staticProperties.containsKey(name)) throw NativeModule.duplicate(name);
    }

    /// Creates the type.
    ///
    /// @return the type
    public NativeType<T> build() {
      return new NativeType<>(this);
    }
  }

  /// Creates the Java object for a `new` expression. See [Builder#constructor].
  ///
  /// @param <T> the Java type of the objects
  @FunctionalInterface
  public interface Factory<T> {
    /// Creates the object.
    ///
    /// @param context the realm's context
    /// @param args the constructor arguments
    /// @return the new object, which must not be `null`
    /// @throws Exception to fail the construction
    T create(NativeContext context, NativeArguments args) throws Exception;
  }

  abstract static class Binding<T> {
    final NativeType<T> type;
    final JsObject prototype;

    Binding(NativeType<T> type, JsObject prototype) {
      this.type = type;
      this.prototype = prototype;
    }
  }

  static final class Wrapper extends JsObject {
    final Binding<?> binding;
    final Object value;

    Wrapper(Binding<?> binding, Object value) {
      super(binding.prototype.owner, binding.prototype, EMPTY_PROPERTIES);
      extensible = !binding.type.sealed;
      this.binding = binding;
      this.value = value;
    }
  }

  @SuppressWarnings("unchecked")
  T unwrap(NativeContext ctx, Object value) {
    if (value instanceof Wrapper w && w.owner == ctx.realm && w.binding.type == this)
      return (T) w.value;
    throw ctx.typeError("Expected " + name + " receiver");
  }

  static final class Installed<T> extends WrapperCache<T> {
    final Builtin constructor;

    Installed(NativeType<T> type, NativeContext ctx) {
      super(type, new JsObject(ctx.realm, ctx.realm.objectPrototype));
      constructor =
          new Builtin(
              ctx.realm,
              type.name,
              type.arity,
              (self, args) -> {
                throw ctx.typeError("Use new " + type.name);
              });
      if (type.factory != null)
        constructor.construct =
            (TargetConstructor)
                (target, args) -> {
                  if (target != Engine.UNDEFINED && target != constructor)
                    throw ctx.typeError("Native type cannot be subclassed");
                  if (args.length != type.arity)
                    throw ctx.typeError("Invalid constructor arguments");
                  try {
                    return wrap(construct(ctx, args));
                  } catch (Exception ex) {
                    throw NativeModule.translate(ex);
                  } finally {
                    Reference.reachabilityFence(args);
                  }
                };
      Intrinsics.link(constructor, prototype, PropertyAttributes.FIXED);
      type.statics.forEach((name, member) -> fixed(constructor, name, member.create(ctx, name)));
      type.staticProperties.forEach(
          (name, getter) ->
              fixed(
                  constructor,
                  name,
                  new PropertyAccessor(
                      new Builtin(
                          ctx.realm,
                          "get " + name,
                          0,
                          (receiver, args) -> {
                            var previous = ctx.realm.beforeCallback();
                            try {
                              return ctx.realm.importValue(getter.get(ctx, type));
                            } catch (Exception e) {
                              throw NativeModule.translate(e);
                            } finally {
                              ctx.realm.afterCallback(previous);
                            }
                          }),
                      null)));
      type.methods.forEach(
          (name, table) ->
              fixed(
                  prototype,
                  name,
                  new Builtin(
                      ctx.realm,
                      name,
                      table.length(),
                      (self, args) -> {
                        Method<T> body = table.select(args.length);
                        if (body == null) throw ctx.typeError("No overload for " + name);
                        return call(ctx, self, args, body);
                      })));
      type.properties.forEach(
          (name, property) ->
              fixed(
                  prototype,
                  name,
                  new PropertyAccessor(
                      new Builtin(
                          ctx.realm,
                          "get " + name,
                          0,
                          (self, args) -> call(ctx, self, args, property.getter)),
                      property.setter == null
                          ? null
                          : new Builtin(
                              ctx.realm,
                              "set " + name,
                              1,
                              (self, args) -> call(ctx, self, args, property.setter)))));
    }

    private T construct(NativeContext ctx, Object[] args) throws Exception {
      var previous = ctx.realm.beforeCallback();
      try {
        return type.factory.create(ctx, ctx.arguments(args));
      } finally {
        ctx.realm.afterCallback(previous);
      }
    }

    private Object call(NativeContext ctx, Object self, Object[] args, Method<T> body) {
      T host = type.unwrap(ctx, self);
      var previous = ctx.realm.beforeCallback();
      try {
        return ctx.realm.importValue(body.call(host, ctx, ctx.arguments(args)));
      } catch (Exception ex) {
        throw NativeModule.translate(ex);
      } finally {
        // The callback may re-enter JS and rewrap the receiver after unwrapping it.
        Reference.reachabilityFence(self);
        Reference.reachabilityFence(args);
        ctx.realm.afterCallback(previous);
      }
    }

    private static void fixed(JsObject obj, String name, Object value) {
      Intrinsics.define(obj, name, value, PropertyAttributes.FIXED);
    }
  }

  Installed<T> install(NativeContext ctx) {
    return new Installed<>(this, ctx);
  }
}
