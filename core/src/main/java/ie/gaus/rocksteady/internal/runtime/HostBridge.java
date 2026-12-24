package ie.gaus.rocksteady.internal.runtime;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.runtime.Values.HTML_DDA;
import static ie.gaus.rocksteady.internal.runtime.Values.typeOf;

import ie.gaus.rocksteady.ExecutionMode;
import ie.gaus.rocksteady.internal.bytecode.CompiledBody;
import ie.gaus.rocksteady.internal.compiler.Instructions.Instruction;
import ie.gaus.rocksteady.internal.compiler.Instructions.Op;
import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.objects.PropertyAttributes;
import ie.gaus.rocksteady.internal.runtime.Functions.Builtin;
import ie.gaus.rocksteady.internal.runtime.Functions.Closure;
import ie.gaus.rocksteady.internal.runtime.Functions.NumericUnary;
import ie.gaus.rocksteady.nativeapi.NativeModule;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.DoubleBinaryOperator;
import java.util.function.DoubleUnaryOperator;

/**
 * What the host installs in a realm, Java functions and native modules, and the host's calls of
 * exports and bound functions. Calls from guest code into the host, and the conversion of the
 * values they return, stay in {@link RuntimeRealm}, on the path every such call takes.
 */
public final class HostBridge {
  private final RuntimeRealm realm;

  HostBridge(RuntimeRealm realm) {
    this.realm = realm;
  }

  private void checkCallback(HostFunction callback) {
    if (callback instanceof JsObject object && object.owner != realm)
      throw new IllegalArgumentException("Foreign callback");
  }

  private void registerCallback(HostFunction callback) {
    if (realm.exportedCallbacks == null) realm.exportedCallbacks = new IdentityHashMap<>(2);
    realm.exportedCallbacks.put(callback, Boolean.TRUE);
  }

  public void export(String name, HostFunction host) {
    checkCallback(host);
    realm.bind(name, Objects.requireNonNull(host));
    registerCallback(host);
  }

  public void numericFunction(String name, DoubleUnaryOperator callback) {
    // Compiled code calls the NumericUnary directly, bypassing the function object.
    Objects.requireNonNull(name);
    Objects.requireNonNull(callback);
    RuntimeRealm realm = this.realm;
    DoubleUnaryOperator target = callback;
    if (realm.interrupted != null)
      target =
          x -> {
            var previous = realm.beforeCallback();
            try {
              return callback.applyAsDouble(x);
            } finally {
              realm.afterCallback(previous);
            }
          };
    realm.check();
    if (realm.globals.cells.containsKey(name) || realm.globalObject.owns(name))
      throw new IllegalArgumentException("Already defined " + name);
    installGlobal(name, new Builtin(realm, name, 1, new NumericUnary(target)));
  }

  public NativeDefinition.Registry nativeBindings;

  public NativeDefinition.Registry nativeBindings() {
    realm.check();
    if (nativeBindings == null) nativeBindings = NativeDefinition.FACTORY.createRegistry(realm);
    return nativeBindings;
  }

  public Map<String, Object> nativeExports(NativeModule module) {
    return nativeBindings().exports(module);
  }

  /** Install a read-only namespace as a global without exposing any host class members. */
  public RuntimeRealm nativeGlobal(String name, NativeModule module) {
    Objects.requireNonNull(module);
    NativeDefinition.Registry registry = nativeBindings();
    Objects.requireNonNull(name);
    if (realm.globalObject.has(name)) throw new IllegalArgumentException("Already defined " + name);
    realm.bind(name, registry.global(module));
    return realm;
  }

  /** Check the complete set before publishing any binding. Inherited names may be shadowed. */
  public void installGlobals(NativeModule module) {
    var exports = nativeExports(module);
    for (var name : exports.keySet()) {
      if (realm.globals.cells.containsKey(name) || realm.globalObject.owns(name))
        throw new IllegalArgumentException("Already defined " + name);
    }
    exports.forEach(this::installGlobal);
  }

  private void installGlobal(String name, Object value) {
    var binding = new BindingCell(true, value);
    realm.globals.cells.put(name, binding);
    realm.bindingsChanged();
    realm.globalObject.putOwn(name, binding);
    realm.globalObject.setAttributes(name, PropertyAttributes.FIXED);
  }

  public void namespaceWithAgent(String name, Map<String, HostFunction> methods, JsObject agent) {
    Map<String, Object> entries = new HashMap<>(methods);
    if (agent != null) entries.put("agent", agent);
    entries.put("IsHTMLDDA", new Builtin(realm, "", 0, HTML_DDA));
    entries.put("AbstractModuleSource", realm.sourceConstructor());
    // Test262 installs its host namespace as a writable global var.
    BindingCell cell = new BindingCell(false, new HostNamespace(Map.copyOf(entries)));
    cell.variable = true;
    if (realm.globals.cells.putIfAbsent(name, cell) != null)
      throw new IllegalArgumentException(name);
    realm.bindingsChanged();
    realm.globalObject.properties.put(name, cell);
  }

  public Object callExport(Object exports, String name, Object[] arguments) {
    return realm.boundary(
        () -> {
          var object = realm.requireObject(realm.importValue(exports));
          boolean member = object.owns(name);
          boolean direct = !member && name.equals("default") && typeOf(object).equals("function");
          Object target = member ? realm.read(object, name) : direct ? object : UNDEFINED;
          return invokeExport(target, direct ? UNDEFINED : object, name, arguments);
        });
  }

  public Object invokeExport(Object target, Object receiver, String name, Object[] arguments) {
    if (!typeOf(target).equals("function"))
      throw new GuestException("TypeError", "Expected callable export " + name);
    Object[] args = new Object[arguments.length];
    for (int i = 0; i < args.length; i++) args[i] = realm.importValue(arguments[i]);
    if (target instanceof HostFunction host && !(target instanceof JsObject))
      return realm.invokeHost(host, args);
    return realm.invokeCallback(target, receiver, args);
  }

  // The operators capture the realm itself, as they did when they lived there, so a call loads
  // nothing more.
  public DoubleUnaryOperator bindUnary(Object function) {
    Closure c = bound(function, 1);
    CompiledBody body = realm.methods(c.code);
    RuntimeRealm realm = this.realm;
    return x -> realm.hostNumber(c, body, 1, x, 0);
  }

  public DoubleBinaryOperator bindBinary(Object function) {
    Closure c = bound(function, 2);
    CompiledBody body = realm.methods(c.code);
    RuntimeRealm realm = this.realm;
    return (x, y) -> realm.hostNumber(c, body, 2, x, y);
  }

  // A bound function takes numbers, so it is specialized for them at once, as eager mode would on
  // its first call.
  private Closure bound(Object function, int arity) {
    realm.check();
    Closure c = realm.localClosure(function);
    if (c == null) throw new GuestException("TypeError", "Expected local function");
    Instruction first = c.code.instructions().getFirst();
    if (realm.execution() == ExecutionMode.BASELINE || first.op() != Op.LOCALS) return c;
    Object[] regs = new Object[c.code.registers()];
    for (int k = 0; k < Math.min(arity, c.code.params().size()); k++) regs[first.left() + k] = 0d;
    realm.methods(c.code).optimized(c.code, regs, true);
    return c;
  }
}
