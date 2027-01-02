package ie.gaus.rocksteady;

import static ie.gaus.rocksteady.internal.runtime.Values.flat;

import ie.gaus.rocksteady.internal.diagnostics.RealmProbe;
import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.runtime.Limits;
import ie.gaus.rocksteady.internal.runtime.RealmAccess;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import ie.gaus.rocksteady.internal.runtime.Values;
import ie.gaus.rocksteady.nativeapi.NativeContext;
import ie.gaus.rocksteady.nativeapi.NativeModule;
import java.util.Map;
import java.util.Objects;
import java.util.function.*;

/// A JavaScript global environment. It holds the global object, the built-ins, the loaded modules
/// and the promise job queue.
///
/// {@snippet :
/// var realm = new Realm();
/// realm.function("log", (context, args) -> {
///   System.out.println(Engine.display(args.get(0)));
///   return Engine.UNDEFINED;
/// });
/// Object next = realm.run(Engine.compile("let n = 40; () => ++n"));
/// realm.call(next); // 41.0
/// }
///
/// ## Threads
///
/// A realm belongs to the thread that created it. If you call a method from a different thread, the
/// method throws [IllegalStateException]. To run scripts at the same time, create one realm for
/// each thread. Different threads can share [CompiledScript], [CompiledModule], [ModuleCache] and
/// native definitions.
///
/// ## Values
///
/// Values go between Java and JavaScript in the representation that the [package
/// documentation][ie.gaus.rocksteady] gives. The objects and functions that a realm returns are
/// handles. Give a handle back only to the same realm, for example to [#call(Object, Object...)].
///
/// ## Limits and errors
///
/// The host can limit the number of steps that each outer call into the realm can execute. Examples
/// of outer calls are [#run(CompiledScript)] and [#call(Object, Object...)]. By default, there is
/// no step budget. Nested calls share the steps of the outer call. When the script uses all the
/// steps, the realm throws a [JsException] of kind `CANCELLED`. The [StepCounting] level tells what
/// one step is. The default level, [StepCounting#COARSE], counts loop iterations and calls of
/// JavaScript functions.
///
/// Errors that the script throws come to the host as [JsException]. This includes syntax errors in
/// code that the script compiles while it runs. If [JsException#terminated()] is `true`, discard
/// the realm.
///
/// At each step counting level, the realm counts steps the same way in each [ExecutionMode]. Thus,
/// if a script uses all its steps, it stops at the same point in each mode.
///
/// If you interrupt the thread of the realm, the script also stops. The realm throws a
/// [JsException] of kind `CANCELLED` and does not run `finally` blocks. The thread stays in the
/// interrupted state. At the [StepCounting#COARSE] level, the realm finds the interrupt within
/// 8,192 steps. At the [StepCounting#EXACT] level, the realm finds the interrupt at the next
/// function call or loop iteration, or before. In compiled code, this can be some instructions
/// after the interrupt. To stop a script and let its `finally` blocks run, use
/// [Builder#interruptWhen].
///
/// The step budget does not limit memory, compilation time or Java callbacks that block. Run only
/// trusted code. For hard resource limits, run scripts in a different process.
///
/// ## Promises
///
/// The realm puts promise reactions in a queue and does not run them immediately. Call
/// [#drainJobs()] or [#await(Object)] at the points where your host is ready to run them.
public final class Realm {
  final RuntimeRealm runtime;
  // The records of the diagnostic mode. They stay after the stop, for the final report.
  private final RealmProbe probe;

  static {
    RealmAccess.install(realm -> realm.runtime);
  }

  /// Starts the configuration of a realm. The realm belongs to the thread that calls
  /// [Builder#build].
  ///
  /// @return a builder with the default settings of [#Realm()]
  public static Builder builder() {
    return new Builder();
  }

  /// Configures a [Realm]. To get a builder, call [Realm#builder()].
  ///
  /// {@snippet :
  /// var stop = new java.util.concurrent.atomic.AtomicBoolean();
  /// var realm = Realm.builder()
  ///     .stepCounting(StepCounting.EXACT)
  ///     .budget(5_000_000, 10_000)
  ///     .interruptWhen(stop::get)
  ///     .captureStack()
  ///     .build();
  /// }
  public static final class Builder {
    private long budget = Limits.DEFAULT_BUDGET;
    private long cleanupSteps;
    private ExecutionMode execution = ExecutionMode.TIERED;
    private StepCounting stepCounting = StepCounting.COARSE;
    private ModuleResolver modules;
    private ModuleCache moduleCache;
    private boolean reuseModules;
    private boolean commonJS;
    private boolean forceStrict;
    private boolean captureStack;
    private BooleanSupplier interrupted;
    private Consumer<Object> unhandledRejection;
    private Diagnostics diagnostics;

