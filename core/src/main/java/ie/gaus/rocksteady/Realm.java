package ie.gaus.rocksteady;

import ie.gaus.rocksteady.internal.modules.CommonJS;
import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import ie.gaus.rocksteady.internal.runtime.Values;
import ie.gaus.rocksteady.nativeapi.NativeContext;
import ie.gaus.rocksteady.nativeapi.NativeModule;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;
import java.util.function.*;

/** A JavaScript global environment and job queue confined to their creating thread. */
public final class Realm {
  final RuntimeRealm runtime;

  public static final class Builder {
    private long budget = RuntimeRealm.DEFAULT_BUDGET;
    private long cleanupSteps;
    private ExecutionMode execution = ExecutionMode.TIERED;
    private ModuleResolver modules;
    private ModuleCache moduleCache;
    private boolean reuseModules;
    private boolean commonJS;
    private boolean captureStack;
    private BooleanSupplier interrupted;
    private Consumer<Object> unhandledRejection;

    Builder() {}

    /** Set the hard step limit per outer call. Exhaustion stops execution immediately. */
    public Builder budget(long steps) {
      return budget(steps, 0);
    }

    /**
     * Reserve part of the hard limit for synchronous finally blocks. Once ordinary execution spends
     * {@code steps - cleanupSteps}, an uncatchable cancellation starts. All cleanup shares the
     * reserve, including nested calls. A positive reserve also caps cleanup after an early host
     * abort or a stop requested by {@link #interruptWhen}. Exhausting it stops execution
     * immediately. The reserve must be nonnegative and smaller than the limit. Zero disables
     * cleanup on exhaustion and lets host stops use the remaining budget.
     */
    public Builder budget(long steps, long cleanupSteps) {
      budget = steps;
      this.cleanupSteps = cleanupSteps;
      return this;
    }

    public Builder execution(ExecutionMode mode) {
      execution = Objects.requireNonNull(mode);
      return this;
    }

    public Builder modules(ModuleResolver resolver) {
      modules = Objects.requireNonNull(resolver);
      return this;
    }

    /**
     * Reuse compiled module code across realms. Each new load still checks access and reads source.
     */
    public Builder moduleCache(ModuleCache cache) {
      moduleCache = Objects.requireNonNull(cache);
      return this;
    }

    /** Retain linked instances across loads through this realm's configured resolver. */
    public Builder reuseModules() {
      reuseModules = true;
      return this;
    }

    /**
     * Poll a host stop condition on the realm thread at the first step, periodically thereafter,
     * and when entering and leaving host functions and native type callbacks. A true result starts
     * an uncatchable abort. Polling stops during synchronous cleanup. Keep the predicate fast and
     * do not run guest code from it.
     */
    public Builder interruptWhen(BooleanSupplier interrupted) {
      this.interrupted = Objects.requireNonNull(interrupted);
      return this;
    }

    /** Record up to 32 synchronous guest frames for exceptions, Error values and native calls. */
    public Builder captureStack() {
      captureStack = true;
      return this;
    }

    /** Enable strict CommonJS wrappers and a realm-local require cache. */
    public Builder commonJS() {
      commonJS = true;
      return this;
    }

    /**
     * Receive the guest reason for each rejection still unhandled at the end of a job checkpoint.
     * Reporting is disabled by default. Handlers run on the realm thread.
     */
    public Builder onUnhandledRejection(Consumer<Object> handler) {
      unhandledRejection = Objects.requireNonNull(handler);
      return this;
    }

    public Realm build() {
      return new Realm(this);
    }
  }

  private Realm(Builder builder) {
    runtime =
        new RuntimeRealm(
            builder.budget,
            builder.cleanupSteps,
            builder.execution,
            builder.modules,
            builder.reuseModules);
    if (builder.moduleCache != null) runtime.shareModuleCode(builder.moduleCache.store);
    if (builder.commonJS) runtime.enableCommonJS();
    runtime.unhandledRejection = builder.unhandledRejection;
    if (builder.captureStack) runtime.enableStack();
    runtime.interrupted = builder.interrupted;
  }

