package rocksteady.nativeapi;

import java.lang.ref.Reference;
import java.util.*;
import rocksteady.Engine;
import rocksteady.internal.objects.JsObject;
import rocksteady.internal.objects.PropertyAttributes;
import rocksteady.internal.runtime.Frame;
import rocksteady.internal.runtime.Functions.Builtin;
import rocksteady.internal.runtime.Functions.NativeBody;
import rocksteady.internal.runtime.GuestException;
import rocksteady.internal.runtime.HostAbort;
import rocksteady.internal.runtime.NativeDefinition;
import rocksteady.internal.runtime.RuntimeRealm;

/** An immutable allow-list of exports. No Java member discovery is performed. */
public abstract sealed class NativeModule {
  @FunctionalInterface
  public interface Factory {
    NativeModule create(NativeContext context) throws Exception;
  }

  @FunctionalInterface
  public interface Function {
    Object call(NativeContext context, NativeArguments arguments) throws Exception;
  }

  @FunctionalInterface
  public interface ValueFactory {
    Object create(NativeContext context) throws Exception;
  }

  interface Member {
    Object create(NativeContext context, String name);
  }

  private record Export(String key, Member member) {}

  private record Specialization(NativeSignature signature, Function target) {}

  private final Export[] exports;
  private final Factory factory;

  private NativeModule(Builder b) {
    factory = null;
    exports =
        b.snapshot().entrySet().stream()
            .map(e -> new Export(e.getKey(), e.getValue()))
            .toArray(Export[]::new);
  }

  private NativeModule(Factory factory) {
    this.factory = Objects.requireNonNull(factory);
    exports = new Export[0];
  }

  /** Lazily create one definition per realm, retrying if creation fails. */
  public static NativeModule perRealm(Factory factory) {
    return new Definition(factory);
  }

  public static Builder builder() {
    return new Builder();
  }

  // Module functions, static functions and prototype methods use the same overload rules.
  // A variable-argument registration owns the entire name.
  static <F> void addOverload(Map<String, Map<Integer, F>> table, String name, int arity, F fn) {
    Objects.requireNonNull(fn);
    Objects.requireNonNull(name);
    var options = table.computeIfAbsent(name, k -> new HashMap<>());
    if (options.containsKey(-1)
        || arity < 0 && !options.isEmpty()
        || options.putIfAbsent(arity, fn) != null) throw duplicate(name);
  }

  record Overloads<F>(Map<Integer, F> options, int arity) {
    Overloads(Map<Integer, F> options) {
      this(Map.copyOf(options), Collections.min(options.keySet()));
    }

    int length() {
      return Math.max(0, arity);
    }

    F select(int count) {
      return options.get(arity < 0 ? -1 : count);
    }
  }

  public static final class Builder {
    private Builder() {}

    private final Map<String, Member> members = new LinkedHashMap<>();
    private final Map<String, Map<Integer, Function>> functions = new LinkedHashMap<>();
    private final Map<String, List<Specialization>> specializations = new HashMap<>();

    boolean contains(String name) {
      return members.containsKey(name) || functions.containsKey(name);
    }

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

    /** Build an object or other guest value once per realm when this module is installed. */
    public Builder value(String name, ValueFactory factory) {
      Objects.requireNonNull(factory);
      add(
          name,
          (ctx, key) -> {
            try {
              return ctx.realm.importValue(factory.create(ctx));
            } catch (Exception e) {
              throw translate(e);
            }
          });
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
      if (members.containsKey(name)) throw duplicate(name);
      addOverload(functions, name, arity, body);
      return this;
    }

    /** Hint the types of an existing function without changing arity or accepted inputs. */
    public Builder specialize(String name, NativeSignature signature) {
      return addHint(name, signature, fallback(name, signature));
    }

    /**
     * Supply an equivalent implementation for exact argument matches. The existing callback handles
     * every other input. A different result type or a thrown exception never retries a call.
     */
    public Builder specialize(String name, NativeSignature signature, Function target) {
      Objects.requireNonNull(target);
      fallback(name, signature);
      return addHint(name, signature, target);
    }

    private Builder addHint(String name, NativeSignature signature, Function target) {
      var hints = specializations.computeIfAbsent(name, k -> new ArrayList<>());
      for (var hint : hints)
        if (hint.signature.parameters().equals(signature.parameters())) throw duplicate(name);
      hints.add(new Specialization(signature, target));
      return this;
    }