    private Builder() {}

    /// Sets the number of steps that each outer call can execute. When a call uses all the steps,
    /// execution stops immediately. The realm does not run `finally` blocks and throws a
    /// [JsException] of kind `CANCELLED`.
    ///
    /// @param steps the step budget. By default, there is no budget.
    /// @return this builder
    public Builder budget(long steps) {
      return budget(steps, 0);
    }

    /// Sets the step budget and keeps a part of it for `finally` blocks.
    ///
    /// When ordinary execution has used `steps - cleanupSteps` steps, the engine starts a
    /// cancellation. `catch` clauses and rejection handlers cannot stop this cancellation.
    /// Synchronous `finally` blocks continue to run, and they share the reserve. When these blocks
    /// are complete, or when they use all the reserve, the call throws a [JsException] of kind
    /// `CANCELLED`.
    ///
    /// The reserve also limits cleanup after a native abort, or after a stop that [#interruptWhen]
    /// requests. If there is no reserve, cleanup after such a stop can use all the remaining steps.
    ///
    /// @param steps the step budget
    /// @param cleanupSteps the steps that the realm keeps for cleanup. This value must be 0 or
    ///   more, and less than `steps`.
    /// @return this builder
    public Builder budget(long steps, long cleanupSteps) {
      budget = steps;
      this.cleanupSteps = cleanupSteps;
      return this;
    }

    /// Sets what the realm counts as one step of the step budget.
    ///
    /// @param level the step counting level. The default is [StepCounting#COARSE].
    /// @return this builder
    public Builder stepCounting(StepCounting level) {
      stepCounting = Objects.requireNonNull(level);
      return this;
    }

    /// Sets when the engine compiles and specializes functions.
    ///
    /// @param mode the execution mode. The default is [ExecutionMode#TIERED].
    /// @return this builder
    public Builder execution(ExecutionMode mode) {
      execution = Objects.requireNonNull(mode);
      return this;
    }

    /// Sets the resolver for imports, for [Realm#runModule(String)] and for CommonJS `require`. If
    /// there is no resolver, each module load fails with a [JsException] of kind `RESOLUTION`. To
    /// let scripts import a [NativeModule], add it to the resolver with
    /// [ModuleResolver.Builder#nativeModule(String, NativeModule)].
    ///
    /// @param resolver the module resolver
    /// @return this builder
    public Builder modules(ModuleResolver resolver) {
      modules = Objects.requireNonNull(resolver);
      return this;
    }

    /// Shares compiled module code with other realms that use the same cache. Each load continues
    /// to read the source and to check access.
    ///
    /// @param cache the shared cache
    /// @return this builder
    public Builder moduleCache(ModuleCache cache) {
      moduleCache = Objects.requireNonNull(cache);
      return this;
    }

    /// Keeps loaded modules between calls to [Realm#runModule(String)]. Thus, if two entry modules
    /// import the same module, the realm evaluates that module one time. If you do not call this
    /// method, each call loads a new module graph. This setting applies only to the resolver that
    /// [#modules] sets. To start again, call [Realm#clearModules()].
    ///
    /// @return this builder
    public Builder reuseModules() {
      reuseModules = true;
      return this;
    }

    /// Lets the host stop a script while it runs, for example when a user clicks a Stop button.
    ///
    /// The realm checks the condition on its own thread at these times:
    ///
    /// - At the first step.
    /// - After each few thousand steps.
    /// - When execution goes into or comes out of a Java callback.
    ///
    /// When the condition returns `true`, the realm aborts the script. `catch` clauses and
    /// rejection handlers cannot stop the abort. Synchronous `finally` blocks run, and then the
    /// call throws a [JsException] of kind `ABORTED`. The realm does not check the condition while
    /// those blocks run.
    ///
    /// Make sure that the check is fast. Do not call into the realm from the check.
    ///
    /// @param interrupted returns `true` when the script must stop
    /// @return this builder
    public Builder interruptWhen(BooleanSupplier interrupted) {
      this.interrupted = Objects.requireNonNull(interrupted);
      return this;
    }

