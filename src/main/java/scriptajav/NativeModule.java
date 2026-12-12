package scriptajav;

import java.lang.ref.Reference;
import java.util.*;
import scriptajav.Engine.*;
import scriptajav.Engine.Error;

/** An immutable allow-list of exports. No Java member discovery is performed. */
public final class NativeModule {
  @FunctionalInterface
  public interface Function {
    Object call(Context context, Arguments arguments) throws Exception;
  }

  /** Values returned by wrap belong to this callback's realm. */
  public static final class Context {
    final Realm realm;
    private IdentityHashMap<NativeType<?>, NativeType.Installed<?>> types;

    private Context(Realm realm) {
      this.realm = realm;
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

    public Error typeError(String detail) {
      return new Error("TypeError", detail);
    }
  }

  /** Strict conversions. Missing values are undefined. Numbers are never silently truncated. */
  public static final class Arguments {
    private final Context context;
    private final Object[] values;

    Arguments(Context context, Object[] values) {
      this.context = context;
      this.values = values;
    }

    public int size() {
      return values.length;
    }

    public Object get(int index) {
      if (index < 0) throw new IndexOutOfBoundsException(index);
      return Engine.arg(values, index);
    }

    public String getString(int i) {
      if (get(i) instanceof String v) return v;
      throw expected(i, "string");
    }

    public double getDouble(int i) {
      if (get(i) instanceof Double v) return v;
      throw expected(i, "number");
    }

    public boolean getBoolean(int i) {
      if (get(i) instanceof Boolean v) return v;
      throw expected(i, "boolean");
    }

    public int getInt(int i) {
      double n = getDouble(i);
      if (n == (int) n) return (int) n;
      throw expected(i, "integer");
    }

    public <T> T get(int i, NativeType<T> type) {
      return type.unwrap(context, get(i));
    }

    private Error expected(int i, String name) {
      return context.typeError("Expected " + name + " at argument " + i);
    }
  }

  interface Member {
    Object create(Context context, String name);
  }

  private record Intrinsic(int length, java.util.function.Function<Realm, NativeBody> factory)
      implements Member {
    Builtin bind(Realm realm, String key) {
      return new Builtin(realm, key, length, factory.apply(realm));
    }

    public Object create(Context context, String name) {
      return bind(context.realm, name);
    }
  }

  private record Export(String key, Member member) {}

  private final Export[] exports;

  private NativeModule(Builder b) {
    exports =
        b.snapshot().entrySet().stream()
            .map(e -> new Export(e.getKey(), e.getValue()))
            .toArray(Export[]::new);
  }

  // Intrinsics bind directly without allocating a host context or iterator.
  Obj install(Realm realm, String name) {
    Context context = null;
    Obj namespace = new Obj(realm, realm.objectPrototype);
    for (Export export : exports) {
      String key = export.key;
      Object value;
      if (export.member instanceof Intrinsic fn) value = fn.bind(realm, key);
      else {
        if (context == null) context = new Context(realm);
        value = export.member.create(context, key);
      }
      namespace.properties.put(key, value);
      namespace.setAttributes(key, value instanceof Builtin ? Attributes.METHOD : Attributes.FIXED);
    }
    return installNamespace(namespace, name);
  }

  static Obj namespace(Realm realm, String name) {
    return installNamespace(new Obj(realm, realm.objectPrototype), name);
  }

  private static Obj installNamespace(Obj namespace, String name) {
    Realm realm = namespace.owner;
    namespace.properties.put(realm.tagKey, name);
    namespace.setAttributes(realm.tagKey, Attributes.INFO);
    realm.install(name, namespace);
    return namespace;
  }

  public static Builder builder() {
    return new Builder();
  }

  public static final class Builder {
    private Builder() {}

    private final Map<String, Member> members = new LinkedHashMap<>();
    private final Map<String, Map<Integer, Function>> functions = new LinkedHashMap<>();

    private void add(String name, Member member) {
      Objects.requireNonNull(name);
      if (functions.containsKey(name) || members.putIfAbsent(name, member) != null)
        throw duplicate(name);
    }

