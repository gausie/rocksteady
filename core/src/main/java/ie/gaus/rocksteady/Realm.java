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

/// A JavaScript global environment: its global object, built-ins, loaded modules and promise job
/// queue.
///
/// {@snippet :
/// var realm = new Realm();
/// realm.export("log", args -> {
///   System.out.println(Engine.display(args[0]));
///   return Engine.UNDEFINED;
/// });
/// Object next = realm.run(Engine.compile("let n = 40; () => ++n"));
/// realm.call(next); // 41.0
/// }
///
/// ## Threads
///
/// A realm belongs to the thread that created it. Every method throws [IllegalStateException] when
/// called from another thread. To run scripts concurrently, create one realm per thread;
/// [CompiledScript], [CompiledModule], [ModuleCache] and native definitions can be shared.
///
/// ## Values
///
/// Values cross between Java and JavaScript in the representation described in the [package
/// documentation][ie.gaus.rocksteady]. Objects and functions returned by a realm are handles: pass
/// them back only to the same realm, for example to [#call(Object, Object...)].
///
/// ## Limits and errors
///
/// Each outer call into the realm, such as [#run(CompiledScript)] or [#call(Object, Object...)],
/// may execute a limited number of steps, one million by default; nested calls share it. Running
/// out throws a [JsException] of kind `Cancelled`. Errors thrown by the script, including syntax
/// errors in dynamically compiled code, surface as [JsException]. After a `Cancelled` or `Aborted`
/// exception, discard the realm.
///
/// The step limit does not bound memory, compilation time or blocking Java callbacks. Only run
/// trusted code; for hard resource limits, run scripts in a separate process.
///
/// ## Promises
///
/// Promise reactions are queued, not run immediately. Call [#drainJobs()] or [#await(Object)] at
/// the points where your host is ready for them to run.
public final class Realm {
  final RuntimeRealm runtime;

  /// Configures a [Realm]. Create one with [Engine#realm()].
  ///
  /// {@snippet :
  /// var stop = new java.util.concurrent.atomic.AtomicBoolean();
  /// var realm = Engine.realm()
  ///     .budget(5_000_000, 10_000)
  ///     .interruptWhen(stop::get)
  ///     .captureStack()
  ///     .build();
  /// }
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

    /// Sets the number of steps each outer call may run. Running out stops execution at once,
    /// without running `finally` blocks, and throws a [JsException] of kind `Cancelled`.
    ///
    /// @param steps the step limit, one million by default
    /// @return this builder
    public Builder budget(long steps) {
      return budget(steps, 0);
    }

    /// Sets the step limit and reserves part of it for `finally` blocks.
    ///
    /// Once ordinary execution has used `steps - cleanupSteps`, the engine starts a cancellation
    /// that `catch` clauses and rejection handlers cannot intercept. Synchronous `finally` blocks
    /// still run, sharing the reserve. When they finish, or the reserve runs out, the call throws a
    /// [JsException] of kind `Cancelled`.
    ///
    /// The reserve also limits cleanup after a stop requested by [#interruptWhen] or a native
    /// abort. With no reserve, cleanup after such a stop can use whatever budget remains.
    ///
    /// @param steps the step limit
    /// @param cleanupSteps the steps reserved for cleanup, at least 0 and less than `steps`
    /// @return this builder
    public Builder budget(long steps, long cleanupSteps) {
      budget = steps;
      this.cleanupSteps = cleanupSteps;
      return this;
    }

    /// Sets when functions are specialized into numeric JVM code.
    ///
    /// @param mode the execution mode, [ExecutionMode#TIERED] by default
    /// @return this builder
    public Builder execution(ExecutionMode mode) {
      execution = Objects.requireNonNull(mode);
      return this;
    }

    /// Sets the resolver for imports, [Realm#run(String)] and CommonJS `require`. Without one,
    /// every module load fails with a [JsException] of kind `ResolutionError`.
    ///
    /// @param resolver the module resolver
    /// @return this builder
    public Builder modules(ModuleResolver resolver) {
      modules = Objects.requireNonNull(resolver);
      return this;
    }

    /// Shares compiled module code with other realms using the same cache. Each load still reads
    /// the source and checks access.
    ///
    /// @param cache the shared cache
    /// @return this builder
    public Builder moduleCache(ModuleCache cache) {
      moduleCache = Objects.requireNonNull(cache);
      return this;
    }