    /// Records JavaScript call stacks. Then [JsException#frames()] and the stack trace methods of
    /// the native context return source locations, and `Error.stack` has a line for each frame. The
    /// realm keeps a maximum of 32 frames. Without this setting, `Error.stack` has only the name
    /// and the message of the error.
    ///
    /// Each call records its callee, so calls are slower. Use this setting to find problems.
    ///
    /// @return this builder
    public Builder captureStack() {
      captureStack = true;
      return this;
    }

    /// Enables CommonJS. This enables [Realm#requireMain] and `require` in loaded files. The realm
    /// wraps each module in a function and keeps it in a cache that only this realm uses. As in
    /// Node.js, the function is sloppy-mode code, unless the module starts with a `"use strict"`
    /// directive or [#forceStrict()] applies. TypeScript modules are always strict-mode code.
    /// Resolution uses the resolver that [#modules] sets.
    ///
    /// @return this builder
    public Builder commonJS() {
      commonJS = true;
      return this;
    }

    /// Compiles all the code that the realm compiles by itself as strict-mode code. This applies to
    /// these items:
    ///
    /// - The `Function`, `GeneratorFunction`, `AsyncFunction` and `AsyncGeneratorFunction`
    ///   constructors.
    /// - Indirect `eval` and `ShadowRealm.prototype.evaluate`.
    /// - CommonJS modules.
    /// - Commands that [Realm#runCommand] runs.
    ///
    /// Direct `eval` always has the mode of the code that calls it. This option does not change a
    /// [CompiledScript], because the engine sets its mode when it compiles it. To keep all code in
    /// strict mode, also compile scripts with [Engine#compileStrict(String)].
    ///
    /// @return this builder
    public Builder forceStrict() {
      forceStrict = true;
      return this;
    }

    /// Reports each promise that is rejected and has no handler at the end of a job checkpoint, for
    /// example [Realm#drainJobs()]. By default, the realm does not report these promises.
    ///
    /// @param handler gets each rejection reason, on the thread of the realm
    /// @return this builder
    public Builder onUnhandledRejection(Consumer<Object> handler) {
      unhandledRejection = Objects.requireNonNull(handler);
      return this;
    }

    /// Enables the diagnostic mode. The realm then records why it runs functions more slowly than
    /// it can, and which functions use the most time. To read the results, call
    /// [Realm#diagnosticReport()] or [Realm#stopDiagnostics()].
    ///
    /// The diagnostic mode does not change the code that the realm compiles or the steps that it
    /// counts. Slow operations, for example a failed speculation, take more time while it records.
    /// A realm without the diagnostic mode does not pay for it.
    ///
    /// The realm samples the thread that builds it. Without the module jdk.jfr, the realm records
    /// findings but takes no samples.
    ///
    /// @param settings the settings of the diagnostic mode
    /// @return this builder
    public Builder diagnostics(Diagnostics settings) {
      diagnostics = Objects.requireNonNull(settings);
      return this;
    }

