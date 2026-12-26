package ie.gaus.rocksteady.nativeapi;

import static ie.gaus.rocksteady.internal.objects.JsObject.EMPTY_PROPERTIES;

import ie.gaus.rocksteady.Engine;
import ie.gaus.rocksteady.internal.builtins.Intrinsics;
import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.objects.PropertyAccessor;
import ie.gaus.rocksteady.internal.objects.PropertyAttributes;
import ie.gaus.rocksteady.internal.runtime.Functions.Builtin;
import ie.gaus.rocksteady.internal.runtime.Functions.TargetConstructor;
import ie.gaus.rocksteady.internal.runtime.Steps;
import ie.gaus.rocksteady.nativeapi.NativeModule.Function;
import ie.gaus.rocksteady.nativeapi.NativeModule.Member;
import ie.gaus.rocksteady.nativeapi.NativeModule.Overloads;
import java.lang.ref.Reference;
import java.util.*;

/// A JavaScript class that a Java type supplies: a constructor, methods and properties that operate
/// on Java objects.
///
/// {@snippet :
/// var counter = NativeType.<AtomicInteger>builder("Counter")
///     .constructor(1, (ctx, args) -> new AtomicInteger(args.getInt(0)))
///     .property("value", (c, ctx, args) -> c.get())
///     .method("increment", 0, (c, ctx, args) -> c.incrementAndGet())
///     .build();
/// var realm = new Realm().nativeGlobals(NativeModule.builder().type(counter).build());
/// }
///
/// Scripts see each Java object through a wrapper. In one realm and registration, a Java object
/// always gets the same wrapper while that wrapper is reachable. Thus, the engine keeps the
/// identity of the wrapper and all properties that the script adds. A live wrapper keeps its Java
/// object alive. The opposite is not true. If the script has no reference to a wrapper, the garbage
/// collector can remove the wrapper. Later, the engine can replace it with a new wrapper.
///
/// The registration identifies the type, not the Java class. Two registrations for the same class
/// are different JavaScript classes. A realm never accepts an object from a different realm.
///
/// Like a [NativeModule], a type is immutable and all realms can share it. Exceptions that
/// callbacks throw get to scripts as [NativeModule] describes.
///
/// @param <T> the Java type of the objects
public final class NativeType<T> {
  /// The implementation of a method, getter or setter. A setter gets the new value as its only
  /// argument. The engine ignores the result of a setter.
  ///
  /// @param <T> the Java type of the receiver
  @FunctionalInterface
  public interface Method<T> {
    /// Runs the method on the thread of the realm.
    ///
    /// @param receiver the Java object of `this`
    /// @param context the context of the realm
    /// @param arguments the arguments
    /// @return the result
    /// @throws Exception to make the call fail
    Object call(T receiver, NativeContext context, NativeArguments arguments) throws Exception;
  }

  /// The implementation of a static getter.
  ///
  /// @param <T> the Java type of the native type
  @FunctionalInterface
  public interface StaticGetter<T> {
    /// Calculates the value of the property each time a script reads it.
    ///
    /// @param context the context of the realm
    /// @param type the type that the property is part of, for example to [NativeContext#wrap] an
    ///   instance
    /// @return the value
    /// @throws Exception to make the read fail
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

  /// Starts a builder for a type.
  ///
  /// @param <T> the Java type of the objects
  /// @param name the JavaScript class name
  /// @return a new builder
  public static <T> Builder<T> builder(String name) {
    return new Builder<>(name);
  }

  /// Builds a [NativeType]. You can use each name one time for instance members and one time for
  /// static members. The exception is overloads with different numbers of arguments.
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

    /// Prevents scripts from adding properties to instances. Registered setters continue to work.
    ///
    /// @return this builder
    public Builder<T> sealed() {
      sealed = true;
      return this;
    }

    /// Lets scripts create instances with `new`. If the type has no constructor, instances can come
    /// only from Java through [NativeContext#wrap], and `new` throws a `TypeError`. A call to the
    /// class without `new` always throws a `TypeError`.
    ///
    /// A call to the constructor must have exactly `arity` arguments. JavaScript cannot make a
    /// subclass of the type.
    ///
    /// @param arity the number of arguments
    /// @param create makes the Java object
    /// @return this builder
    /// @throws IllegalArgumentException if the type has a constructor already or `arity` is
    ///   negative
    public Builder<T> constructor(int arity, Factory<T> create) {
      if (factory != null || arity < 0) throw new IllegalArgumentException("Invalid constructor");
      Objects.requireNonNull(create);
      this.arity = arity;
      factory = create;
      return this;
    }

