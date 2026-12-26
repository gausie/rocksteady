package ie.gaus.rocksteady.nativeapi;

import ie.gaus.rocksteady.Engine;
import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.objects.PropertyAttributes;
import ie.gaus.rocksteady.internal.runtime.Functions.Builtin;
import ie.gaus.rocksteady.internal.runtime.GuestException;
import ie.gaus.rocksteady.internal.runtime.HostAbort;
import ie.gaus.rocksteady.internal.runtime.NativeDefinition;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import ie.gaus.rocksteady.internal.runtime.Steps;
import java.lang.ref.Reference;
import java.util.*;

/// A set of named values that Java implements. Scripts can import the set as a module, or use it as
/// globals.
///
/// Scripts can see only the members that you register. Scripts cannot use reflection, and they
/// cannot get access to other Java classes or methods.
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
/// A module is immutable. Any number of realms on any threads can share it. The engine makes the
/// values of the module separately in each realm, when the realm first uses the module. To let
/// scripts import the module, use [ie.gaus.rocksteady.ModuleResolver.Builder#nativeModule]. To
/// install the module as globals, use [ie.gaus.rocksteady.Realm#nativeGlobal] or
/// [ie.gaus.rocksteady.Realm#nativeGlobals].
///
/// ## Errors in callbacks
///
/// To throw a JavaScript error from a callback, throw an error that the context makes, for example
/// [NativeContext#typeError]. The engine changes all other exceptions into a general JavaScript
/// `Error` without details. Thus, the messages of Java exceptions never get to scripts.
public abstract sealed class NativeModule {
  /// Makes a module for one realm. See [#perRealm].
  @FunctionalInterface
  public interface Factory {
    /// Makes the module.
    ///
    /// @param context the context of the realm that the module is for
    /// @return the module
    /// @throws Exception if the factory cannot make the module. The engine tries again on the next
    ///   load.
    NativeModule create(NativeContext context) throws Exception;
  }

  /// The implementation of a native function.
  @FunctionalInterface
  public interface Function {
    /// Runs the function on the thread of the realm.
    ///
    /// @param context the context of the realm
    /// @param arguments the arguments
    /// @return the result. See the [package documentation][ie.gaus.rocksteady] for the values that
    ///   JavaScript can represent.
    /// @throws Exception to make the call fail. See [NativeModule] for how exceptions get to the
    ///   script.
    Object call(NativeContext context, NativeArguments arguments) throws Exception;
  }

  /// Makes the value of a member for one realm. See [Builder#value].
  @FunctionalInterface
  public interface ValueFactory {
    /// Makes the value.
    ///
    /// @param context the context of the realm that the value is for
    /// @return the value
    /// @throws Exception if the factory cannot make the value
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

  /// Creates a module that has different members for each realm. The factory sets the members when
  /// a realm first uses the module. Use this method if the members depend on the state of each
  /// realm. If the factory throws an exception, the engine calls it again on the next use.
  ///
  /// @param factory makes the module for a realm
  /// @return a module that sends all operations to the result of the factory
  public static NativeModule perRealm(Factory factory) {
    return new Definition(factory);
  }

  /// Starts a builder for a module.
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

  /// Builds a [NativeModule]. You can use each name one time only. The exception is
  /// [#function(String, int, Function)], which can register many overloads with different numbers
  /// of arguments.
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
    /// @throws IllegalArgumentException if the name is in use, or if the value is not one of these
    ///   types
    public Builder constant(String name, Object value) {
      if (value != null
          && value != Engine.UNDEFINED
          && !(value instanceof Boolean || value instanceof String || value instanceof Number))
        throw new IllegalArgumentException("Constants must be scalar values");
      add(name, (ctx, key) -> ctx.realm.importValue(value));
      return this;
    }

    /// Adds a value that the factory makes one time for each realm, when the realm first uses the
    /// module. Use this method for objects and other values that cannot be [#constant] values.
    ///
    /// @param name the member name
    /// @param factory makes the value
    /// @return this builder
    /// @throws IllegalArgumentException if the name is in use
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

    /// Adds a native type with its name, as a constructor. Scripts can use the constructor with
    /// `instanceof`. If the type has a constructor, scripts can also use it with `new`.
    ///
    /// @param type the type
    /// @return this builder
    /// @throws IllegalArgumentException if the name of the type is in use
    public Builder type(NativeType<?> type) {
      add(type.name, (ctx, key) -> ctx.type(type).constructor);
      return this;
    }

    /// Adds a function that accepts any number of arguments.
    ///
    /// @param name the member name
    /// @param body the implementation
    /// @return this builder
    /// @throws IllegalArgumentException if the name is in use
    public Builder function(String name, Function body) {
      return register(name, -1, body);
    }

    /// Adds a function, or an overload of a function, for an exact number of arguments. If no
    /// overload accepts the number of arguments in a call, the call throws a `TypeError` into the
    /// script.
    ///
    /// @param name the member name
    /// @param arity the number of arguments that this overload accepts
    /// @param body the implementation
    /// @return this builder
    /// @throws IllegalArgumentException if `arity` is negative, if a different type of member or a
    ///   variable-argument function uses the name, or if this arity is registered already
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
      var previous = Steps.beforeCallback(ctx.realm);
      try {
        return ctx.realm.importValue(fn.call(ctx, args));
      } catch (Exception ex) {
        throw translate(ex);
      } finally {
        // Keep input wrappers alive if the callback unwraps them and later re-exports a payload.
        Reference.reachabilityFence(args);
        Steps.afterCallback(ctx.realm, previous);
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