    /// Creates the realm. The realm belongs to the thread that calls this method.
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
            builder.stepCounting == StepCounting.EXACT,
            builder.modules,
            builder.reuseModules);
    runtime.forceStrict = builder.forceStrict;
    if (builder.moduleCache != null) runtime.scripts.shareModuleCode(builder.moduleCache.store);
    if (builder.commonJS) runtime.scripts.enableCommonJS();
    Consumer<Object> rejection = builder.unhandledRejection;
    runtime.jobQueue.unhandledRejection =
        rejection == null ? null : reason -> rejection.accept(flat(reason));
    if (builder.captureStack) runtime.enableStack();
    runtime.interrupted = builder.interrupted;
    Diagnostics settings = builder.diagnostics;
    probe =
        settings == null
            ? null
            : new RealmProbe(
                settings.sampling,
                settings.kinds,
                settings.functions,
                builder.stepCounting == StepCounting.EXACT,
                builder.execution == ExecutionMode.BASELINE,
                settings.events);
    runtime.probe = probe;
    if (probe != null) probe.watch(this);
  }

  /// Creates a realm with the default settings: no step budget, [StepCounting#COARSE],
  /// [ExecutionMode#TIERED], and no module resolver. The realm belongs to the thread that calls
  /// this constructor. For other settings, use [#builder()].
  public Realm() {
    runtime = new RuntimeRealm();
    probe = null;
  }

  /// Runs a compiled script. The top-level declarations of the script become globals of this realm.
  ///
  /// Dynamic `import()` calls in the script use the resolver that [Builder#modules] sets. The
  /// resolver resolves them relative to the ID that the script got when it was compiled.
  ///
  /// @param script the compiled script
  /// @return the completion value of the script: the value of its last expression statement
  /// @throws JsException if the script throws
  public Object run(CompiledScript script) {
    if (script.id == null && runtime.configuredModules == null)
      return flat(runtime.scripts.run(script.code));
    return flat(
        runtime.scripts.run(
            script.code,
            script.dynamicImport,
            script.id == null ? "<script>" : script.id,
            runtime.scripts.modules()));
  }

  /// Compiles and runs one command, as a REPL does.
  ///
  /// Top-level `var`, `let`, `const`, `class` and `function` declarations stay local to this
  /// command. Thus, one command cannot shadow globals for the next command. Assignments to
  /// properties of `globalThis` stay after the command. To declare globals, use
  /// [#run(CompiledScript)].
  ///
  /// @param source the command text
  /// @param id the ID of the command. Stack traces show it, and dynamic imports use it as the base.
  /// @return the completion value of the command
  /// @throws JsException if compilation or evaluation fails
  public Object runCommand(String source, String id) {
    return flat(
        runtime.scripts.evaluateCommand(
            Objects.requireNonNull(source), Objects.requireNonNull(id)));
  }

  /// Loads and evaluates an ES module with the resolver that [Builder#modules] sets.
  ///
  /// Evaluation is complete before this method returns. This includes all top-level `await`
  /// expressions.
  ///
  /// @param id the module ID to resolve
  /// @return the exports of the module, by name, with the values that they had when evaluation was
  ///   complete
  /// @throws JsException if resolution, linking or evaluation fails
  public Map<String, Object> runModule(String id) {
    return runtime.scripts.runModule(id, runtime.scripts.modules());
  }

  /// Loads and evaluates an ES module in a new module graph. `resolver` resolves the module and its
  /// imports.
  ///
  /// {@snippet :
  /// var exports = realm.runModule("main", id -> switch (id) {
  ///   case "main" -> "import {rate} from 'tax'; export const total = 100 * rate;";
  ///   case "tax" -> "export const rate = 1.08;";
  ///   default -> null;
  /// });
  /// }
  ///
  /// @param id the module ID to resolve
  /// @param resolver resolves the entry module and its imports
  /// @return the exports of the module, by name, with the values that they had when evaluation was
  ///   complete
  /// @throws JsException if resolution, linking or evaluation fails
  public Map<String, Object> runModule(String id, ModuleResolver resolver) {
    return runtime.scripts.runModule(id, resolver);
  }

  /// Links and evaluates a compiled module in a new module graph.
  ///
  /// @param id the ID for the module. Relative imports and stack traces use this ID.
  /// @param module the compiled module
  /// @param resolver resolves the imports of the module
  /// @return the exports of the module, by name, with the values that they had when evaluation was
  ///   complete
  /// @throws JsException if resolution, linking or evaluation fails
  public Map<String, Object> runModule(String id, CompiledModule module, ModuleResolver resolver) {
    return runtime.scripts.runModule(id, module.code, resolver);
  }

  /// Removes the modules that [Builder#reuseModules()] keeps, and clears the CommonJS `require`
  /// cache. Thus, the next load evaluates each module again. This method does not change the
  /// objects that the realm returned before.
  public void clearModules() {
    runtime.scripts.clearModules();
  }

  /// Loads a CommonJS module as the main module, as `node entry` does.
  ///
  /// @param id the module ID to resolve
  /// @return the resolved ID, the value of `module.exports` and the top-level declarations of the
  ///   module
  /// @throws IllegalStateException if CommonJS was not enabled with [Builder#commonJS()]
  /// @throws JsException if resolution or evaluation fails
  public CommonJSModule requireMain(String id) {
    runtime.check();
    if (runtime.scripts.commonJS == null) throw new IllegalStateException("CommonJS is disabled");
    var loader = runtime.scripts.commonJS;
    return runtime.boundary(() -> loader.load(id));
  }

  /// Finds the function that a CommonJS module gives as its entry point, in the layout that
  /// bundlers use.
  ///
  /// The method uses the first match in this sequence:
  ///
  /// 1. The `default` export, if the exports have the `__esModule` mark.
  /// 2. The export with the name `name`.
  /// 3. `module.exports`, if it is a function.
  ///
  /// The method does the lookup one time, when you call it. If you must have exactly the export
  /// with the name `name`, use [#callExport(CommonJSModule, String, Object...)].
  ///
  /// @param module a module that this realm loaded
  /// @param name the export to find
  /// @return the entry point. It is possible that the module has no entry point.
  public EntryPoint entryPoint(CommonJSModule module, String name) {
    Objects.requireNonNull(name);
    return runtime.boundary(() -> new EntryPoint(runtime.importValue(module.exports()), name));
  }

  /// A function that [#entryPoint] found, and the object that the realm calls it on. It belongs to
  /// the realm that created it.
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

    /// Tells if an export matched. This is also true if the value of the export is `null` or
    /// `undefined`.
    ///
    /// @return `true` if the realm found an export
    public boolean isPresent() {
      return present;
    }

    /// Tells if the export is a function.
    ///
    /// @return `true` if [#call] can be successful
    public boolean isCallable() {
      return Values.typeOf(target).equals("function");
    }

    /// Calls the entry point. `this` is `module.exports`. If `module.exports` is the function,
    /// `this` is `undefined`.
    ///
    /// @param args the arguments
    /// @return the result. The result can be a promise. Refer to [Realm#await].
    /// @throws JsException of kind `TYPE_ERROR` if the entry point is not a function, or any error
    ///   that the function throws
    public Object call(Object... args) {
      return flat(
          runtime.boundary(() -> runtime.hostBridge.invokeExport(target, receiver, name, args)));
    }
  }

  /// Calls one function that an ES module exports.
  ///
  /// @param exports the map that [#runModule(String)] returns
  /// @param name the export name
  /// @param args the arguments
  /// @return the result. The result can be a promise. Refer to [#await].
  /// @throws JsException of kind `TYPE_ERROR` if the export is missing or is not a function, or any
  ///   error that the function throws
  public Object callExport(Map<String, ?> exports, String name, Object... args) {
    Objects.requireNonNull(name);
    // A host-provided map can run Java code in get().
    runtime.check();
    return flat(runtime.call(exports.get(name), args));
  }

  /// Calls one function that a CommonJS module exports. `this` is `module.exports`.
  ///
  /// @param module a module that this realm loaded
  /// @param name the export name. If `module.exports` is a function with no `default` property,
  ///   `default` also matches `module.exports`.
  /// @param args the arguments
  /// @return the result. The result can be a promise. Refer to [#await].
  /// @throws JsException of kind `TYPE_ERROR` if the export is missing or is not a function, or any
  ///   error that the function throws
  public Object callExport(CommonJSModule module, String name, Object... args) {
    Objects.requireNonNull(name);
    return flat(runtime.hostBridge.callExport(module.exports(), name, args));
  }

  /// Calls a function with one argument. This method is equivalent to [#call(Object, Object...)],
  /// but it does not allocate an array.
  ///
  /// @param function a function from this realm
  /// @param x the argument
  /// @return the result
  /// @throws JsException of kind `TYPE_ERROR` if `function` is not callable, or any error that the
  ///   function throws
  public Object call(Object function, Object x) {
    return flat(runtime.call(function, x));
  }

  /// Calls a function with two arguments. This method is equivalent to [#call(Object, Object...)],
  /// but it does not allocate an array.
  ///
  /// @param function a function from this realm
  /// @param x the first argument
  /// @param y the second argument
  /// @return the result
  /// @throws JsException of kind `TYPE_ERROR` if `function` is not callable, or any error that the
  ///   function throws
  public Object call(Object function, Object x, Object y) {
    return flat(runtime.call(function, x, y));
  }

  /// Calls a function. `this` is `undefined`.
  ///
  /// @param function a function from this realm
  /// @param args the arguments, in the representation that the [package
  ///   documentation][ie.gaus.rocksteady] gives
  /// @return the result. The result can be a promise. Refer to [#await].
  /// @throws JsException of kind `TYPE_ERROR` if `function` is not callable, or any error that the
  ///   function throws
  public Object call(Object function, Object... args) {
    return flat(runtime.call(function, args));
  }

  /// Wraps a JavaScript function that has one argument as a Java [DoubleUnaryOperator]. The
  /// operator gives the argument to the function as a number, and converts the result to a number.
  /// If the realm does not use [ExecutionMode#BASELINE], the realm specializes the function for
  /// numbers immediately. Use the operator only on the thread of this realm.
  ///
  /// @param function a function from this realm
  /// @return an operator that calls the function
  /// @throws JsException of kind `TYPE_ERROR` if `function` is not a function from this realm
  public DoubleUnaryOperator bindUnary(Object function) {
    return runtime.hostBridge.bindUnary(function);
  }

  /// Wraps a JavaScript function that has two arguments as a Java [DoubleBinaryOperator]. Refer to
  /// [#bindUnary].
  ///
  /// @param function a function from this realm
  /// @return an operator that calls the function
  /// @throws JsException of kind `TYPE_ERROR` if `function` is not a function from this realm
  public DoubleBinaryOperator bindBinary(Object function) {
    return runtime.hostBridge.bindBinary(function);
  }

  /// Runs the promise reactions in the queue until the queue is empty. This method also runs
  /// `FinalizationRegistry` callbacks for collected objects, and settles the `Atomics.waitAsync`
  /// calls that are due. It does not wait for events that are not yet due.
  ///
  /// @throws IllegalStateException if you call this method while a script runs, for example from a
  ///   callback
  /// @throws JsException if a reaction is cancelled or aborted
  public void drainJobs() {
    runtime.jobQueue.drainJobs();
  }

  /// Runs the jobs in the queue as [#drainJobs()] does. Then, if `result` is a promise, this method
  /// unwraps it.
  ///
  /// Use this method after you call a function that can be `async`. If a result is not a promise,
  /// this method returns it without change. This method does not call `then` methods on other
  /// objects.
  ///
  /// A promise can stay pending when the queue is empty. For example, the promise can wait for a
  /// callback that the host did not make yet. If this can occur, call [#drainJobs()] and then
  /// examine the promise with [#isSettled].
  ///
  /// @param result a value that this realm returned
  /// @return the value of the promise, or `result` if it is not a promise
  /// @throws JsException that contains the rejection reason as [JsException#thrownValue()], if the
  ///   promise was rejected
  /// @throws IllegalStateException if the promise is pending after the queue is empty. You can call
  ///   this method for the same promise again later.
  public Object await(Object result) {
    return flat(runtime.jobQueue.await(result));
  }

  /// Tells if [#await] can unwrap a value and not find it pending. This method runs no jobs.
  ///
  /// @param value a value that this realm returned
  /// @return `false` for a promise that is not fulfilled and not rejected, and `true` for all other
  ///   values
  public boolean isSettled(Object value) {
    return runtime.jobQueue.isSettled(value);
  }

  /// Defines a global function that Java code implements. Scripts cannot assign a different value
  /// to it or delete it.
  ///
  /// The function operates as a function that a [NativeModule] registers. Refer to [NativeModule]
  /// for how exceptions that `body` throws get to scripts.
  ///
  /// @param name the global name
  /// @param body the implementation
  /// @return this realm
  /// @throws IllegalArgumentException if the global is already defined
  public Realm function(String name, NativeModule.Function body) {
    runtime.hostBridge.installGlobals(NativeModule.builder().function(name, body).build());
    return this;
  }

  /// Defines a global numeric function that Java code implements. The function converts its
  /// argument to a number. Compiled code can call the function without boxing the number. Scripts
  /// cannot assign a different value to the function or delete it.
  ///
  /// If `body` throws an exception, scripts get a generic `Error`, as for a [NativeModule]
  /// function.
  ///
  /// @param name the global name
  /// @param body the implementation
  /// @return this realm
  /// @throws IllegalArgumentException if the global is already defined
  public Realm numericFunction(String name, DoubleUnaryOperator body) {
    runtime.hostBridge.numericFunction(name, body);
    return this;
  }

  /// Defines each member of a native module as a read-only global.
  ///
  /// @param module the native module
  /// @return this realm
  /// @throws IllegalArgumentException if the name of a member is already a global. In this case,
  ///   the method defines no members.
  public Realm nativeGlobals(NativeModule module) {
    runtime.hostBridge.installGlobals(Objects.requireNonNull(module));
    return this;
  }

  /// Defines a global object. The properties of this object are the members of a native module. If
  /// scripts also import the same module through the resolver, the two give the same values.
  ///
  /// @param name the global name
  /// @param module the native module
  /// @return this realm
  /// @throws IllegalArgumentException if the global is already defined
  public Realm nativeGlobal(String name, NativeModule module) {
    runtime.hostBridge.nativeGlobal(name, module);
    return this;
  }

  /// Returns the native context of the realm. Use it to create and examine JavaScript values from
  /// Java. Native callbacks get the same context.
  ///
  /// @return the native context of the realm
  public NativeContext nativeContext() {
    return runtime.hostBridge.nativeBindings().context();
  }

  /// Returns engine counters for diagnostics and for tests of an embedding. The keys and their
  /// meanings are not part of the API. They can change in any release.
  ///
  /// At this time, these counters are for this realm:
  ///
  /// - `optimizedRuns`: entries into optimized code.
  /// - `framelessCalls`: the entries into optimized code that were calls without a frame.
  /// - `framedCalls`: calls that ran in a frame. The frame can be new or used again.
  /// - `deoptimizations`: type guards that failed.
  /// - `optimizedExits`: handovers to baseline at an instruction that the optimizer does not
  ///   support.
  /// - `moduleCodeHits`: module loads that used compiled code again and did not compile.
  /// - `propertyCacheHits`: property reads that inline caches answered. The engine counts them only
  ///   if the system property `rocksteady.counters` is `true`, because a count on each read makes
  ///   reads slower.
  /// - `propertyCacheMisses`: shaped lookups that the cache of the site could not answer. This
  ///   occurs on a first visit, or after the site saw a different shape.
  /// - `propertySiteSearches`: property reads of optimized code that the small code of the site
  ///   could not answer, so that a general search answered them. The engine counts them only if
  ///   `rocksteady.counters` is `true`.
  /// - `propertyWriteSearches`: property assignments of optimized code that the small code of the
  ///   site could not make, so that a general search made them. The engine counts them only if
  ///   `rocksteady.counters` is `true`.
  /// - `baselineCalls`: framed calls that found no optimized code.
  /// - `bindingChanges`: changes of the variables that made all cached name lookups of the realm
  ///   find their variables again, for example a `delete` or a declaration in a direct `eval`.
  ///
  /// These counters are for the whole process, because realms share compiled code:
  ///
  /// - `skippedBodies`: functions that stay in baseline because of their size. The engine did not
  ///   try to optimize them.
  /// - `tooLargeBodies`: functions that stay in baseline because the optimized method was too
  ///   large.
  /// - `tooLargeSpeculations`: specialized builds that the engine refused because of their size.
  ///   The functions keep the generic code.
  /// - `optimizerBuilds`: optimized builds.
  /// - `optimizerNanos` and `baselineNanos`: the time that each compiler used.
  ///
  /// @return a snapshot of the counters, by name. The counters for this realm start when the realm
  ///   is created.
  public Map<String, Long> diagnostics() {
    return runtime.diagnostics();
  }

  /// Gives what the diagnostic mode found until now. The diagnostic mode continues.
  ///
  /// @return a report of the diagnostic mode
  /// @throws IllegalStateException if the realm does not have the diagnostic mode. Refer to
  ///   [Builder#diagnostics(Diagnostics)].
  public DiagnosticReport diagnosticReport() {
    runtime.check();
    if (probe == null) throw new IllegalStateException("Diagnostics are off");
    return probe.report();
  }

  /// Stops the diagnostic mode and gives the final report. After the stop, the realm runs as a
  /// realm without the diagnostic mode, and [#diagnosticReport()] gives the final report again. The
  /// first stop also writes the JFR events that [Diagnostics#jfrEvents(boolean)] asks for.
  ///
  /// @return the final report of the diagnostic mode
  /// @throws IllegalStateException if the realm does not have the diagnostic mode. Refer to
  ///   [Builder#diagnostics(Diagnostics)].
  public DiagnosticReport stopDiagnostics() {
    runtime.check();
    if (probe == null) throw new IllegalStateException("Diagnostics are off");
    runtime.probe = null;
    boolean first = probe.stop();
    var report = probe.report();
    if (first) probe.emit(report);
    return report;
  }
}
