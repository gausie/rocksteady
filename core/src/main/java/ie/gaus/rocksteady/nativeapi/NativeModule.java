package ie.gaus.rocksteady.nativeapi;

import ie.gaus.rocksteady.Engine;
import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.objects.PropertyAttributes;
import ie.gaus.rocksteady.internal.runtime.Functions.Builtin;
import ie.gaus.rocksteady.internal.runtime.GuestException;
import ie.gaus.rocksteady.internal.runtime.HostAbort;
import ie.gaus.rocksteady.internal.runtime.NativeDefinition;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import java.lang.ref.Reference;
import java.util.*;

/// A set of named values implemented in Java, exposed to scripts as an importable module or as
/// globals.
///
/// Only the members you register are visible: there is no reflection, and scripts cannot reach any
/// other Java class or method.
///
/// {@snippet :
/// var api = NativeModule.builder()
///     .constant("version", 1)
///     .function("upper", 1, (ctx, args) -> args.getString(0).toUpperCase(Locale.ROOT))
///     .type(counterType)
///     .build();
/// var modules = ModuleResolver.builder()
///     .nativeModule("app", api)
///     .resolver(id -> "import {upper} from 'app'; export const s = upper('hi');")
///     .build();
/// new Realm().runModule("main", modules);
/// }
///
/// A module is immutable and can be shared by any number of realms on any threads. Its values are
/// created separately in each realm, on first use. Make it importable with
/// [ie.gaus.rocksteady.ModuleResolver.Builder#nativeModule], or install it as globals with
/// [ie.gaus.rocksteady.Realm#nativeGlobal] or [ie.gaus.rocksteady.Realm#nativeGlobals].
///
/// ## Errors in callbacks
///
/// To throw a JavaScript error from a callback, throw one created by the context, such as
/// [NativeContext#typeError]. Any other exception becomes a generic JavaScript `Error` with no
/// details, so Java exception messages never reach scripts.
public abstract sealed class NativeModule {
  /// Creates a module for one realm. See [#perRealm].
  @FunctionalInterface
  public interface Factory {
    /// Creates the module.
    ///
    /// @param context the context of the realm the module is for
    /// @return the module
    /// @throws Exception if the module cannot be created; the next load will try again
    NativeModule create(NativeContext context) throws Exception;
  }

  /// The implementation of a native function.
  @FunctionalInterface
  public interface Function {
    /// Runs the function on the realm's thread.
    ///
    /// @param context the realm's context
    /// @param arguments the arguments
    /// @return the result; see the [package documentation][ie.gaus.rocksteady] for the values
    ///   JavaScript can represent
    /// @throws Exception to fail the call; see [NativeModule] for how exceptions reach the script
    Object call(NativeContext context, NativeArguments arguments) throws Exception;
  }

  /// Creates a member's value for one realm. See [Builder#value].
  @FunctionalInterface
  public interface ValueFactory {
    /// Creates the value.
    ///
    /// @param context the context of the realm the value is for
    /// @return the value
    /// @throws Exception if the value cannot be created
    Object create(NativeContext context) throws Exception;
  }

  interface Member {
    Object create(NativeContext context, String name);
  }

  private record Export(String key, Member member) {}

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

  /// Creates a module whose members are decided separately for each realm, the first time the realm
  /// uses it. Use this when the members depend on per-realm state. If the factory throws, it runs
  /// again on the next use.
  ///
  /// @param factory creates the module for a realm
  /// @return a module that delegates to the factory's result
  public static NativeModule perRealm(Factory factory) {
    return new Definition(factory);
  }

  /// Starts building a module.
  ///
  /// @return a new builder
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

  // Overloads by argument count, also in an array so a call needs no boxing or hashing. A
  // variable-argument registration sits alone at index zero.
  record Overloads<F>(Map<Integer, F> options, int arity, Object[] byCount) {
    Overloads(Map<Integer, F> options) {
      this(Map.copyOf(options), Collections.min(options.keySet()), table(options));
    }

    private static Object[] table(Map<Integer, ?> options) {
      if (options.containsKey(-1)) return new Object[] {options.get(-1)};
      Object[] table = new Object[Collections.max(options.keySet()) + 1];
      options.forEach((count, fn) -> table[count] = fn);
      return table;
    }

    int length() {
      return Math.max(0, arity);
    }

    @SuppressWarnings("unchecked")
    F select(int count) {
      if (arity < 0) return (F) byCount[0];
      return count < byCount.length ? (F) byCount[count] : null;
    }
  }

  /// Builds a [NativeModule]. Each name may be used once, except that [#function(String, int,
  /// Function)] may register several overloads with different argument counts.
  public static final class Builder {
    private Builder() {}