  /** Resolve an ES module entry with the configured resolver and return its exports. */
  public Map<String, Object> run(String entry) {
    return runtime.runModule(entry, runtime.modules());
  }

  /** Start a new graph on the next load. Existing handles retain their original graph. */
  public void clearModules() {
    runtime.clearModules();
  }

  private CommonJS commonJS() {
    runtime.check();
    if (runtime.commonJS == null) throw new IllegalStateException("CommonJS is disabled");
    return runtime.commonJS;
  }

  /** Load a CommonJS entry and return its current module.exports value. */
  public Object requireMain(String entry) {
    var loader = commonJS();
    return runtime.boundary(() -> loader.main(entry));
  }

  /** Load the same entry as requireMain, including its canonical id and declared names. */
  public CommonJSModule loadCommonJS(String entry) {
    var loader = commonJS();
    return runtime.boundary(() -> loader.load(entry));
  }

  /**
   * Resolve a conventional CommonJS entry once. A transpiled default marked with __esModule=true
   * takes precedence, then the named member, then a directly exported function. Use callExport
   * instead when the exact export name is required.
   */
  public EntryPoint entryPoint(CommonJSModule module, String name) {
    Objects.requireNonNull(name);
    return runtime.boundary(() -> new EntryPoint(runtime.importValue(module.exports()), name));
  }

  /** A snapshot of an entry and its receiver. Keep it only as long as its realm. */
  public final class EntryPoint {
    private final Object receiver, target;
    private final String name;
    private final boolean present;

    private EntryPoint(Object exports, String fallback) {
      if (exports instanceof JsObject object) {
        boolean marked =
            object.has("default") && Boolean.TRUE.equals(runtime.read(object, "__esModule"));
        if (marked || object.has(fallback)) {
          name = marked ? "default" : fallback;
          receiver = object;
          target = runtime.read(object, name);
          present = true;
          return;
        }
      }
      name = fallback;
      receiver = Engine.UNDEFINED;
      target = exports;
      present = isCallable();
    }

    /** True even for an explicit null or undefined export. */
    public boolean isPresent() {
      return present;
    }

    public boolean isCallable() {
      return Values.typeOf(target).equals("function");
    }

    /** Invoke the captured function, or throw a guest TypeError if the entry is not callable. */
    public Object call(Object... args) {
      return runtime.boundary(() -> runtime.invokeExport(target, receiver, name, args));
    }
  }

  /** Invoke a named export from a module result or a CommonJS exports object. */
  public Object callExport(Object exports, String name, Object... args) {
    Objects.requireNonNull(name);
    if (exports instanceof Map<?, ?> values) {
      // A host-provided map can run Java code in get().
      runtime.check();
      return runtime.call(values.get(name), args);
    }
    return runtime.callExport(exports, name, args);
  }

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

  /**
   * Complete one job checkpoint and unwrap a returned guest Promise, or return an ordinary result.
   * Does not wait for external events or call a user-defined then method on non-promises. A
   * rejection throws a JsException with the guest reason. A still-pending promise throws a
   * PendingPromise exception and may be awaited again later.
   */
  public Object await(Object result) {
    return runtime.await(result);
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

  /** The same realm-local value operations available to native callbacks. */
  public NativeContext nativeContext() {
    return runtime.nativeBindings().context();
  }

  /** Expose each member directly, sharing its identity with imports of the same module. */
  public Realm nativeGlobals(NativeModule module) {
    runtime.installGlobals(Objects.requireNonNull(module));
    return this;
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

  /**
   * Evaluate a strict command in its own declaration scope, sharing this realm's global object. The
   * source ID names it in guest traces and is the base for dynamic imports.
   */
  public Object evaluate(String source, String id) {
    return runtime.evaluateCommand(Objects.requireNonNull(source), Objects.requireNonNull(id));
  }

  public Object run(CompiledScript script) {
    if (runtime.configuredModules != null)
      return run(script, "<script>", runtime.configuredModules);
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
