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

/** A host type is identified by this registration, independently of the Java class. */
public final class NativeType<T> {
  @FunctionalInterface
  public interface Method<T> {
    Object call(T receiver, NativeContext context, NativeArguments arguments) throws Exception;
  }

  @FunctionalInterface
  public interface StaticGetter<T> {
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

  public static <T> Builder<T> builder(String name) {
    return new Builder<>(name);
  }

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

    /** Disallow additional own properties on instances. Registered setters still work. */
    public Builder<T> sealed() {
      sealed = true;
      return this;
    }

    /** Uses the same realm-local wrapper identity as {@link NativeContext#wrap}. */
    public Builder<T> constructor(int arity, Factory<T> create) {
      if (factory != null || arity < 0) throw new IllegalArgumentException("Invalid constructor");
      Objects.requireNonNull(create);
      this.arity = arity;
      factory = create;
      return this;
    }

    /** Accept any number of arguments. This name cannot also have fixed-arity overloads. */
    public Builder<T> method(String name, Method<T> fn) {
      return register(name, -1, fn);
    }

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

    public Builder<T> property(String name, Method<T> get) {
      return property(name, get, null);
    }

    public Builder<T> property(String name, Method<T> get, Method<T> set) {
      if (name.equals("constructor")
          || methods.containsKey(name)
          || properties.putIfAbsent(name, new Property<>(Objects.requireNonNull(get), set)) != null)
        throw NativeModule.duplicate(name);
      return this;
    }

    /** Accept any number of arguments, like NativeModule.Builder.function. */
    public Builder<T> staticFunction(String name, Function fn) {
      checkStatic(name);
      statics.function(name, fn);
      return this;
    }

    public Builder<T> staticFunction(String name, int arity, Function fn) {
      checkStatic(name);
      statics.function(name, arity, fn);
      return this;
    }

    /** A read-only static property evaluated on access, after the constructor is installed. */
    public Builder<T> staticProperty(String name, StaticGetter<T> getter) {
      checkStatic(name);
      if (statics.contains(name)) throw NativeModule.duplicate(name);
      staticProperties.put(name, Objects.requireNonNull(getter));
      return this;
    }

    public Builder<T> constant(String name, Object value) {
      checkStatic(name);
      statics.constant(name, value);
      return this;
    }

    private void checkStatic(String name) {
      if (Set.of("name", "prototype", "length").contains(name)
          || staticProperties.containsKey(name)) throw NativeModule.duplicate(name);
    }

    public NativeType<T> build() {
      return new NativeType<>(this);
    }
  }

  @FunctionalInterface
  public interface Factory<T> {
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
