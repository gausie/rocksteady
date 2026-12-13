package scriptajav;

import java.lang.ref.Reference;
import java.util.*;
import scriptajav.Functions.Builtin;

/** An immutable allow-list of exports. No Java member discovery is performed. */
public final class NativeModule {
  @FunctionalInterface
  public interface Function {
    Object call(NativeContext context, NativeArguments arguments) throws Exception;
  }

  interface Member {
    Object create(NativeContext context, String name);
  }

  private record Export(String key, Member member) {}

  private final Export[] exports;

  private NativeModule(Builder b) {
    exports =
        b.snapshot().entrySet().stream()
            .map(e -> new Export(e.getKey(), e.getValue()))
            .toArray(Export[]::new);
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

  private static Object invoke(NativeContext ctx, Object[] args, Function body) {
    try {
      return ctx.realm.importValue(body.call(ctx, new NativeArguments(ctx, args)));
    } catch (Exception ex) {
      throw translate(ex);
    } finally {
      // Keep input wrappers alive if the callback unwraps them and later re-exports a payload.
      Reference.reachabilityFence(args);
    }
  }

  static JsException translate(Exception ex) {
    if (ex instanceof JsException e) return e;
    if (ex instanceof InterruptedException) Thread.currentThread().interrupt();
    return new JsException("Error", "Native callback failed");
  }

  static final class Registry {
    final NativeContext context;
    final Map<String, NativeModule> modules = new HashMap<>();
    final IdentityHashMap<NativeModule, Map<String, Object>> cache = new IdentityHashMap<>();

    Registry(Realm realm) {
      context = new NativeContext(realm);
    }

    void trimWrappers() {
      context.trim();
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

    JsObject global(NativeModule module) {
      JsObject obj = new JsObject(context.realm, null);
      exports(module)
          .forEach(
              (name, value) -> {
                obj.properties.put(name, value);
                obj.setAttributes(name, new PropertyAttributes(false, true, false));
              });
      obj.extensible = false;
      return obj;
    }
  }
}
