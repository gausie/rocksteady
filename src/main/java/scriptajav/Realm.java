package scriptajav;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.function.*;
import scriptajav.internal.runtime.RuntimeRealm;
import scriptajav.nativeapi.NativeModule;

/** A JavaScript global environment and job queue confined to their creating thread. */
public final class Realm {
  final RuntimeRealm runtime;

  public Object run(Path file) throws IOException {
    return runtime.run(file);
  }

  public long propertyCacheHits() {
    return runtime.propertyCacheHits();
  }

  public long compiledCalls() {
    return runtime.compiledCalls();
  }

  public void drainJobs() {
    runtime.drainJobs();
  }

  public Realm() {
    runtime = new RuntimeRealm();
  }

  public Realm(long budget) {
    runtime = new RuntimeRealm(budget);
  }

  public Realm(long budget, ExecutionMode execution) {
    runtime = new RuntimeRealm(budget, execution);
  }

  public void export(String name, HostFunction host) {
    runtime.export(name, host);
  }

  public void exportDouble(String name, DoubleUnaryOperator callback) {
    runtime.exportDouble(name, callback);
  }

  public Realm nativeModule(String id, NativeModule module) {
    runtime.nativeModule(id, module);
    return this;
  }

  public Realm nativeGlobal(String name, NativeModule module) {
    runtime.nativeGlobal(name, module);
    return this;
  }

  public void namespace(String name, Map<String, HostFunction> methods) {
    runtime.namespace(name, methods);
  }

  public Map<String, Object> runModule(String entry, ModuleResolver resolver) {
    return runtime.runModule(entry, resolver);
  }

  /** Link a compiled entry in a new graph. Resolve its imports with the supplied resolver. */
  public Map<String, Object> runModule(
      String entry, CompiledModule module, ModuleResolver resolver) {
    return runtime.runModule(entry, module.code, resolver);
  }

  /** Number of source loads served by this realm's automatic compilation cache. */
  public long moduleCodeHits() {
    return runtime.moduleCodeHits();
  }

  public long diskCacheHits() {
    return runtime.diskCacheHits();
  }

  public long diskCacheMisses() {
    return runtime.diskCacheMisses();
  }

  public Object run(CompiledScript script, String id, ModuleResolver resolver) {
    return runtime.run(script.code, script.dynamicImport, id, resolver);
  }

  public Object run(CompiledScript script) {
    return runtime.run(script.code);
  }

  public Object call(Object function, Object x) {
    return runtime.call(function, x);
  }

  public Object call(Object function, Object x, Object y) {
    return runtime.call(function, x, y);
  }

  public Object call(Object function, Object... args) {
    return runtime.call(function, args);
  }

  public DoubleUnaryOperator bindUnary(Object function) {
    return runtime.bindUnary(function);
  }

  public DoubleBinaryOperator bindBinary(Object function) {
    return runtime.bindBinary(function);
  }
}