    /// Keeps loaded modules between calls to [Realm#run(String)], so a module imported by two
    /// entries is evaluated once. Without this, each call loads a fresh module graph. Applies only
    /// to the resolver set with [#modules]. [Realm#clearModules()] starts over.
    ///
    /// @return this builder
    public Builder reuseModules() {
      reuseModules = true;
      return this;
    }

    /// Lets the host stop a running script, for example from a Stop button.
    ///
    /// The realm checks the condition on its own thread: at the first step, every few thousand
    /// steps after that, and when entering or leaving Java callbacks. Once it returns `true`, the
    /// script is aborted. `catch` clauses and rejection handlers cannot intercept the abort, but
    /// synchronous `finally` blocks run, and the call then throws a [JsException] of kind
    /// `Aborted`. Polling pauses while those blocks run.
    ///
    /// Keep the check cheap, and do not call into the realm from it.
    ///
    /// @param interrupted returns `true` once the script should stop
    /// @return this builder
    public Builder interruptWhen(BooleanSupplier interrupted) {
      this.interrupted = Objects.requireNonNull(interrupted);
      return this;
    }

    /// Records JavaScript call stacks, so that [JsException#frames()] and the native context's
    /// stack trace methods return source locations. Up to 32 frames are kept.
    ///
    /// @return this builder
    public Builder captureStack() {
      captureStack = true;
      return this;
    }

    /// Enables CommonJS: [Realm#requireMain], [Realm#loadCommonJS] and `require` inside loaded
    /// files. Modules are wrapped as strict functions and cached per realm. Resolution uses the
    /// resolver set with [#modules].
    ///
    /// @return this builder
    public Builder commonJS() {
      commonJS = true;
      return this;
    }

    /// Reports promises that are rejected with no handler attached by the end of a job checkpoint,
    /// such as [Realm#drainJobs()]. Off by default.
    ///
    /// @param handler receives each rejection reason, on the realm's thread
    /// @return this builder
    public Builder onUnhandledRejection(Consumer<Object> handler) {
      unhandledRejection = Objects.requireNonNull(handler);
      return this;
    }

    /// Creates the realm. It belongs to the calling thread.
    ///
    /// @return a new realm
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

  /// Loads and evaluates an ES module through the resolver set with [Builder#modules].
  ///
  /// Evaluation, including any top-level `await`, completes before this returns.
  ///
  /// @param entry the module ID to resolve
  /// @return the module's exports, by name, as they were when evaluation finished
  /// @throws JsException if resolution, linking or evaluation fails
  public Map<String, Object> run(String entry) {
    return runtime.runModule(entry, runtime.modules());
  }

  /// Forgets modules kept by [Builder#reuseModules()] and the CommonJS `require` cache, so the next
  /// load evaluates every module again. Objects already handed out are unaffected.
  public void clearModules() {
    runtime.clearModules();
  }

  private CommonJS commonJS() {
    runtime.check();
    if (runtime.commonJS == null) throw new IllegalStateException("CommonJS is disabled");
    return runtime.commonJS;
  }

  /// Loads a CommonJS module as the main module, like `node entry`.
  ///
  /// @param entry the module ID to resolve
  /// @return the value of `module.exports`
  /// @throws IllegalStateException if CommonJS was not enabled with [Builder#commonJS()]
  /// @throws JsException if resolution or evaluation fails
  public Object requireMain(String entry) {
    var loader = commonJS();
    return runtime.boundary(() -> loader.main(entry));
  }

  /// Loads a CommonJS module as the main module and describes the result.
  ///
  /// @param entry the module ID to resolve
  /// @return the resolved ID, exports and top-level declarations
  /// @throws IllegalStateException if CommonJS was not enabled with [Builder#commonJS()]
  /// @throws JsException if resolution or evaluation fails
  public CommonJSModule loadCommonJS(String entry) {
    var loader = commonJS();
    return runtime.boundary(() -> loader.load(entry));
  }