    private final Map<String, Member> members = new LinkedHashMap<>();
    private final Map<String, Map<Integer, Function>> functions = new LinkedHashMap<>();

    boolean contains(String name) {
      return members.containsKey(name) || functions.containsKey(name);
    }

    private void add(String name, Member member) {
      Objects.requireNonNull(name);
      if (functions.containsKey(name) || members.putIfAbsent(name, member) != null)
        throw duplicate(name);
    }

    /// Adds a constant.
    ///
    /// @param name the member name
    /// @param value a [String], [Boolean], [Number], `null` or
    ///   [ie.gaus.rocksteady.Engine#UNDEFINED]
    /// @return this builder
    /// @throws IllegalArgumentException if the name is taken or the value is not one of the above
    public Builder constant(String name, Object value) {
      if (value != null
          && value != Engine.UNDEFINED
          && !(value instanceof Boolean || value instanceof String || value instanceof Number))
        throw new IllegalArgumentException("Constants must be scalar values");
      add(name, (ctx, key) -> ctx.realm.importValue(value));
      return this;
    }

    /// Adds a value computed once per realm, the first time the module is used there. Use this for
    /// objects and other values that cannot be [#constant] values.
    ///
    /// @param name the member name
    /// @param factory creates the value
    /// @return this builder
    /// @throws IllegalArgumentException if the name is taken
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

    /// Adds a native type, under its name, as a constructor scripts can use with `new` (if it has a
    /// constructor) and `instanceof`.
    ///
    /// @param type the type
    /// @return this builder
    /// @throws IllegalArgumentException if the type's name is taken
    public Builder type(NativeType<?> type) {
      add(type.name, (ctx, key) -> ctx.type(type).constructor);
      return this;
    }

    /// Adds a function accepting any number of arguments.
    ///
    /// @param name the member name
    /// @param body the implementation
    /// @return this builder
    /// @throws IllegalArgumentException if the name is taken
    public Builder function(String name, Function body) {
      return register(name, -1, body);
    }

    /// Adds a function, or an overload of one, for an exact number of arguments. A call with an
    /// argument count no overload accepts throws a `TypeError` into the script.
    ///
    /// @param name the member name
    /// @param arity the number of arguments this overload accepts
    /// @param body the implementation
    /// @return this builder
    /// @throws IllegalArgumentException if `arity` is negative, the name is used by another kind of
    ///   member or by a variable-argument function, or this arity is already registered
    public Builder function(String name, int arity, Function body) {
      if (arity < 0) throw new IllegalArgumentException("Negative arity");
      return register(name, arity, body);
    }

    private Builder register(String name, int arity, Function body) {
      if (members.containsKey(name)) throw duplicate(name);
      addOverload(functions, name, arity, body);
      return this;
    }

    Map<String, Member> snapshot() {
      var result = new LinkedHashMap<>(members);
      functions.forEach(
          (name, options) -> {
            var calls = new Overloads<>(options);
            result.put(
                name,
                (ctx, key) ->
                    new Builtin(
                        ctx.realm, key, calls.length(), new BoundFunction(ctx, key, calls)));
          });
      return Collections.unmodifiableMap(result);
    }

    /// Creates the module.
    ///
    /// @return the module
    public NativeModule build() {
      return new Definition(this);
    }
  }

  static IllegalArgumentException duplicate(String name) {
    return new IllegalArgumentException("Duplicate member " + name);
  }

  private record BoundFunction(NativeContext ctx, String name, Overloads<Function> calls)
      implements NativeDefinition.ModuleFunction {
    @Override
    public Object apply(Object receiver, Object[] args) {
      return call(ctx.arguments(args));
    }

    @Override
    public Object invokeOne(Object value) {
      return call(new NativeArguments(ctx, value));
    }

    private Object call(NativeArguments args) {
      Function fn = calls.select(args.size());
      if (fn == null)
        throw ctx.typeError("No overload for " + name + " with " + args.size() + " arguments");
      var previous = ctx.realm.beforeCallback();
      try {
        return ctx.realm.importValue(fn.call(ctx, args));
      } catch (Exception ex) {
        throw translate(ex);
      } finally {
        // Keep input wrappers alive if the callback unwraps them and later re-exports a payload.
        Reference.reachabilityFence(args);
        ctx.realm.afterCallback(previous);
      }
    }
  }

  static GuestException translate(Exception ex) {
    if (ex instanceof HostAbort abort) throw abort;
    if (ex instanceof GuestException e) return e;
    if (ex instanceof InterruptedException) Thread.currentThread().interrupt();
    return GuestException.callbackFailure(ex);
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