    public Builder constant(String name, Object value) {
      if (value != null
          && value != Engine.UNDEFINED
          && !(value instanceof Boolean || value instanceof String || value instanceof Number))
        throw new IllegalArgumentException("Constants must be scalar values");
      add(name, (ctx, key) -> ctx.realm.importValue(value));
      return this;
    }

    public Builder type(NativeType<?> type) {
      add(type.name, (ctx, key) -> ctx.type(type).constructor);
      return this;
    }

    Builder intrinsic(String name, int length, NativeBody body) {
      return intrinsicFactory(name, length, r -> body);
    }

    Builder intrinsicFactory(
        String name, int length, java.util.function.Function<Realm, NativeBody> factory) {
      add(name, new Intrinsic(length, factory));
      return this;
    }

    public Builder function(String name, Function body) {
      return register(name, -1, body);
    }

    public Builder function(String name, int arity, Function body) {
      if (arity < 0) throw new IllegalArgumentException("Negative arity");
      return register(name, arity, body);
    }

    private Builder register(String name, int arity, Function body) {
      Objects.requireNonNull(body);
      Objects.requireNonNull(name);
      if (members.containsKey(name)) throw duplicate(name);
      var set = functions.computeIfAbsent(name, n -> new TreeMap<>());
      if (set.containsKey(-1)
          || arity < 0 && !set.isEmpty()
          || set.putIfAbsent(arity, body) != null) throw duplicate(name);
      return this;
    }

    Map<String, Member> snapshot() {
      var result = new LinkedHashMap<>(members);
      functions.forEach(
          (name, options) -> {
            var calls = Map.copyOf(options);
            int length = Math.max(0, Collections.min(calls.keySet()));
            result.put(
                name,
                (ctx, key) ->
                    new Builtin(
                        ctx.realm,
                        key,
                        length,
                        (receiver, args) -> {
                          Function fn = calls.getOrDefault(args.length, calls.get(-1));
                          if (fn == null)
                            throw ctx.typeError(
                                "No overload for " + key + " with " + args.length + " arguments");
                          return invoke(ctx, args, fn);
                        }));
          });
      return Collections.unmodifiableMap(result);
    }

    public NativeModule build() {
      return new NativeModule(this);
    }
  }

  static IllegalArgumentException duplicate(String name) {
    return new IllegalArgumentException("Duplicate member " + name);
  }

  private static Object invoke(Context ctx, Object[] args, Function body) {
    try {
      return ctx.realm.importValue(body.call(ctx, new Arguments(ctx, args)));
    } catch (Exception ex) {
      throw translate(ex);
    } finally {
      // Keep input wrappers alive if the callback unwraps them and later re-exports a payload.
      Reference.reachabilityFence(args);
    }
  }

  static Error translate(Exception ex) {
    if (ex instanceof Error e) return e;
    if (ex instanceof InterruptedException) Thread.currentThread().interrupt();
    return new Error("Error", "Native callback failed");
  }

  static final class Registry {
    final Context context;
    final Map<String, NativeModule> modules = new HashMap<>();
    final IdentityHashMap<NativeModule, Map<String, Object>> cache = new IdentityHashMap<>();

    Registry(Realm realm) {
      context = new Context(realm);
    }

    void trimWrappers() {
      if (context.types != null) context.types.values().forEach(NativeType.Installed::trim);
    }

    Map<String, Object> exports(NativeModule module) {
      return cache.computeIfAbsent(
          module,
          m -> {
            Map<String, Object> exports = new LinkedHashMap<>();
            for (Export e : m.exports) exports.put(e.key, e.member.create(context, e.key));
            return exports;
          });
    }

    Obj global(NativeModule module) {
      Obj obj = new Obj(context.realm, null);
      exports(module)
          .forEach(
              (name, value) -> {
                obj.properties.put(name, value);
                obj.setAttributes(name, new Attributes(false, true, false));
              });
      obj.extensible = false;
      return obj;
    }
  }
}