  /// Finds the function a CommonJS module offers as its entry point, the way bundlers lay it out.
  ///
  /// The first match wins: a `default` export when the exports are marked `__esModule`, then the
  /// export called `name`, then `module.exports` itself if it is a function. The lookup happens
  /// once, here. Use [#callExport] when you need exactly the export called `name`.
  ///
  /// @param module a module loaded by this realm
  /// @param name the export to look for
  /// @return the entry point, which may be absent
  public EntryPoint entryPoint(CommonJSModule module, String name) {
    Objects.requireNonNull(name);
    return runtime.boundary(() -> new EntryPoint(runtime.importValue(module.exports()), name));
  }

  /// A function found by [#entryPoint], together with the object it is called on. It belongs to the
  /// realm that created it.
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

    /// Tells whether an export matched, even if its value is `null` or `undefined`.
    ///
    /// @return `true` if an export was found
    public boolean isPresent() {
      return present;
    }

    /// Tells whether the export is a function.
    ///
    /// @return `true` if [#call] can succeed
    public boolean isCallable() {
      return Values.typeOf(target).equals("function");
    }

    /// Calls the entry point. `this` is `module.exports`, or `undefined` when `module.exports` is
    /// itself the function.
    ///
    /// @param args the arguments
    /// @return the result, which may be a promise; see [Realm#await]
    /// @throws JsException of kind `TypeError` if the entry point is not a function, or any error
    ///   the function throws
    public Object call(Object... args) {
      return runtime.boundary(() -> runtime.invokeExport(target, receiver, name, args));
    }
  }

  /// Calls one exported function.
  ///
  /// @param exports the map returned by [#run(String)] or [#runModule], or a CommonJS exports
  ///   object
  /// @param name the export name
  /// @param args the arguments
  /// @return the result, which may be a promise; see [#await]
  /// @throws JsException of kind `TypeError` if the export is missing or not a function, or any
  ///   error the function throws
  public Object callExport(Object exports, String name, Object... args) {
    Objects.requireNonNull(name);
    if (exports instanceof Map<?, ?> values) {
      // A host-provided map can run Java code in get().
      runtime.check();
      return runtime.call(values.get(name), args);
    }
    return runtime.callExport(exports, name, args);
  }

  /// Runs a JavaScript or TypeScript file.
  ///
  /// Files ending in `.ts`, `.cts` or `.mts` are TypeScript. Files ending in `.mjs` or `.mts`, and
  /// files containing `import` or `export` declarations, run as ES modules; others run as scripts.
  /// Relative imports resolve to files under the entry file's directory, and must include the file
  /// extension. Compiled code is cached on disk; see the project README.
  ///
  /// @param file the file to run
  /// @return the script's completion value, or [Engine#UNDEFINED] for a module
  /// @throws IOException if the file cannot be read
  /// @throws JsException if compilation or evaluation fails
  public Object run(Path file) throws IOException {
    return runtime.run(file);
  }

  /// Counts property reads served by the engine's inline caches. For diagnostics only.
  ///
  /// @return the number of hits since the realm was created
  public long propertyCacheHits() {
    return runtime.propertyCacheHits();
  }

  /// Counts calls that ran specialized numeric code. For diagnostics only.
  ///
  /// @return the number of specialized calls since the realm was created
  /// @see ExecutionMode
  public long compiledCalls() {
    return runtime.compiledCalls();
  }

  /// Runs queued promise reactions until none are left. Also runs `FinalizationRegistry` callbacks
  /// for collected objects and settles due `Atomics.waitAsync` calls. It does not wait for anything
  /// that is not already due.
  ///
  /// @throws IllegalStateException if called from inside a running script, such as from a callback
  /// @throws JsException if a reaction is cancelled or aborted
  public void drainJobs() {
    runtime.drainJobs();
  }

  /// Runs queued jobs like [#drainJobs()], then unwraps `result` if it is a promise.
  ///
  /// Use this after calling a function that may be `async`. Results that are not promises are
  /// returned unchanged; `then` methods on other objects are not called.
  ///
  /// @param result a value returned by this realm
  /// @return the promise's value, or `result` itself if it is not a promise
  /// @throws JsException carrying the rejection reason as [JsException#thrownValue()] if the
  ///   promise was rejected, or of kind `PendingPromise` if it is still pending. A pending promise
  ///   can be awaited again later.
  public Object await(Object result) {
    return runtime.await(result);
  }

  /// Creates a realm with the default settings: a budget of one million steps,
  /// [ExecutionMode#TIERED], and no module resolver. It belongs to the calling thread. Use
  /// [Engine#realm()] for other settings.
  public Realm() {
    runtime = new RuntimeRealm();
  }

  /// Creates a realm with a step budget and otherwise default settings.
  ///
  /// @param budget the step limit for each outer call
  /// @see Builder#budget(long)
  public Realm(long budget) {
    runtime = new RuntimeRealm(budget);
  }

  /// Creates a realm with a step budget and execution mode and otherwise default settings.
  ///
  /// @param budget the step limit for each outer call
  /// @param execution when to specialize numeric functions
  public Realm(long budget, ExecutionMode execution) {
    runtime = new RuntimeRealm(budget, execution);
  }

  /// Defines a global function implemented in Java.
  ///
  /// @param name the global name
  /// @param host the implementation
  /// @throws IllegalArgumentException if the global is already defined
  public void export(String name, HostFunction host) {
    runtime.export(name, host);
  }

  /// Defines a global numeric function implemented in Java. The argument is converted to a number.
  /// Specialized numeric code can call it without boxing; see [ExecutionMode].
  ///
  /// @param name the global name
  /// @param callback the implementation
  /// @throws IllegalArgumentException if the global is already defined
  public void exportDouble(String name, DoubleUnaryOperator callback) {
    runtime.exportDouble(name, callback);
  }

  /// Returns the realm's native context, for creating and inspecting JavaScript values from Java.
  /// It is the same context native callbacks receive.
  ///
  /// @return the realm's native context
  public NativeContext nativeContext() {
    return runtime.nativeBindings().context();
  }

  /// Defines each member of a native module as a read-only global. If the same module is also
  /// registered for imports, both give the same values.
  ///
  /// @param module the native module
  /// @return this realm
  /// @throws IllegalArgumentException if any member's name is already a global; then none are
  ///   defined
  public Realm nativeGlobals(NativeModule module) {
    runtime.installGlobals(Objects.requireNonNull(module));
    return this;
  }

  /// Makes a native module importable as `id`. Native modules take precedence over the resolver, so
  /// `import ... from 'id'` and `require('id')` load this module.
  ///
  /// @param id the exact module ID
  /// @param module the native module
  /// @return this realm
  public Realm nativeModule(String id, NativeModule module) {
    runtime.nativeModule(id, module);
    return this;
  }

  /// Defines a global object whose properties are the members of a native module.
  ///
  /// @param name the global name
  /// @param module the native module
  /// @return this realm
  /// @throws IllegalArgumentException if the global is already defined
  public Realm nativeGlobal(String name, NativeModule module) {
    runtime.nativeGlobal(name, module);
    return this;
  }

  /// Defines a global object with methods implemented in Java.
  ///
  /// @param name the global name
  /// @param methods the methods, by name
  /// @throws IllegalArgumentException if the global is already defined
  public void namespace(String name, Map<String, HostFunction> methods) {
    runtime.namespace(name, methods);
  }

  /// Loads and evaluates an ES module in a new module graph, resolving it and its imports with
  /// `resolver`.
  ///
  /// {@snippet :
  /// var exports = realm.runModule("main", id -> switch (id) {
  ///   case "main" -> "import {rate} from 'tax'; export const total = 100 * rate;";
  ///   case "tax" -> "export const rate = 1.08;";
  ///   default -> null;
  /// });
  /// }
  ///
  /// @param entry the module ID to resolve
  /// @param resolver resolves the entry and its imports
  /// @return the module's exports, by name, as they were when evaluation finished
  /// @throws JsException if resolution, linking or evaluation fails
  public Map<String, Object> runModule(String entry, ModuleResolver resolver) {
    return runtime.runModule(entry, resolver);
  }

  /// Links and evaluates an already compiled module in a new module graph.
  ///
  /// @param entry the ID to give the module, used for relative imports and stack traces
  /// @param module the compiled module
  /// @param resolver resolves its imports
  /// @return the module's exports, by name, as they were when evaluation finished
  /// @throws JsException if resolution, linking or evaluation fails
  public Map<String, Object> runModule(
      String entry, CompiledModule module, ModuleResolver resolver) {
    return runtime.runModule(entry, module.code, resolver);
  }

  /// Counts module loads that reused compiled code instead of compiling. For diagnostics only.
  ///
  /// @return the number of reused compilations since the realm was created
  public long moduleCodeHits() {
    return runtime.moduleCodeHits();
  }

  /// Counts generated classes [#run(Path)] loaded from the disk cache. For diagnostics only.
  ///
  /// @return the number of disk cache hits since the realm was created
  public long diskCacheHits() {
    return runtime.diskCacheHits();
  }

  /// Counts generated classes [#run(Path)] had to generate because they were not in the disk cache.
  /// For diagnostics only.
  ///
  /// @return the number of disk cache misses since the realm was created
  public long diskCacheMisses() {
    return runtime.diskCacheMisses();
  }

  /// Runs a compiled script with an ID and a resolver for its dynamic `import()` calls.
  ///
  /// @param script the compiled script
  /// @param id the script's ID, used in stack traces and as the base for relative imports
  /// @param resolver resolves dynamic imports
  /// @return the script's completion value
  /// @throws JsException if the script throws
  public Object run(CompiledScript script, String id, ModuleResolver resolver) {
    return runtime.run(script.code, script.dynamicImport, id, resolver);
  }

  /// Compiles and runs one command, as in a REPL.
  ///
  /// Top-level `var`, `let`, `const`, `class` and `function` declarations stay local to this
  /// command, so one command cannot shadow globals for the next. Assignments to properties of
  /// `globalThis` persist. Use [#run(CompiledScript)] to declare globals.
  ///
  /// @param source the command text
  /// @param id the command's ID, used in stack traces and as the base for dynamic imports
  /// @return the command's completion value
  /// @throws JsException if compilation or evaluation fails
  public Object evaluate(String source, String id) {
    return runtime.evaluateCommand(Objects.requireNonNull(source), Objects.requireNonNull(id));
  }

  /// Runs a compiled script. Its top-level declarations become globals of this realm.
  ///
  /// @param script the compiled script
  /// @return the script's completion value: the value of its last expression statement
  /// @throws JsException if the script throws
  public Object run(CompiledScript script) {
    if (runtime.configuredModules != null)
      return run(script, "<script>", runtime.configuredModules);
    return runtime.run(script.code);
  }

  /// Calls a function with one argument. Equivalent to [#call(Object, Object...)], without
  /// allocating an array.
  ///
  /// @param function a function from this realm
  /// @param x the argument
  /// @return the result
  /// @throws JsException of kind `TypeError` if `function` is not callable, or any error it throws
  public Object call(Object function, Object x) {
    return runtime.call(function, x);
  }

  /// Calls a function with two arguments. Equivalent to [#call(Object, Object...)], without
  /// allocating an array.
  ///
  /// @param function a function from this realm
  /// @param x the first argument
  /// @param y the second argument
  /// @return the result
  /// @throws JsException of kind `TypeError` if `function` is not callable, or any error it throws
  public Object call(Object function, Object x, Object y) {
    return runtime.call(function, x, y);
  }

  /// Calls a function with `this` set to `undefined`.
  ///
  /// @param function a function from this realm
  /// @param args the arguments, in the representation described in the [package
  ///   documentation][ie.gaus.rocksteady]
  /// @return the result, which may be a promise; see [#await]
  /// @throws JsException of kind `TypeError` if `function` is not callable, or any error it throws
  public Object call(Object function, Object... args) {
    return runtime.call(function, args);
  }

  /// Wraps a one-argument JavaScript function as a Java [DoubleUnaryOperator]. The argument is
  /// passed as a number and the result converted to one. The function is specialized at once if it
  /// is eligible; see [ExecutionMode]. Use the operator only on this realm's thread.
  ///
  /// @param function a function from this realm
  /// @return an operator that calls the function
  public DoubleUnaryOperator bindUnary(Object function) {
    return runtime.bindUnary(function);
  }

  /// Wraps a two-argument JavaScript function as a Java [DoubleBinaryOperator]. See [#bindUnary].
  ///
  /// @param function a function from this realm
  /// @return an operator that calls the function
  public DoubleBinaryOperator bindBinary(Object function) {
    return runtime.bindBinary(function);
  }
}