    private Function fallback(String name, NativeSignature signature) {
      var options = functions.get(name);
      if (options != null) {
        var function = options.getOrDefault(signature.parameters().size(), options.get(-1));
        if (function != null) return function;
      }
      throw new IllegalArgumentException("No matching function for " + name);
    }

    Map<String, Member> snapshot() {
      var result = new LinkedHashMap<>(members);
      functions.forEach(
          (name, options) -> {
            var calls = new Overloads<>(options);
            var hints =
                specializations.getOrDefault(name, List.of()).toArray(Specialization[]::new);
            result.put(
                name,
                (ctx, key) -> {
                  NativeBody body =
                      hints.length == 0
                          ? (receiver, args) ->
                              dispatch(ctx, key, calls, new NativeArguments(ctx, args))
                          : new GuardedFunction(ctx, key, calls, hints);
                  return new Builtin(ctx.realm, key, calls.length(), body);
                });
          });
      return Collections.unmodifiableMap(result);
    }

    public NativeModule build() {
      return new Definition(this);
    }
  }

  static IllegalArgumentException duplicate(String name) {
    return new IllegalArgumentException("Duplicate member " + name);
  }

  private record GuardedFunction(
      NativeContext ctx, String name, Overloads<Function> calls, Specialization[] hints)
      implements NativeDefinition.Guarded {
    @Override
    public Object invoke(Frame caller, Object[] args) {
      return call(caller, args.length == 0 ? ctx.emptyArguments : new NativeArguments(ctx, args));
    }

    @Override
    public Object invokeOne(Frame caller, Object value) {
      return call(caller, new NativeArguments(ctx, value));
    }

    private Object call(Frame caller, NativeArguments args) {
      for (var hint : hints) {
        if (!hint.signature.accepts(ctx, args)) continue;
        ctx.realm.specializedNativeCalls++;
        Object result = NativeModule.invoke(ctx, args, hint.target);
        if (caller != null) ctx.realm.nativeResult(caller, hint.signature.result(), result);
        return result;
      }
      return dispatch(ctx, name, calls, args);
    }
  }

  private static Object dispatch(
      NativeContext ctx, String key, Overloads<Function> calls, NativeArguments args) {
    Function fn = calls.select(args.size());
    if (fn == null)
      throw ctx.typeError("No overload for " + key + " with " + args.size() + " arguments");
    return invoke(ctx, args, fn);
  }

  private static Object invoke(NativeContext ctx, NativeArguments args, Function body) {
    var previous = ctx.realm.beforeCallback();
    try {
      return ctx.realm.importValue(body.call(ctx, args));
    } catch (Exception ex) {
      throw translate(ex);
    } finally {
      // Keep input wrappers alive if the callback unwraps them and later re-exports a payload.
      Reference.reachabilityFence(args);
      ctx.realm.afterCallback(previous);
    }
  }

  static GuestException translate(Exception ex) {
    if (ex instanceof HostAbort abort) throw abort;
    if (ex instanceof GuestException e) return e;
    if (ex instanceof InterruptedException) Thread.currentThread().interrupt();
    return new GuestException("Error", "Native callback failed");
  }

  // Only the private implementation talks to the engine's registry.
  private static final class Definition extends NativeModule implements NativeDefinition {
    Definition(Factory factory) {
      super(factory);
    }

    Definition(Builder builder) {
      super(builder);
    }

    @Override
    public Registry createRegistry(RuntimeRealm realm) {
      return new Bindings(realm);
    }
  }

  private static final class Bindings extends NativeDefinition.Registry {
    final NativeContext context;
    final IdentityHashMap<NativeModule, Map<String, Object>> cache = new IdentityHashMap<>();

    Bindings(RuntimeRealm realm) {
      context = new NativeContext(realm);
    }

    @Override
    public NativeContext context() {
      return context;
    }

    @Override
    public void trimWrappers() {
      context.trim();
    }

    @Override
    public Map<String, Object> exports(NativeModule module) {
      var ready = cache.get(module);
      if (ready != null) return ready;
      if (cache.containsKey(module)) throw context.typeError("Recursive native module factory");
      cache.put(module, null);
      try {
        Map<String, Object> values;
        if (module.factory != null) {
          values = exports(Objects.requireNonNull(module.factory.create(context)));
        } else {
          values = new LinkedHashMap<>();
          for (Export e : module.exports) values.put(e.key, e.member.create(context, e.key));
        }
        cache.put(module, values);
        return values;
      } catch (Exception failure) {
        throw translate(failure);
      } finally {
        cache.remove(module, null);
      }
    }

    @Override
    public JsObject global(NativeModule module) {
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