    /// Adds an instance method that accepts any number of arguments.
    ///
    /// @param name the method name
    /// @param fn the implementation
    /// @return this builder
    /// @throws IllegalArgumentException if the name is in use or is `constructor`
    public Builder<T> method(String name, Method<T> fn) {
      return register(name, -1, fn);
    }

    /// Adds an instance method, or an overload of a method, for an exact number of arguments.
    ///
    /// @param name the method name
    /// @param arity the number of arguments that this overload accepts
    /// @param fn the implementation
    /// @return this builder
    /// @throws IllegalArgumentException if `arity` is negative, if the name is `constructor` or a
    ///   property, if the name has a variable-argument method, or if the name has this arity
    ///   already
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

    /// Adds a read-only instance property. An assignment to the property throws a `TypeError`.
    ///
    /// @param name the property name
    /// @param get calculates the value on each read
    /// @return this builder
    /// @throws IllegalArgumentException if the name is in use or is `constructor`
    public Builder<T> property(String name, Method<T> get) {
      return property(name, get, null);
    }

    /// Adds an instance property with a getter and an optional setter.
    ///
    /// @param name the property name
    /// @param get calculates the value on each read
    /// @param set gets the assigned values, or `null` for a read-only property
    /// @return this builder
    /// @throws IllegalArgumentException if the name is in use or is `constructor`
    public Builder<T> property(String name, Method<T> get, Method<T> set) {
      if (name.equals("constructor")
          || methods.containsKey(name)
          || properties.putIfAbsent(name, new Property<>(Objects.requireNonNull(get), set)) != null)
        throw NativeModule.duplicate(name);
      return this;
    }

    /// Adds a static function on the class that accepts any number of arguments.
    ///
    /// @param name the function name
    /// @param fn the implementation
    /// @return this builder
    /// @throws IllegalArgumentException if the name is in use or is `name`, `prototype` or `length`
    public Builder<T> staticFunction(String name, Function fn) {
      checkStatic(name);
      statics.function(name, fn);
      return this;
    }

    /// Adds a static function, or an overload of a static function, for an exact number of
    /// arguments.
    ///
    /// @param name the function name
    /// @param arity the number of arguments that this overload accepts
    /// @param fn the implementation
    /// @return this builder
    /// @throws IllegalArgumentException if `arity` is negative, or if the name is in use or is
    ///   `name`, `prototype` or `length`
    public Builder<T> staticFunction(String name, int arity, Function fn) {
      checkStatic(name);
      statics.function(name, arity, fn);
      return this;
    }

    /// Adds a read-only static property. The getter calculates the value on each read. The getter
    /// gets the type, and thus it can return instances of the type.
    ///
    /// @param name the property name
    /// @param getter calculates the value
    /// @return this builder
    /// @throws IllegalArgumentException if the name is in use or is `name`, `prototype` or `length`
    public Builder<T> staticProperty(String name, StaticGetter<T> getter) {
      checkStatic(name);
      if (statics.contains(name)) throw NativeModule.duplicate(name);
      staticProperties.put(name, Objects.requireNonNull(getter));
      return this;
    }

    /// Adds a static constant. See [NativeModule.Builder#constant] for the permitted values.
    ///
    /// @param name the property name
    /// @param value the value
    /// @return this builder
    /// @throws IllegalArgumentException if the name is in use or is `name`, `prototype` or
    ///   `length`, or if the value is not permitted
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

  /// Makes the Java object for a `new` expression. See [Builder#constructor].
  ///
  /// @param <T> the Java type of the objects
  @FunctionalInterface
  public interface Factory<T> {
    /// Makes the object.
    ///
    /// @param context the context of the realm
    /// @param args the constructor arguments
    /// @return the new object, which must not be `null`
    /// @throws Exception to make the construction fail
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
                            var previous = Steps.beforeCallback(ctx.realm);
                            try {
                              return ctx.realm.importValue(getter.get(ctx, type));
                            } catch (Exception e) {
                              throw NativeModule.translate(e);
                            } finally {
                              Steps.afterCallback(ctx.realm, previous);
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
      var previous = Steps.beforeCallback(ctx.realm);
      try {
        return type.factory.create(ctx, ctx.arguments(args));
      } finally {
        Steps.afterCallback(ctx.realm, previous);
      }
    }

    private Object call(NativeContext ctx, Object self, Object[] args, Method<T> body) {
      T host = type.unwrap(ctx, self);
      var previous = Steps.beforeCallback(ctx.realm);
      try {
        return ctx.realm.importValue(body.call(host, ctx, ctx.arguments(args)));
      } catch (Exception ex) {
        throw NativeModule.translate(ex);
      } finally {
        // The callback may re-enter JS and rewrap the receiver after unwrapping it.
        Reference.reachabilityFence(self);
        Reference.reachabilityFence(args);
        Steps.afterCallback(ctx.realm, previous);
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
