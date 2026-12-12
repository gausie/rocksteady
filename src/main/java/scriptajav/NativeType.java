package scriptajav;

import java.util.*;
import scriptajav.Engine.*;
import scriptajav.NativeModule.*;

/** A host type is identified by this registration, independently of the Java class. */
public final class NativeType<T> {
  @FunctionalInterface
  public interface Method<T> {
    Object call(T receiver, Context context, Arguments arguments) throws Exception;
  }

  final String name;
  private final Factory<T> factory;
  private final int arity;
  private final Map<String, Member> statics;
  private final Map<String, Property<T>> properties;
  private final Map<String, Map<Integer, Method<T>>> methods;

  private record Property<T>(Method<T> getter, Method<T> setter) {}

  private NativeType(Builder<T> b) {
    name = b.name;
    factory = b.factory;
    arity = b.arity;
    statics = b.statics.snapshot();
    properties = Map.copyOf(b.properties);
    methods = new LinkedHashMap<>();
    b.methods.forEach((key, value) -> methods.put(key, Map.copyOf(value)));
  }

  public static <T> Builder<T> builder(String name) {
    return new Builder<>(name);
  }

  public static final class Builder<T> {
    private final String name;
    private Factory<T> factory;
    private int arity;
    private final NativeModule.Builder statics = NativeModule.builder();
    private final Map<String, Map<Integer, Method<T>>> methods = new LinkedHashMap<>();
    private final Map<String, Property<T>> properties = new LinkedHashMap<>();

    private Builder(String name) {
      this.name = Objects.requireNonNull(name);
    }

    public Builder<T> constructor(int arity, Factory<T> create) {
      if (factory != null || arity < 0) throw new IllegalArgumentException("Invalid constructor");
      Objects.requireNonNull(create);
      this.arity = arity;
      factory = create;
      return this;
    }

    public Builder<T> method(String name, int arity, Method<T> fn) {
      Objects.requireNonNull(fn);
      if (arity < 0
          || name.equals("constructor")
          || properties.containsKey(name)
          || methods.computeIfAbsent(name, k -> new HashMap<>()).putIfAbsent(arity, fn) != null)
        throw NativeModule.duplicate(name);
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

    public Builder<T> staticFunction(String name, int arity, Function fn) {
      checkStatic(name);
      statics.function(name, arity, fn);
      return this;
    }

    public Builder<T> constant(String name, Object value) {
      checkStatic(name);
      statics.constant(name, value);
      return this;
    }

    private void checkStatic(String name) {
      if (Set.of("name", "prototype", "length").contains(name)) throw NativeModule.duplicate(name);
    }

    public NativeType<T> build() {
      return new NativeType<>(this);
    }
  }

  @FunctionalInterface
  public interface Factory<T> {
    T create(Context context, Arguments args) throws Exception;
  }

  private static final class Wrapper extends Obj {
    final NativeType<?> type;
    final Object value;

    Wrapper(Obj proto, NativeType<?> type, Object value) {
      super(proto.owner, proto);
      this.type = type;
      this.value = value;
    }
  }

  @SuppressWarnings("unchecked")
  T unwrap(Context ctx, Object value) {
    if (value instanceof Wrapper w && w.owner == ctx.realm && w.type == this) return (T) w.value;
    throw ctx.typeError("Expected " + name + " receiver");
  }

  static final class Installed<T> {
    final Builtin constructor;
    final Obj prototype;
    final NativeType<T> type;
    final IdentityHashMap<T, Wrapper> wrappers = new IdentityHashMap<>();

    Installed(NativeType<T> type, Context ctx) {
      this.type = type;
      prototype = new Obj(ctx.realm, ctx.realm.objectPrototype);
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
                  return NativeModule.invoke(
                      ctx, args, (context, actual) -> wrap(type.factory.create(context, actual)));
                };
      link(constructor, prototype, Attributes.FIXED);
      type.statics.forEach((name, member) -> fixed(constructor, name, member.create(ctx, name)));
      type.methods.forEach(
          (name, table) ->
              fixed(
                  prototype,
                  name,
                  new Builtin(
                      ctx.realm,
                      name,
                      Collections.min(table.keySet()),
                      (self, args) -> {
                        Method<T> body = table.get(args.length);
                        if (body == null) throw ctx.typeError("No overload for " + name);
                        return call(ctx, self, args, body);
                      })));
      type.properties.forEach(
          (name, property) ->
              fixed(
                  prototype,
                  name,
                  new Accessor(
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

    private Object call(Context ctx, Object self, Object[] args, Method<T> body) {
      T host = type.unwrap(ctx, self);
      return NativeModule.invoke(ctx, args, (context, actual) -> body.call(host, context, actual));
    }

    Object wrap(T host) {
      Objects.requireNonNull(host);
      return wrappers.computeIfAbsent(host, v -> new Wrapper(prototype, type, v));
    }

    private static void fixed(Obj obj, String name, Object value) {
      define(obj, name, value, Attributes.FIXED);
    }
  }

  // Specialized engine objects already carry their payload. Register them
  // directly without a second wrapper or a host identity map.
  static void intrinsic(Obj namespace, String name, Builtin constructor, Obj prototype) {
    define(namespace, name, constructor, Attributes.METHOD);
    link(constructor, prototype, Attributes.METHOD);
  }

  private static void link(Builtin constructor, Obj prototype, Attributes attributes) {
    // Builtin already supplies the fixed prototype descriptor.
    constructor.properties.put("prototype", prototype);
    define(prototype, "constructor", constructor, attributes);
  }

  static void getter(Obj prototype, String name, NativeBody body) {
    define(
        prototype,
        name,
        new Accessor(new Builtin(prototype.owner, "get " + name, 0, body), null),
        Attributes.INFO);
  }

  static void define(Obj obj, Object key, Object value, Attributes attributes) {
    obj.properties.put(key, value);
    obj.setAttributes(key, attributes);
  }

  Installed<T> install(Context ctx) {
    return new Installed<>(this, ctx);
  }
}
