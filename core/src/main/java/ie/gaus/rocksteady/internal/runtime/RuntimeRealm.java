package ie.gaus.rocksteady.internal.runtime;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.Engine.display;
import static ie.gaus.rocksteady.internal.runtime.Values.EMPTY;
import static ie.gaus.rocksteady.internal.runtime.Values.HTML_DDA;
import static ie.gaus.rocksteady.internal.runtime.Values.NO_ARGUMENTS;
import static ie.gaus.rocksteady.internal.runtime.Values.arg;
import static ie.gaus.rocksteady.internal.runtime.Values.integer;
import static ie.gaus.rocksteady.internal.runtime.Values.number;
import static ie.gaus.rocksteady.internal.runtime.Values.numericPrimitive;
import static ie.gaus.rocksteady.internal.runtime.Values.propertyKey;
import static ie.gaus.rocksteady.internal.runtime.Values.string;
import static ie.gaus.rocksteady.internal.runtime.Values.truth;
import static ie.gaus.rocksteady.internal.runtime.Values.typeOf;

import ie.gaus.rocksteady.ExecutionMode;
import ie.gaus.rocksteady.JsException;
import ie.gaus.rocksteady.JsFrame;
import ie.gaus.rocksteady.ModuleResolver;
import ie.gaus.rocksteady.ModuleResolver.Kind;
import ie.gaus.rocksteady.ModuleResolver.Request;
import ie.gaus.rocksteady.internal.binary.BinaryData;
import ie.gaus.rocksteady.internal.binary.DataView;
import ie.gaus.rocksteady.internal.binary.TypedArray;
import ie.gaus.rocksteady.internal.binary.TypedArrayBuiltins;
import ie.gaus.rocksteady.internal.builtins.ArrayBuiltins;
import ie.gaus.rocksteady.internal.builtins.DisposableStack;
import ie.gaus.rocksteady.internal.builtins.ErrorBuiltins;
import ie.gaus.rocksteady.internal.builtins.FinalizationRegistry;
import ie.gaus.rocksteady.internal.builtins.GeneratorBuiltins;
import ie.gaus.rocksteady.internal.builtins.GlobalFunctions;
import ie.gaus.rocksteady.internal.builtins.IteratorBuiltins;
import ie.gaus.rocksteady.internal.builtins.JSON;
import ie.gaus.rocksteady.internal.builtins.JsDate;
import ie.gaus.rocksteady.internal.builtins.JsMath;
import ie.gaus.rocksteady.internal.builtins.JsProxy;
import ie.gaus.rocksteady.internal.builtins.KeyedCollection;
import ie.gaus.rocksteady.internal.builtins.NumberBuiltins;
import ie.gaus.rocksteady.internal.builtins.ObjectBuiltins;
import ie.gaus.rocksteady.internal.builtins.PromiseBuiltins;
import ie.gaus.rocksteady.internal.builtins.PromiseBuiltins.Capability;
import ie.gaus.rocksteady.internal.builtins.ShadowRealmBuiltins;
import ie.gaus.rocksteady.internal.builtins.StringBuiltins;
import ie.gaus.rocksteady.internal.builtins.StringPadding;
import ie.gaus.rocksteady.internal.builtins.SymbolBuiltins;
import ie.gaus.rocksteady.internal.builtins.WeakRefBuiltins;
import ie.gaus.rocksteady.internal.bytecode.CompiledBody;
import ie.gaus.rocksteady.internal.bytecode.DiskCodeCache;
import ie.gaus.rocksteady.internal.bytecode.NumericCompiler;
import ie.gaus.rocksteady.internal.bytecode.OptimizedCode;
import ie.gaus.rocksteady.internal.compiler.Instructions.Binding;
import ie.gaus.rocksteady.internal.compiler.Instructions.Code;
import ie.gaus.rocksteady.internal.compiler.Instructions.Handler;
import ie.gaus.rocksteady.internal.compiler.Instructions.Instruction;
import ie.gaus.rocksteady.internal.compiler.Instructions.Op;
import ie.gaus.rocksteady.internal.compiler.ScriptCompiler;
import ie.gaus.rocksteady.internal.compiler.ScriptCompiler.ClassBody;
import ie.gaus.rocksteady.internal.compiler.ScriptCompiler.ModuleCode;
import ie.gaus.rocksteady.internal.compiler.ScriptCompiler.NamedFunction;
import ie.gaus.rocksteady.internal.compiler.ScriptCompiler.PrivateName;
import ie.gaus.rocksteady.internal.compiler.ScriptCompiler.Template;
import ie.gaus.rocksteady.internal.modules.CommonJS;
import ie.gaus.rocksteady.internal.modules.ModuleAccess;
import ie.gaus.rocksteady.internal.modules.ModuleCodeCache;
import ie.gaus.rocksteady.internal.modules.ModuleGraph;
import ie.gaus.rocksteady.internal.modules.ModuleInstance;
import ie.gaus.rocksteady.internal.modules.ModuleLoader;
import ie.gaus.rocksteady.internal.modules.ModuleNamespace;
import ie.gaus.rocksteady.internal.modules.ModulePaths;
import ie.gaus.rocksteady.internal.objects.ArgumentsObject;
import ie.gaus.rocksteady.internal.objects.ArrayMap;
import ie.gaus.rocksteady.internal.objects.IndexWatch;
import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.objects.PropertyAccessor;
import ie.gaus.rocksteady.internal.objects.PropertyAttributes;
import ie.gaus.rocksteady.internal.objects.PropertyCache.Elements;
import ie.gaus.rocksteady.internal.objects.PropertyCache.Layout;
import ie.gaus.rocksteady.internal.objects.PropertyCache.Literal;
import ie.gaus.rocksteady.internal.objects.PropertyDescriptors;
import ie.gaus.rocksteady.internal.objects.Symbol;
import ie.gaus.rocksteady.internal.regexp.RegExp;
import ie.gaus.rocksteady.internal.regexp.RegExpBuiltins;
import ie.gaus.rocksteady.internal.runtime.Errors.ErrorConstructor;
import ie.gaus.rocksteady.internal.runtime.Errors.ErrorValue;
import ie.gaus.rocksteady.internal.runtime.Functions.Bound;
import ie.gaus.rocksteady.internal.runtime.Functions.Brand;
import ie.gaus.rocksteady.internal.runtime.Functions.Builtin;
import ie.gaus.rocksteady.internal.runtime.Functions.Closure;
import ie.gaus.rocksteady.internal.runtime.Functions.DerivedThis;
import ie.gaus.rocksteady.internal.runtime.Functions.NativeBody;
import ie.gaus.rocksteady.internal.runtime.Functions.NativeHost;
import ie.gaus.rocksteady.internal.runtime.Functions.NumericUnary;
import ie.gaus.rocksteady.internal.runtime.Functions.TargetConstructor;
import ie.gaus.rocksteady.internal.runtime.Values.SmallIntegers;
import ie.gaus.rocksteady.nativeapi.NativeModule;
import java.io.IOException;
import java.lang.invoke.MethodHandle;
import java.math.BigInteger;
import java.nio.file.*;
import java.util.*;
import java.util.function.*;

/** A JavaScript global environment and job queue confined to the thread that created it. */
public final class RuntimeRealm {
  private final ExecutionMode execution;
  public long compiledCalls, cacheHits;
  // Calls that ran in a frame, newly built or reused. Tests use it to check that a call took a
  // path without one, whichever tier provided it.
  private long framedCalls;
  long optimizedRuns, deoptimizations, exits, framelessCalls;

  public long propertyCacheHits() {
    check();
    return cacheHits;
  }

  public long compiledCalls() {
    check();
    return compiledCalls;
  }

  public Map<String, Long> diagnostics() {
    check();
    var counters = new LinkedHashMap<String, Long>();
    counters.put("compiledCalls", compiledCalls);
    counters.put("optimizedRuns", optimizedRuns + framelessCalls);
    counters.put("framelessCalls", framelessCalls);
    counters.put("framedCalls", framedCalls);
    counters.put("deoptimizations", deoptimizations);
    counters.put("optimizedExits", exits);
    counters.put("moduleCodeHits", moduleCodeHits());
    counters.put("propertyCacheHits", cacheHits);
    return Collections.unmodifiableMap(counters);
  }

  public void tick() {
    charge(1);
  }

  public BooleanSupplier interrupted;
  // Without a host predicate the entire budget is available in one slice. Keep the normal
  // charge path identical in both cases and poll only as a slice runs out.
  private long remaining, laterSlices;

  public void charge(int count) {
    if ((remaining -= count) < 0 || retired || Thread.currentThread().isInterrupted()) refill();
  }

  // Optimized code charges a straight run of instructions at once. If the slice would run out
  // part way, charge one at a time so exhaustion, polls and the reported pc match baseline.
  public void chargeBlock(Activation f, int start, int count) {
    if (remaining >= count && !retired && !Thread.currentThread().isInterrupted()) {
      remaining -= count;
      return;
    }
    for (int k = 0; k < count; k++) {
      f.pc = start + k;
      charge(1);
    }
  }

  // Code that runs without a frame looks for a retired realm or an interrupted thread only as
  // it enters a function or goes round a loop, so its other steps are a subtraction and a
  // test. The count is the same, and so is the step at which the budget runs out.
  public void pay() {
    if (--remaining < 0) refill();
  }

  // Returns the activation, which the slow path needs for the position.
  public Activation payBlock(
      Activation f, Closure callee, Activation caller, int start, int count) {
    if (remaining >= count) {
      remaining -= count;
      return f;
    }
    f = activation(f, callee, caller);
    for (int k = 0; k < count; k++) {
      f.pc = start + k;
      pay();
    }
    return f;
  }

  // The same for the last block of a frameless call and the step of leaving it, at the end of
  // the body, which leaveFrameless would take next. The block cannot throw or call anything, so
  // nothing can tell that the call leaves the guest stack before it runs.
  public void payReturn(Activation f, Closure callee, Activation caller, int start, int count) {
    if (remaining > count) remaining -= count + 1;
    else {
      f = activation(f, callee, caller);
      for (int k = 0; k < count; k++) {
        f.pc = start + k;
        pay();
      }
      f.pc = callee.code.instructions().size();
      pay();
    }
    if (trace != null) trace.active = f.caller;
  }

  // A step at pc of a call that may have no Activation yet. False, having done nothing, if it
  // has none and the step could stop there.
  public boolean payAt(Activation f, int pc) {
    if (f == null) {
      if (remaining <= 0) return false;
      remaining--;
      return true;
    }
    f.pc = pc;
    pay();
    return true;
  }

  public void pollStop() {
    if (retired || Thread.currentThread().isInterrupted()) cancel();
  }

  // Charges a block only if the slice covers all of it, with no stop or poll due.
  public boolean chargeWhole(int count) {
    if (remaining < count || retired || Thread.currentThread().isInterrupted()) return false;
    remaining -= count;
    return true;
  }

  // Reject a sparse snapshot that cannot possibly fit before invoking any indexed getters.
  // Individual reads still spend their steps normally, including cooperative interrupt polls.
  public void requireSteps(int count) {
    if (count > remaining + laterSlices) exhaustBudget();
  }

  private void refill() {
    long left = remaining + laterSlices;
    if (left < 0) exhaustBudget();
    if (retired || Thread.currentThread().isInterrupted()) cancel();
    remaining = Math.min(8192, left);
    laterSlices = left - remaining;
    pollInterrupt();
  }

  private HostAbort aborting;

  private void exhaustBudget() {
    if (cleanupSteps == 0 || retired || Thread.currentThread().isInterrupted()) cancel();
    if (aborting != null) {
      retire();
      throw new GuestException("Cancelled", "Execution limit exceeded during cleanup")
          .capture(aborting.frames());
    }
    throw unwindAbort(new HostAbort("Cancelled", "Execution limit exceeded", stackTrace()));
  }

  private void pollInterrupt() {
    if (interrupted != null && interrupted.getAsBoolean())
      throw unwindAbort(new HostAbort("Execution interrupted", stackTrace()));
  }

  // Keep the original stop through synchronous finally blocks, including callbacks that
  // reenter this realm. An explicit reserve caps cleanup even on an early host
  // stop. Without one, host stops can use the rest of the ordinary budget.
  private HostAbort unwindAbort(HostAbort signal) {
    if (aborting == null) {
      aborting = signal;
      interrupted = null;
      remaining = cleanupSteps == 0 ? remaining + laterSlices : cleanupSteps;
      laterSlices = 0;
    }
    return aborting;
  }

  public HostAbort beforeCallback() {
    pollInterrupt();
    return aborting;
  }

  public void afterCallback(HostAbort previous) {
    // A Java handler may have caught a nested JsException and supplied a fallback
    // or a different error. A callback entered during cleanup can return normally.
    if (retired) return;
    if (aborting != previous) throw aborting;
    pollInterrupt();
  }

  public void inheritSteps(RuntimeRealm source) {
    remaining = source.remaining;
    laterSlices = source.laterSlices;
    // Crossing a realm boundary during unwinding must not release the reserve twice.
    if (source.aborting != null) {
      aborting = source.aborting;
      interrupted = null;
    }
  }

  public final JsObject objectPrototype = new JsObject(this, null, new IndexWatch());
  private JsObject iteratorPrototype;

  public JsObject iterators() {
    if (iteratorPrototype == null) {
      iteratorPrototype = new JsObject(this, objectPrototype);
      IteratorBuiltins.install(this, iteratorPrototype);
    }
    return iteratorPrototype;
  }

  public static final Symbol disposeKey = new Symbol("Symbol.dispose"),
      asyncDisposeKey = new Symbol("Symbol.asyncDispose");
  public static final Symbol hasInstanceKey = new Symbol("Symbol.hasInstance");
  public static final Symbol unscopablesKey = new Symbol("Symbol.unscopables");
  public static final Symbol primitiveKey = new Symbol("Symbol.toPrimitive");
  public static final Symbol matchKey = new Symbol("Symbol.match"),
      searchKey = new Symbol("Symbol.search"),
      matchAllKey = new Symbol("Symbol.matchAll");
  public JsObject regexPrototype;
  public Builtin regexpConstructor;
  public RegExp.Legacy regexLegacy;

  public void regexes() {
    if (regexPrototype == null) {
      regexPrototype = new JsObject(this, objectPrototype);
      RegExpBuiltins.install(this, regexPrototype);
    }
  }

  public static final Symbol splitKey = new Symbol("Symbol.split"),
      replaceKey = new Symbol("Symbol.replace");
  public static final Symbol tagKey = new Symbol("Symbol.toStringTag");
  public final JsObject functionPrototype = new Builtin(this, "", 0, (self, args) -> UNDEFINED);
  public final JsObject globalObject = new JsObject(this, objectPrototype);
  public final ArrayDeque<Runnable> jobs = new ArrayDeque<>();
  public final JsObject promisePrototype = new JsObject(this, objectPrototype);
  public Builtin promiseConstructor;

  public Consumer<Object> unhandledRejection;
  private Set<Promise> unhandled;

  public Object await(Object result) {
    check();
    var value = importValue(result);
    var promise = value instanceof Promise p ? p : null;
    checkpoint(promise);
    if (promise == null) return value;
    if (!promise.settled) throw new IllegalStateException("Promise is still pending");
    if (promise.rejected)
      throw GuestException.guest(promise.result).capture(errorStack(promise.result));
    return promise.result;
  }

  public boolean isSettled(Object value) {
    check();
    return !(importValue(value) instanceof Promise promise) || promise.settled;
  }

  /** Runs a complete FIFO microtask checkpoint on the owning thread. */
  public void drainJobs() {
    checkpoint(null);
  }

  private void checkpoint(Promise awaited) {
    check();
    if (nesting != 0) throw new IllegalStateException("Checkpoint during evaluation");
    boundary(
        () -> {
          if (finalizers != null) finalizers.enqueue(this, jobs);
          do {
            while (!jobs.isEmpty()) {
              tick();
              jobs.removeFirst().run();
            }
          } while (binary != null && binary.pollWaiters());
          if (keptTargets != null) keptTargets.clear();
          if (nativeBindings != null) nativeBindings.trimWrappers();
          if (unhandled != null) {
            // Detach before calling the host. Any new rejections belong to the next checkpoint.
            var pending = unhandled;
            unhandled = null;
            for (Promise p : pending) {
              if (p != awaited) unhandledRejection.accept(p.result);
            }
          }
          return UNDEFINED;
        });
  }

  public final class Promise extends JsObject {
    final List<Runnable> reactions = new ArrayList<>();
    public boolean settled, rejected, locked;
    public Object result;

    public Promise() {
      super(RuntimeRealm.this, promisePrototype);
      if (promiseConstructor == null) PromiseBuiltins.promises(RuntimeRealm.this);
    }

    public void observe(Runnable action) {
      if (rejected && unhandled != null) unhandled.remove(this);
      if (settled) jobs.addLast(action);
      else reactions.add(action);
    }

    public void settle(Object value, boolean failed) {
      if (settled) return;
      settled = true;
      result = value;
      rejected = failed;
      if (failed && unhandledRejection != null && reactions.isEmpty()) {
        if (unhandled == null) unhandled = new LinkedHashSet<>();
        unhandled.add(this);
      }
      jobs.addAll(reactions);
      reactions.clear();
    }

    public void resolve(Object value, boolean failed) {
      if (locked) return;
      locked = true;
      adopt(value, failed);
    }

    void adopt(Object value, boolean failed) {
      if (!failed && value == this) {
        settle(reason(new GuestException("TypeError", "Promise cycle")), true);
        return;
      }
      if (!failed && value instanceof JsObject obj) {
        Object then;
        try {
          then = read(obj, "then");
        } catch (GuestException e) {
          if (e.kind() == JsException.Kind.CANCELLED) throw e;
          settle(reason(e), true);
          return;
        }
        if (typeOf(then).equals("function")) {
          jobs.addLast(
              () -> {
                boolean[] used = {false};
                Builtin yes =
                    new Builtin(
                        RuntimeRealm.this,
                        "",
                        1,
                        (s, a) -> {
                          if (!used[0]) {
                            used[0] = true;
                            adopt(arg(a, 0), false);
                          }
                          return UNDEFINED;
                        });
                Builtin no =
                    new Builtin(
                        RuntimeRealm.this,
                        "",
                        1,
                        (s, a) -> {
                          if (!used[0]) {
                            used[0] = true;
                            settle(arg(a, 0), true);
                          }
                          return UNDEFINED;
                        });
                try {
                  invokeCallback(then, obj, yes, no);
                } catch (GuestException e) {
                  if (e.kind() == JsException.Kind.CANCELLED) throw e;
                  if (!used[0]) settle(reason(e), true);
                }
              });
          return;
        }
      }
      settle(value, failed);
    }

    public Object chain(Object yes, Object no) {
      JsObject ctor = PromiseBuiltins.promiseSpecies(RuntimeRealm.this, this);
      Promise direct = ctor == promiseConstructor ? new Promise() : null;
      Capability custom =
          direct == null ? PromiseBuiltins.capability(RuntimeRealm.this, ctor) : null;
      observe(
          () -> {
            Object action = rejected ? no : yes;
            Object value = result;
            boolean failure = rejected;
            if (typeOf(action).equals("function")) {
              try {
                value = callback(action, result);
                failure = false;
              } catch (GuestException e) {
                value = reason(e);
                failure = true;
              }
            }
            if (direct != null) direct.resolve(value, failure);
            else callback(failure ? custom.reject() : custom.resolve(), value);
          });
      return direct != null ? direct : custom.result();
    }
  }

  public Object reason(GuestException error) {
    if (error.kind() == JsException.Kind.CANCELLED) throw error;
    if (error.thrown != error) return error.thrown;
    ErrorBuiltins.errors(this);
    JsObject proto = errorPrototypes.get(error.kind().jsName());
    if (proto == null) return error;
    ErrorValue value = new ErrorValue(this, proto, error.kind().jsName());
    value.detail("message", error.detail());
    if (trace != null) value.capture(error.frames().isEmpty() ? stackTrace() : error.frames());
    return value;
  }

  public void reject(Promise pending, GuestException e) {
    pending.resolve(reason(e), true);
  }

  public Object callback(Object fn, Object... args) {
    return invokeCallback(fn, UNDEFINED, args);
  }

  public Object invokeCallback(Object fn, Object receiver, Object... args) {
    if (fn instanceof JsObject foreign && foreign.owner != this && !(fn instanceof JsProxy))
      return callRelated(foreign, receiver, args, false);
    if (fn instanceof JsProxy proxy)
      return boundary(() -> proxy.invoke(this, receiver, args, false, proxy));
    if (fn instanceof Builtin nativeFn) return boundary(() -> nativeFn.body.apply(receiver, args));
    if (fn instanceof HostFunction h) return invokeHost(h, args);
    return boundary(
        () -> {
          Frame called = frame(fn, args, Frame.DISCARD);
          if (!called.code.arrow()) called.receiver = receiver;
          return start(called);
        });
  }

  public void observeStringTest(Object fn) {
    if (execution != ExecutionMode.BASELINE && fn instanceof Closure c && c.owner == this)
      c.code.methods().observeStringTest(c.code);
  }

  // Check the actual prototype method before doing any observable work. Accessors and other
  // receivers take the ordinary callback path.
  public Object tryStringTest(Object fn, String value) {
    if (execution == ExecutionMode.BASELINE
        || !(fn instanceof Closure c)
        || c.owner != this
        || c.classConstructor) return EMPTY;
    var test = c.code.methods().stringTest();
    if (test == null
        || !(stringPrototype.properties.get(test.property()) instanceof Builtin method)
        || method.owner != this
        || !test.property().equals(method.initialName)
        || !StringBuiltins.isSearch(method)) return EMPTY;
    // Use the ordinary path if an interruption poll can occur inside the callback.
    int steps = c.code.instructions().size() + 1;
    if (remaining < steps) return EMPTY;
    return boundary(
        () -> {
          charge(steps);
          compiledCalls++;
          return method.body.apply(value, new Object[] {test.argument()});
        });
  }

  // Keep one activation on this array walk's stack. A nested walk gets its own activation,
  // even for the same function. Register-only functions cannot leak their local slots.
  public Frame arrayCallback(Object fn, Object receiver) {
    if (!(fn instanceof Closure c)
        || c.owner != this
        || c.classConstructor
        || c.code.usesArguments()
        || c.code.legacyForTests()
        || c.code.async()
        || c.code.generator()
        || c.code.params().size() > 3
        || c.code.instructions().getFirst().op() != Op.LOCALS) return null;

    Frame f = frame(c, NO_ARGUMENTS, Frame.DISCARD);
    if (!c.code.arrow()) f.receiver = receiver;
    return f;
  }

  public Object visitArray(Frame f, Object accumulator, Object value, long index, JsObject source) {
    int arity = f.code.params().size();
    int base = f.code.instructions().getFirst().left();
    int slot = base;
    if (accumulator != EMPTY && arity > 0) f.regs[slot++] = accumulator;
    if (slot < base + arity) f.regs[slot++] = value;
    if (slot < base + arity) f.regs[slot++] = Values.boxedNumber(index);
    if (slot < base + arity) f.regs[slot] = source;
    framedCalls++;
    Object result = boundary(() -> execute(f));
    resetCall(f, base);
    return result;
  }

  public Object visitPair(Frame f, Object x, Object y) {
    int arity = f.code.params().size();
    int base = f.code.instructions().getFirst().left();
    if (arity > 0) f.regs[base] = x;
    if (arity > 1) f.regs[base + 1] = y;
    for (int k = 2; k < arity; k++) f.regs[base + k] = UNDEFINED;
    framedCalls++;
    Object result = boundary(() -> execute(f));
    resetCall(f, base);
    return result;
  }

  // A comparator that only subtracts one parameter from the other, as in (a, b) => a - b.
  // Returns 1 for a - b, -1 for b - a and 0 for anything else.
  public int subtractingComparator(Object fn) {
    if (execution == ExecutionMode.BASELINE
        || !(fn instanceof Closure c)
        || c.owner != this
        || c.classConstructor
        || c.code.async()
        || c.code.generator()
        || c.code.params().size() != 2) return 0;
    var code = c.code.instructions();
    if (code.size() != 5
        || code.get(0).op() != Op.LOCALS
        || code.get(1).op() != Op.MOVE
        || code.get(2).op() != Op.MOVE
        || code.get(3).op() != Op.BINARY
        || !"-".equals(code.get(3).data())
        || code.get(4).op() != Op.RETURN) return 0;
    int base = code.get(0).left();
    var first = code.get(1);
    var second = code.get(2);
    var minus = code.get(3);
    if (minus.left() != first.dest()
        || minus.right() != second.dest()
        || first.dest() == second.dest()
        || code.get(4).left() != minus.dest()) return 0;
    if (first.left() == base && second.left() == base + 1) return 1;
    if (first.left() == base + 1 && second.left() == base) return -1;
    return 0;
  }

  // Runs a subtracting comparator on two numbers without a call. The steps are those of the
  // call it replaces, and it declines whenever the budget could run out inside that call.
  public boolean chargeComparator(Object fn) {
    int steps = ((Closure) fn).code.instructions().size() + 1;
    if (remaining < steps) return false;
    charge(steps);
    compiledCalls++;
    return true;
  }

  public Promise resolved(Object value) {
    if (value instanceof Promise p && read(p, "constructor") == promiseConstructor) return p;
    Promise promise = new Promise();
    promise.resolve(value, false);
    return promise;
  }

  private Map<String, JsObject> intrinsicPrototypes;

  public void recordPrototype(String name, JsObject prototype) {
    if (intrinsicPrototypes == null) intrinsicPrototypes = new HashMap<>();
    intrinsicPrototypes.put(name, prototype);
  }

  public JsObject intrinsicPrototype(String name) {
    if (intrinsicPrototypes == null || !intrinsicPrototypes.containsKey(name)) {
      switch (name) {
        case "Date" -> JsDate.install(this);
        case "DisposableStack", "AsyncDisposableStack" -> DisposableStack.install(this);
        default -> KeyedCollection.install(this, name);
      }
    }
    return intrinsicPrototypes.get(name);
  }

  public static RuntimeRealm functionRealm(JsObject target) {
    while (true) {
      if (target instanceof Bound b && b.target instanceof JsObject o) target = o;
      else if (target instanceof JsProxy p) target = p.functionTarget();
      else return target.owner;
    }
  }

  public boolean constructor(JsObject o) {
    if (o.owner != this) return o.owner.constructor(o);
    if (o instanceof JsProxy proxy) return proxy.constructible();
    if (o instanceof Closure c)
      return !c.method && !c.code.arrow() && !c.code.async() && !c.code.generator();
    return o instanceof ErrorConstructor
        || o instanceof Builtin b
            && (b.construct != null
                || b == promiseConstructor
                || b == arrayConstructor
                || b == objectConstructor
                || b.get("prototype") == functionPrototype
                || iteratorPrototype != null && b.get("prototype") == iteratorPrototype);
  }

  public Object constructReflect(JsObject fn, Object[] args, JsObject newTarget) {
    if (fn instanceof JsProxy p)
      return boundary(() -> p.invoke(this, UNDEFINED, args, true, newTarget));
    if (fn.owner != this) return callRelated(fn, UNDEFINED, args, newTarget);
    if (fn instanceof Bound bound && bound.target instanceof JsObject target)
      return constructReflect(
          target, bound.combine.apply(args), newTarget == bound ? target : newTarget);
    Object value;
    if (fn instanceof ErrorConstructor error) {
      if (fn == newTarget) return error.invoke(args);
      Object proto = read(newTarget, "prototype");
      if (!(proto instanceof JsObject)) {
        RuntimeRealm fallback = functionRealm(newTarget);
        ErrorBuiltins.errors(fallback);
        proto = fallback.errorPrototypes.get(error.kind);
      }
      JsObject result = (JsObject) error.invoke(args);
      result.prototype = (JsObject) proto;
      return result;
    } else if (fn instanceof Builtin b) {
      if (b == objectConstructor && fn != newTarget) value = new JsObject(this, objectPrototype);
      else if (fn != newTarget && binary != null && binary.isBufferConstructor(b))
        return b.construct.apply(newTarget, args);
      else if (b.construct instanceof TargetConstructor) return b.construct.apply(newTarget, args);
      else if (b.construct != null) value = b.construct.apply(UNDEFINED, args);
      else if (b == arrayConstructor || b == objectConstructor)
        value = b.body.apply(UNDEFINED, args);
      else if (b == promiseConstructor)
        value = PromiseBuiltins.constructPromise(this, arg(args, 0));
      else if (b.get("prototype") == iteratorPrototype
          && iteratorPrototype != null
          && fn != newTarget) value = new JsObject(this, functionRealm(newTarget).iterators());
      else throw new GuestException("TypeError", "Invalid constructor");
    } else return constructWithTarget(fn, args, newTarget);
    if (fn == newTarget || !(value instanceof JsObject o)) return value;
    if (read(newTarget, "prototype") instanceof JsObject proto && o != proto) {
      for (JsObject a = proto; a != null; a = a.prototype)
        if (a == o) throw new GuestException("TypeError", "Prototype cycle");
      o.prototype = proto;
    } else {
      RuntimeRealm fallback = functionRealm(newTarget);
      if (fn == objectConstructor) o.prototype = fallback.objectPrototype;
      else if (value instanceof JsDate d) {
        d.prototype = fallback.intrinsicPrototype("Date");
      } else if (value instanceof KeyedCollection k) {
        k.prototype = fallback.intrinsicPrototype(k.intrinsicName());
      } else if (value instanceof DisposableStack stack) {
        stack.prototype = fallback.intrinsicPrototype(stack.intrinsicName());
      } else if (value instanceof RegExp regex) {
        RuntimeRealm realm = fallback;
        realm.regexes();
        regex.prototype = realm.regexPrototype;
      } else if (value instanceof Closure closure) {
        RuntimeRealm realm = fallback;
        closure.prototype =
            closure.code.async()
                ? GeneratorBuiltins.asyncPrototype(realm, closure.code.generator())
                : closure.code.generator()
                    ? GeneratorBuiltins.generatorFunctionPrototype(realm)
                    : realm.functionPrototype;
      } else if (fn == arrayConstructor && value instanceof JsObject array) {
        ArrayBuiltins.arrays(fallback);
        array.prototype = fallback.arrayPrototype;
      } else if (value instanceof DataView view) {
        view.prototype = TypedArrayBuiltins.prototypeFor(fallback.binaryData(), view);
      } else if (value instanceof ErrorValue error) {
        RuntimeRealm realm = fallback;
        if (error.kind.equals("AggregateError")) {
          PromiseBuiltins.promises(realm);
          error.prototype = realm.aggregatePrototype;
        } else {
          ErrorBuiltins.errors(realm);
          error.prototype = realm.errorPrototypes.get(error.kind);
        }
      } else if (FinalizationRegistry.isRegistry(o)) {
        o.prototype = fallback.finalizers().prototype;
      } else if (value instanceof WeakTarget target) {
        target.prototype = WeakRefBuiltins.weakRefs(fallback);
      } else if (value instanceof Box wrapper) {
        wrapper.prototype =
            wrapper.value instanceof String
                ? fallback.stringPrototype
                : wrapper.value instanceof Boolean
                    ? fallback.booleanPrototype
                    : fallback.numberPrototype;
      } else if (value instanceof Promise promise) {
        PromiseBuiltins.promises(fallback);
        promise.prototype = fallback.promisePrototype;
      } else if (value instanceof OptionalLibraries.Localized formatted) {
        o.prototype = fallback.international().prototype(formatted.kind());
      } else if (value instanceof Shadow shadow) {
        shadow.prototype = ShadowRealmBuiltins.shadowRealms(fallback);
      }
    }
    if (fn != newTarget && value instanceof DataView v && !(v instanceof TypedArray))
      v.revalidateConstruction();
    return value;
  }

  private Object constructUser(Object fn, Object... args) {
    return constructWithTarget(fn, args, null);
  }

  private Object constructWithTarget(Object fn, Object[] args, JsObject target) {
    if (!(fn instanceof Closure c)
        || c.method
        || c.code.async()
        || c.code.generator()
        || c.code.arrow()) throw new GuestException("TypeError", "Expected constructor");
    return boundary(
        () -> {
          Frame called = frame(fn, args, Frame.DISCARD);
          prepareConstruction(called, args, target == null ? c : target);
          return execute(called);
        });
  }

  public Object arrayOf(Object ctor, Object[] args) {
    if (!(ctor instanceof JsObject c) || !constructor(c) || c == arrayConstructor)
      return elements(args);
    JsObject target = requireObject(constructReflect(c, new Object[] {(double) args.length}, c));
    for (int i = 0; i < args.length; i++) createIndex(target, i, args[i]);
    ObjectBuiltins.assign(this, target, "length", (double) args.length);
    return target;
  }

  public JsObject aggregatePrototype;

  private Object start(Frame f) {
    if (f.code.generator()) return GeneratorBuiltins.generator(this, f);
    if (!f.code.async()) return execute(f);
    Promise result = new Promise();
    runAsync(f, result);
    return result;
  }

  public void runAsync(Frame f, Promise result) {
    try {
      Object value = execute(f);
      if (f.yieldSlot < 0) {
        result.resolve(value, false);
        return;
      }
      int dest = f.yieldSlot;
      f.yieldSlot = -1;
      Promise awaited = resolved(value);
      awaited.observe(
          () -> {
            if (awaited.rejected) {
              if (!unwind(f, EMPTY, GuestException.guest(awaited.result))) {
                result.resolve(awaited.result, true);
                return;
              }
            } else f.regs[dest] = awaited.result;
            runAsync(f, result);
          });
    } catch (GuestException e) {
      reject(result, e);
    }
  }

  public JsObject generatorPrototype, syncGeneratorPrototype;
  public JsObject generatorFunctionPrototype,
      asyncFunctionPrototype,
      asyncGeneratorFunctionPrototype;

  public JsObject iteration(Object value, boolean done) {
    return Literal.iteration(this, value, done);
  }

  private final Thread owner = Thread.currentThread();

  public final JsObject stringPrototype = new JsObject(this, objectPrototype);

  public void method(JsObject obj, String name, int length, NativeBody body) {
    obj.properties.put(name, new Builtin(this, name, length, body));
    obj.setAttributes(name, PropertyAttributes.METHOD);
  }

  public Builtin objectConstructor;

  public JsObject requireObject(Object value) {
    if (!(value instanceof JsObject o)) throw new GuestException("TypeError", "Expected object");
    return o;
  }

  public List<Object> keys(JsObject o) {
    return JsProxy.keys(o);
  }

  public final class Box extends JsObject {
    public final Object value;

    Box(JsObject proto, Object value) {
      super(RuntimeRealm.this, proto);
      this.value = value;
      if (value instanceof String text) {
        properties.put("length", (double) text.length());
        setAttributes("length", PropertyAttributes.FIXED);
        for (int i = 0; i < text.length(); i++) {
          tick();
          String key = Values.integerString(i);
          properties.put(key, String.valueOf(text.charAt(i)));
          setAttributes(key, new PropertyAttributes(false, true, false));
        }
      }
    }
  }

  public final JsObject numberPrototype = new JsObject(this, objectPrototype),
      booleanPrototype = new JsObject(this, objectPrototype),
      symbolPrototype = new JsObject(this, objectPrototype);

  public JsObject box(Object v) {
    if (v instanceof JsObject o) return o;
    if (v == null || v == UNDEFINED) throw new GuestException("TypeError", "Nullish value");
    if (v instanceof String) StringBuiltins.strings(this);
    else if (v instanceof Symbol) SymbolBuiltins.symbols(this);
    else NumberBuiltins.numbers(this);
    return new Box(
        v instanceof String
            ? stringPrototype
            : v instanceof Boolean
                ? booleanPrototype
                : v instanceof BigInteger
                    ? bigIntPrototype
                    : v instanceof Symbol ? symbolPrototype : numberPrototype,
        v);
  }

  public void wrapper(Builtin ctor, JsObject proto, Object empty) {
    ctor.properties.put("prototype", proto);
    proto.properties.put("constructor", ctor);
    proto.setAttributes("constructor", PropertyAttributes.METHOD);
    ctor.construct = (self, args) -> box(ctor.body.apply(self, args));
    for (String name : List.of("valueOf", "toString"))
      method(
          proto,
          name,
          name.equals("toString") && empty instanceof Double ? 1 : 0,
          (self, a) -> {
            Object value =
                self == proto && !(empty instanceof Symbol)
                    ? empty
                    : self instanceof Box b ? b.value : self;
            if (!empty.getClass().isInstance(value))
              throw new GuestException("TypeError", "Incompatible receiver");
            if (name.equals("valueOf")) return value;
            if (value instanceof Double n && arg(a, 0) != UNDEFINED) {
              int radix = integer(a[0]);
              if (radix < 2 || radix > 36) throw new GuestException("RangeError", "Invalid radix");
              if (radix != 10 && n == n.longValue()) return Long.toString(n.longValue(), radix);
            }
            return display(value);
          });
  }

  private Map<Template, JsObject> templateSites;

  public void opTEMPLATE(Frame f) {
    var i = next(f);
    Template t = (Template) i.data();
    // Reusing a module body must not merge tagged template sites across instances.
    Map<Template, JsObject> sites;
    if (t.module()) {
      var origin = (Origin) f.env.resolve("@origin").value;
      if (origin.sites == null) origin.sites = new IdentityHashMap<>();
      sites = origin.sites;
    } else {
      if (templateSites == null) templateSites = new IdentityHashMap<>();
      sites = templateSites;
    }
    JsObject array = sites.get(t);
    if (array == null) {
      array = elements(t.cooked().toArray());
      JsObject raw = elements(t.raw().toArray());
      ObjectBuiltins.integrity(this, raw, true, false);
      array.properties.put("raw", raw);
      array.setAttributes("raw", PropertyAttributes.FIXED);
      ObjectBuiltins.integrity(this, array, true, false);
      sites.put(t, array);
    }
    f.regs[i.dest()] = array;
  }

  public Builtin intrinsicFunction, defaultHasInstance;
  // Optional Test262 instrumentation. Absent in normal realms.
  public String legacyHarnessForTests;
  public BooleanSupplier indirectEvalForTests;
  public BooleanSupplier legacyShadowForTests;
  public BooleanSupplier legacyDynamicForTests;

  public Builtin dynamicConstructor(boolean generator, boolean async) {
    Builtin functionConstructor =
        new Builtin(
            this,
            (async ? "Async" : "") + (generator ? "GeneratorFunction" : "Function"),
            1,
            (s, a) -> {
              StringJoiner params = new StringJoiner(",");
              for (int i = 0; i < a.length - 1; i++) params.add(string(a[i]));
              String body = a.length == 0 ? "" : string(a[a.length - 1]);
              Code code =
                  ScriptCompiler.dynamicFunction(
                      params.toString(),
                      body,
                      generator,
                      async,
                      legacyDynamicForTests != null && legacyDynamicForTests.getAsBoolean());
              Closure fn = new Closure(this, code, globals);
              fn.properties.put("name", "anonymous");
              if (!generator && !async) fn.get("prototype");
              return fn;
            });
    if (generator || async) functionConstructor.prototype = intrinsicFunction;
    functionConstructor.construct = functionConstructor.body;
    return functionConstructor;
  }

  public final JsObject arrayPrototype = new JsObject(this, objectPrototype, new ArrayMap());
  public Builtin arrayConstructor;

  public JsObject array(long size) {
    if (size < 0 || size > 4294967295L)
      throw new GuestException("RangeError", "Invalid array length");
    if (arrayConstructor == null) ArrayBuiltins.arrays(this);
    JsObject result = new JsObject(this, arrayPrototype, new ArrayMap());
    result.array = true;
    result.properties.put("length", (double) size);
    return result;
  }

  public JsObject elements(Object[] args) {
    JsObject result = array(args.length);
    for (int i = 0; i < args.length; i++) result.properties.put(Values.integerString(i), args[i]);
    return result;
  }

  public static final Symbol speciesKey = new Symbol("Symbol.species");

  public JsObject speciesArray(JsObject source, long length) {
    if (JsProxy.isArray(source)) {
      Object ctor = read(source, "constructor");
      if (ctor instanceof Builtin b && b.owner != this && b == b.owner.arrayConstructor)
        ctor = UNDEFINED;
      if (ctor instanceof JsObject object) {
        ctor = read(object, speciesKey);
        if (ctor == null) ctor = UNDEFINED;
      }
      if (ctor != UNDEFINED && ctor != arrayConstructor) {
        JsObject c = requireObject(ctor);
        if (!constructor(c)) throw new GuestException("TypeError", "Expected constructor");
        return requireObject(constructReflect(c, new Object[] {(double) length}, c));
      }
    }
    if (length > 4294967295L) throw new GuestException("RangeError", "Invalid array length");
    return array(length);
  }

  // Arrays whose elements need no lookup beyond their own storage: an ordinary extensible array
  // with default attributes and the original prototypes, neither of which has an index.
  public ArrayMap plainArray(Object value) {
    return value instanceof JsObject o
            && o.getClass() == JsObject.class
            && o.properties instanceof ArrayMap elements
            && o.flags == null
            && o.extensible
            && o.prototype == arrayPrototype
            && arrayPrototype.prototype == objectPrototype
            && objectPrototype.prototype == null
            && !((ArrayMap) arrayPrototype.properties).indexed()
            && !((IndexWatch) objectPrototype.properties).indexed()
        ? elements
        : null;
  }

  /** An own element that is plain data, or null if reading it needs the general path. */
  public static Object ownElement(JsObject o, long index) {
    return index < Integer.MAX_VALUE
            && o.getClass() == JsObject.class
            && o.properties instanceof ArrayMap elements
            && elements.at((int) index) instanceof Object item
            && !(item instanceof PropertyAccessor || item instanceof BindingCell)
        ? item
        : null;
  }

  public void createIndex(JsObject out, long index, Object value) {
    if (out.getClass() == JsObject.class
        && out.properties instanceof ArrayMap elements
        && out.flags == null
        && out.extensible
        && elements.appendAt(index, value)) return;
    String key = Values.integerString(index);
    if (out instanceof JsProxy proxy) {
      JsObject descriptor = new JsObject(this, objectPrototype);
      PropertyDescriptors.describeNumber(this, descriptor, value);
      if (!proxy.defineKey(this, key, descriptor))
        throw new GuestException("TypeError", "Cannot create array element");
      return;
    }
    if (out.properties.containsKey(key) ? !out.attributes(key).configurable() : !out.extensible)
      throw new GuestException("TypeError", "Cannot create array element");
    out.write(key, value);
    if (out.flags != null) out.flags.remove(key);
  }

  public long lengthOf(JsObject o) {
    return Math.clamp((long) number(read(o, "length")), 0L, 9007199254740991L);
  }

  public void removeIndex(JsObject source, long index) {
    String key = Values.integerString(index);
    if (source instanceof TypedArray typed && typed.validIndex(key)
        || !source.attributes(key).configurable())
      throw new GuestException("TypeError", "Nonconfigurable index");
    source.remove(key);
  }

  public void copyIndex(JsObject source, long from, JsObject target, long to, boolean holes) {
    tick();
    String key = Values.integerString(from);
    if (!holes) createIndex(target, to, read(source, key));
    else if (!source.has(key)) removeIndex(target, to);
    else ObjectBuiltins.assign(this, target, Values.integerString(to), read(source, key));
  }

  private JsObject stringIteratorPrototype, regexpIteratorPrototype;

  private static final class TextIterator extends JsObject {
    final boolean matches;
    final java.util.function.Supplier<JsObject> advance;

    TextIterator(
        RuntimeRealm r,
        JsObject proto,
        boolean matches,
        java.util.function.Supplier<JsObject> advance) {
      super(r, proto);
      this.matches = matches;
      this.advance = advance;
    }
  }

  public JsObject textIterator(boolean matches, java.util.function.Supplier<JsObject> advance) {
    JsObject proto = matches ? regexpIteratorPrototype : stringIteratorPrototype;
    if (proto == null) {
      proto = new JsObject(this, iterators());
      proto.properties.put(tagKey, matches ? "RegExp String Iterator" : "String Iterator");
      proto.setAttributes(tagKey, PropertyAttributes.INFO);
      method(
          proto,
          "next",
          0,
          (self, a) -> {
            if (!(self instanceof TextIterator it) || it.matches != matches)
              throw new GuestException("TypeError", "Invalid iterator receiver");
            return it.advance.get();
          });
      if (matches) regexpIteratorPrototype = proto;
      else stringIteratorPrototype = proto;
    }
    return new TextIterator(this, proto, matches, advance);
  }

  private JsObject arrayIteratorPrototype;
  private Object arrayIteratorNext;

  public boolean intrinsicArrayIteration(JsObject source, Object method) {
    return source.array
        && method == arrayValues
        && (arrayIteratorPrototype == null
            || arrayIteratorPrototype.properties.get("next") == arrayIteratorNext);
  }

  private final class ArrayIterator extends JsObject {
    final JsObject source;
    final String kind;
    long index;

    ArrayIterator(JsObject source, String kind) {
      super(RuntimeRealm.this, arrayIteratorPrototype);
      this.source = source;
      this.kind = kind;
    }

    JsObject advance() {
      if (index >= 0 && source instanceof TypedArray typed) typed.check();
      long i = index;
      if (i < 0 || i >= (source instanceof TypedArray t ? t.count() : lengthOf(source))) {
        index = -1;
        return iteration(UNDEFINED, true);
      }
      index = i + 1;
      if (kind.equals("keys")) return iteration((double) i, false);
      Object value = read(source, Values.integerString(i));
      return iteration(
          kind.equals("entries") ? elements(new Object[] {(double) i, value}) : value, false);
    }
  }

  public JsObject arrayIterator(Object self, String kind) {
    if (arrayIteratorPrototype == null) {
      arrayIteratorPrototype = new JsObject(this, iterators());
      arrayIteratorPrototype.properties.put(tagKey, "Array Iterator");
      arrayIteratorPrototype.setAttributes(tagKey, PropertyAttributes.INFO);
      method(
          arrayIteratorPrototype,
          "next",
          0,
          (receiver, args) -> {
            if (!(receiver instanceof ArrayIterator it))
              throw new GuestException("TypeError", "Expected array iterator");
            return it.advance();
          });
      arrayIteratorNext = arrayIteratorPrototype.properties.get("next");
    }
    return new ArrayIterator(box(self), kind);
  }

  public Builtin arrayValues;
  public Builtin arrayToString;

  public final JsObject bigIntPrototype = new JsObject(this, objectPrototype);

  public boolean numbersReady, stringsReady, symbolsReady;

  public static int int32(double x) {
    return (int) (long) (x % 4294967296d);
  }

  public static double half(double x) {
    double magnitude = Math.abs(x);
    if (magnitude >= 65520) return Math.copySign(Double.POSITIVE_INFINITY, x);
    double step = Math.scalb(1d, Math.max(-14, Math.getExponent(magnitude)) - 10);
    return Math.rint(x / step) * step;
  }

  private Builtin evalFunction;

  private Object evaluate(Object source, Frame caller) {
    if (!(source instanceof String text)) return source;
    return boundary(
        () -> {
          ScriptCompiler parser =
              new ScriptCompiler(
                  text,
                  false,
                  caller == null
                      ? indirectEvalForTests != null && indirectEvalForTests.getAsBoolean()
                      : caller.code.legacyForTests()
                          || legacyHarnessForTests != null
                              && caller.code.span() != null
                              && caller.code.span().source() == legacyHarnessForTests);
          if (caller != null) {
            Set<String> privateNames = new HashSet<>();
            for (Environment e = caller.env; e != null; e = e.parent)
              for (var entry : e.cells.entrySet())
                if (entry.getKey().startsWith("#") && entry.getValue().value instanceof Brand)
                  privateNames.add(entry.getKey());
            parser.evalContext(privateNames, caller.code.classInitializer());
          }
          if (caller != null) {
            parser.directFunctionEval = caller.newTarget != null;
            parser.allowSuperProperty = caller.home() != null;
            parser.allowSuperCall = caller.receiver instanceof DerivedThis;
          }
          Code code = parser.compile();
          Environment parent = caller == null ? globals : caller.env;
          boolean persist =
              code.legacyForTests()
                  && ((Map<?, ?>) code.instructions().getFirst().data())
                      .values().stream().allMatch(v -> ((Binding) v).function() != null);
          Environment scope = persist ? parent : new Environment(parent);
          Frame frame = new Frame(code, scope, Frame.SCRIPT);
          if (caller != null) frame.newTarget = caller.newTarget;
          frame.evalHome = caller == null ? null : caller.home();
          frame.receiver = caller == null ? globalObject : caller.receiver;
          frame.pc = 1;
          enter(frame, code.instructions().getFirst());
          return execute(frame);
        });
  }

  public int bufferLimit = BinaryData.MAX;
  private BinaryData binary;
  public long blockDeadline;

  public JsObject sharedBuffer(BinaryData.Shared memory) {
    return binaryData().wrap(memory);
  }

  public BinaryData binaryData() {
    if (binary == null) binary = new BinaryData(this);
    return binary;
  }

  public final Environment globals = new Environment(null);
  private final long budget, cleanupSteps;
  public int nesting;
  private boolean retired;

  public static final long DEFAULT_BUDGET = 1_000_000;
  public final ModuleResolver configuredModules;
  private final boolean reuseModules;
  private ModuleGraph instances;

  private ModuleGraph graph(ModuleResolver resolver) {
    if (!reuseModules || resolver != configuredModules) return new ModuleGraph(this, resolver);
    if (instances == null) instances = new ModuleGraph(this, resolver, true);
    return instances;
  }

  public void clearModules() {
    check();
    instances = null;
    if (commonJS != null) enableCommonJS();
  }

  public CommonJS commonJS;

  public void enableCommonJS() {
    var resolver = modules();
    commonJS =
        new CommonJS(this, reuseModules ? graph(resolver) : new ModuleGraph(this, resolver, true));
  }

  public void executeCommonJS(
      Code code,
      Origin origin,
      JsObject exports,
      Builtin require,
      JsObject module,
      String directory) {
    var env = new Environment(globals);
    env.cells.put("@origin", new BindingCell(true, origin));
    invokeCallback(
        new Closure(this, code, env), exports, exports, require, module, origin.id, directory);
  }

  public Object callExport(Object exports, String name, Object[] arguments) {
    return boundary(
        () -> {
          var object = requireObject(importValue(exports));
          boolean member = object.owns(name);
          boolean direct = !member && name.equals("default") && typeOf(object).equals("function");
          Object target = member ? read(object, name) : direct ? object : UNDEFINED;
          return invokeExport(target, direct ? UNDEFINED : object, name, arguments);
        });
  }

  public Object invokeExport(Object target, Object receiver, String name, Object[] arguments) {
    if (!typeOf(target).equals("function"))
      throw new GuestException("TypeError", "Expected callable export " + name);
    Object[] args = new Object[arguments.length];
    for (int i = 0; i < args.length; i++) args[i] = importValue(arguments[i]);
    if (target instanceof HostFunction host && !(target instanceof JsObject))
      return invokeHost(host, args);
    return invokeCallback(target, receiver, args);
  }

  public ModuleResolver modules() {
    return configuredModules == null ? id -> null : configuredModules;
  }

  public RuntimeRealm() {
    this(DEFAULT_BUDGET);
  }

  public RuntimeRealm(long budget) {
    this(budget, ExecutionMode.TIERED);
  }

  public ErrorConstructor baseError, suppressedError, typeErrorConstructor;
  public Map<String, JsObject> errorPrototypes;

  public Object suppress(Object newer, Object older) {
    ErrorBuiltins.errors(this);
    return suppressedError.invoke(newer, older);
  }

  // WeakRef targets are kept alive through the current job checkpoint.
  private FinalizationRegistry finalizers;

  private FinalizationRegistry finalizers() {
    if (finalizers == null) finalizers = new FinalizationRegistry(this);
    return finalizers;
  }

  public Set<Object> keptTargets;

  public static final class WeakTarget extends JsObject {
    public final java.lang.ref.WeakReference<Object> ref;

    public WeakTarget(RuntimeRealm realm, JsObject prototype, Object value) {
      super(realm, prototype);
      ref = new java.lang.ref.WeakReference<>(value);
    }
  }

  public JsObject weakRefPrototype;

  public RuntimeRealm(long budget, ExecutionMode execution) {
    this(budget, 0, execution, null, false);
  }

  public RuntimeRealm(
      long budget,
      long cleanupSteps,
      ExecutionMode execution,
      ModuleResolver configuredModules,
      boolean reuseModules) {
    this.configuredModules =
        reuseModules && configuredModules == null ? id -> null : configuredModules;
    this.reuseModules = reuseModules;
    this.execution = Objects.requireNonNull(execution);
    if (budget < 1 || cleanupSteps < 0 || cleanupSteps >= budget)
      throw new IllegalArgumentException("Expected 0 <= cleanupSteps < budget");
    this.budget = budget;
    this.cleanupSteps = cleanupSteps;
    defer(
        "Error ReferenceError SyntaxError TypeError RangeError EvalError URIError"
            + " SuppressedError",
        () -> ErrorBuiltins.errors(this));
    defer("DisposableStack AsyncDisposableStack", () -> DisposableStack.install(this));
    ObjectBuiltins.objects(this);
    defer(
        "BigInt Number isNaN isFinite Boolean parseInt parseFloat",
        () -> NumberBuiltins.numbers(this));
    defer("Math", () -> JsMath.install(this));
    defer(
        "escape unescape encodeURI decodeURI encodeURIComponent decodeURIComponent",
        () -> GlobalFunctions.install(this));
    defer("Array", () -> ArrayBuiltins.arrays(this));
    defer("String", () -> StringBuiltins.strings(this));
    defer("Promise AggregateError", () -> PromiseBuiltins.promises(this));
    evalFunction = new Builtin(this, "eval", 1, (self, args) -> evaluate(arg(args, 0), null));
    BindingCell evalCell = new BindingCell(false, evalFunction);
    evalCell.intrinsic = evalCell.variable = true;
    globals.cells.put("eval", evalCell);
    bindingsChanged();
    globalObject.properties.put("eval", evalCell);
    globalObject.setAttributes("eval", PropertyAttributes.METHOD);
    bind("globalThis", globalObject);
    bind("undefined", UNDEFINED);
    bind("NaN", Double.NaN);
    defer("Symbol", () -> SymbolBuiltins.symbols(this));
    defer("Iterator", this::iterators);
    for (String name : List.of("Map", "WeakMap", "Set", "WeakSet"))
      defer(name, () -> KeyedCollection.install(this, name));
    defer("ShadowRealm", () -> ShadowRealmBuiltins.shadowRealms(this));
    defer("WeakRef", () -> WeakRefBuiltins.weakRefs(this));
    defer("FinalizationRegistry", this::finalizers);
    defer("Proxy Reflect", () -> JsProxy.install(this));
    defer("JSON", () -> JSON.install(this));
    if (OptionalLibraries.INTL != null) defer("Intl", this::international);
    if (OptionalLibraries.TEMPORAL != null) defer("Temporal", this::temporal);
    defer("RegExp", this::regexes);
    defer("Date", () -> JsDate.install(this));
    bind("Infinity", Double.POSITIVE_INFINITY);
    for (String id : List.of("undefined", "NaN", "Infinity")) {
      globalObject.setAttributes(id, PropertyAttributes.FIXED);
      globals.cells.get(id).variable = true;
    }
    defer(
        "ArrayBuffer SharedArrayBuffer DataView Int8Array Uint8Array Uint8ClampedArray Int16Array"
            + " Uint16Array Int32Array Uint32Array Float16Array Float32Array Float64Array"
            + " BigInt64Array BigUint64Array Atomics",
        this::binaryData);
  }

  public OptionalLibraries.Dates temporal;

  public OptionalLibraries.Dates temporal() {
    if (temporal == null) temporal = OptionalLibraries.TEMPORAL.create(this);
    return temporal;
  }

  public OptionalLibraries.Locales international;

  public OptionalLibraries.Locales international() {
    if (international == null) international = OptionalLibraries.INTL.create(this);
    return international;
  }

  void defer(String names, Runnable init) {
    var group = new LazyBinding(init);
    if (names.indexOf(32) < 0) bind(names, group);
    else for (String name : names.split(" ")) bind(name, group);
  }

  public void install(String name, Object value) {
    BindingCell cell = globals.cells.get(name);
    if (cell != null && cell.value instanceof LazyBinding) cell.value = value;
  }

  public void check() {
    if (owner != Thread.currentThread()) throw new IllegalStateException("Wrong owner thread");
    if (retired) throw new GuestException("Cancelled", "Realm retired");
  }

  // Lightweight host callbacks have no object owner. Only explicitly exported callbacks
  // can return through the public value API, including as arguments of a native function.
  private IdentityHashMap<HostFunction, Boolean> exportedCallbacks;

  private void checkCallback(HostFunction callback) {
    if (callback instanceof JsObject object && object.owner != this)
      throw new IllegalArgumentException("Foreign callback");
  }

  private void registerCallback(HostFunction callback) {
    if (exportedCallbacks == null) exportedCallbacks = new IdentityHashMap<>(2);
    exportedCallbacks.put(callback, Boolean.TRUE);
  }

  private boolean exportedCallback(Object value) {
    return value instanceof HostFunction
        && exportedCallbacks != null
        && exportedCallbacks.containsKey(value);
  }

  public void export(String name, HostFunction host) {
    checkCallback(host);
    bind(name, Objects.requireNonNull(host));
    registerCallback(host);
  }

  public void numericFunction(String name, DoubleUnaryOperator callback) {
    // Compiled code calls the NumericUnary directly, bypassing the function object.
    Objects.requireNonNull(name);
    Objects.requireNonNull(callback);
    DoubleUnaryOperator target = callback;
    if (interrupted != null)
      target =
          x -> {
            var previous = beforeCallback();
            try {
              return callback.applyAsDouble(x);
            } finally {
              afterCallback(previous);
            }
          };
    check();
    if (globals.cells.containsKey(name) || globalObject.owns(name))
      throw new IllegalArgumentException("Already defined " + name);
    installGlobal(name, new Builtin(this, name, 1, new NumericUnary(target)));
  }

  public Map<String, Symbol> symbolRegistry;

  public Map<String, Symbol> symbolRegistry() {
    if (symbolRegistry == null) symbolRegistry = new HashMap<>();
    return symbolRegistry;
  }

  public String scriptId;
  private ModuleResolver scriptResolver;
  public JsObject shadowPrototype;
  private Frame shadowCaller;

  public static final class Shadow extends JsObject {
    public final RuntimeRealm child;
    public final ModuleGraph graph;

    public Shadow(RuntimeRealm parent, JsObject proto) {
      super(parent, proto);
      child =
          new RuntimeRealm(
              parent.budget,
              parent.cleanupSteps,
              parent.execution,
              parent.configuredModules,
              false);
      child.interrupted = parent.interrupted;
      child.symbolRegistry = parent.symbolRegistry();
      var site = parent.shadowCaller == null ? null : parent.shadowCaller.env.find("@origin");
      var origin = site == null ? null : (Origin) site.value;
      child.scriptResolver = origin == null ? parent.scriptResolver : origin.graph.resolver();
      child.scriptId = origin == null ? parent.scriptId : origin.id;
      graph = child.scriptResolver == null ? null : new ModuleGraph(child, child.scriptResolver);
    }
  }

  // Package-private hook for isolated Test262 diagnostics. No public configuration.
  public java.util.function.BiPredicate<String, Code> globalEvalForTests;

  private RuntimeRealm family = this;

  public boolean related(RuntimeRealm realm) {
    return family == realm.family;
  }

  public JsObject createRelatedRealm() {
    check();
    RuntimeRealm child = new RuntimeRealm(budget, cleanupSteps, execution, null, false);
    child.legacyDynamicForTests = legacyDynamicForTests;
    child.globalEvalForTests = globalEvalForTests;
    child.indirectEvalForTests = indirectEvalForTests;
    child.family = family;
    child.namespaceWithAgent(
        "$262",
        Map.of(
            "createRealm",
            a -> child.createRelatedRealm(),
            "detachArrayBuffer",
            a -> BinaryData.detach(arg(a, 0)),
            "evalScript",
            a -> child.run(new ScriptCompiler(string(arg(a, 0))).compile())),
        null);
    child.symbolRegistry = symbolRegistry();
    JsObject record = new JsObject(this, objectPrototype);
    record.write("global", child.globalObject);
    child.method(
        record,
        "evalScript",
        1,
        (self, args) -> child.run(new ScriptCompiler(string(arg(args, 0))).compile()));
    return record;
  }

  private Object callRelated(JsObject fn, Object receiver, Object[] args, boolean construct) {
    return callRelated(fn, receiver, args, construct ? fn : null);
  }

  private Object callRelated(JsObject fn, Object receiver, Object[] args, JsObject newTarget) {
    boolean construct = newTarget != null;
    RuntimeRealm target = fn.owner;
    if (target.family != family) throw new GuestException("TypeError", "Unrelated realm");
    target.check();
    if (construct && !target.constructor(fn))
      throw new GuestException("TypeError", "Not a constructor");
    // Nested realm calls share the caller's remaining steps and nesting limit,
    // including callbacks that re-enter a suspended realm.
    int suspended = target.nesting;
    target.nesting = nesting;
    target.inheritSteps(this);
    try {
      if (construct) return target.boundary(() -> target.constructReflect(fn, args, newTarget));
      return target.invokeCallback(fn, receiver, args);
    } catch (GuestException e) {
      if (e.kind() == JsException.Kind.CANCELLED) cancel();
      if (e.thrown == e && !(construct && e.failedConstructor == fn)) {
        BindingCell cell = target.globals.cells.get(e.kind().jsName());
        if (cell != null && cell.get() instanceof ErrorConstructor ctor)
          e.thrown = ctor.invoke(e.getMessage());
      }
      throw e;
    } finally {
      inheritSteps(target);
      target.nesting = suspended;
    }
  }

  public NativeDefinition.Registry nativeBindings;

  public NativeDefinition.Registry nativeBindings() {
    check();
    if (nativeBindings == null) nativeBindings = NativeDefinition.FACTORY.createRegistry(this);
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
    if (globalObject.has(name)) throw new IllegalArgumentException("Already defined " + name);
    bind(name, registry.global(module));
    return this;
  }

  /** Check the complete set before publishing any binding. Inherited names may be shadowed. */
  public void installGlobals(NativeModule module) {
    var exports = nativeExports(module);
    for (var name : exports.keySet()) {
      if (globals.cells.containsKey(name) || globalObject.owns(name))
        throw new IllegalArgumentException("Already defined " + name);
    }
    exports.forEach(this::installGlobal);
  }

  private void installGlobal(String name, Object value) {
    var binding = new BindingCell(true, value);
    globals.cells.put(name, binding);
    bindingsChanged();
    globalObject.putOwn(name, binding);
    globalObject.setAttributes(name, PropertyAttributes.FIXED);
  }

  public Builtin sourceConstructor;
  private JsObject moduleSourcePrototype;

  public final class ModuleSourceObject extends JsObject {
    public ModuleSourceObject() {
      super(RuntimeRealm.this, moduleSourcePrototype);
    }
  }

  public Builtin sourceConstructor() {
    if (sourceConstructor == null) {
      sourceConstructor =
          new Builtin(
              this,
              "AbstractModuleSource",
              0,
              (self, args) -> {
                throw new GuestException("TypeError", "Abstract module source");
              });
      JsObject proto = new JsObject(this, objectPrototype);
      proto.properties.put("constructor", sourceConstructor);
      proto.setAttributes("constructor", PropertyAttributes.METHOD);
      proto.properties.put(
          tagKey,
          new PropertyAccessor(
              new Builtin(
                  this,
                  "get [Symbol.toStringTag]",
                  0,
                  (s, a) -> s instanceof ModuleSourceObject ? "ModuleSource" : UNDEFINED),
              null));
      proto.setAttributes(tagKey, PropertyAttributes.INFO);
      moduleSourcePrototype = new JsObject(this, proto);
      sourceConstructor.properties.put("prototype", proto);
    }
    return sourceConstructor;
  }

  public void namespaceWithAgent(String name, Map<String, HostFunction> methods, JsObject agent) {
    Map<String, Object> entries = new HashMap<>(methods);
    if (agent != null) entries.put("agent", agent);
    entries.put("IsHTMLDDA", new Builtin(this, "", 0, HTML_DDA));
    entries.put("AbstractModuleSource", sourceConstructor());
    // Test262 installs its host namespace as a writable global var.
    BindingCell cell = new BindingCell(false, new HostNamespace(Map.copyOf(entries)));
    cell.variable = true;
    if (globals.cells.putIfAbsent(name, cell) != null) throw new IllegalArgumentException(name);
    bindingsChanged();
    globalObject.properties.put(name, cell);
  }

  public void bind(String name, Object value) {
    check();
    boolean intrinsic =
        name.equals("globalThis")
            || value instanceof LazyBinding
            || value instanceof Builtin
            || value instanceof ErrorConstructor;
    BindingCell cell = new BindingCell(!intrinsic, value);
    cell.intrinsic = cell.variable = intrinsic;
    if (intrinsic) globalObject.setAttributes(name, PropertyAttributes.METHOD);
    if (globals.cells.putIfAbsent(name, cell) != null) throw new IllegalArgumentException(name);
    bindingsChanged();
    globalObject.properties.put(name, globals.cells.get(name));
  }

  private void begin() {
    check();
    if (nesting == 0) {
      if (interrupted == null) remaining = budget - cleanupSteps;
      else {
        remaining = 0;
        laterSlices = budget - cleanupSteps;
      }
    }
    if (nesting >= 48) cancel();
    nesting++;
  }

  public <T> T boundary(Supplier<T> action) {
    begin();
    try {
      T v = action.get();
      check();
      return v;
    } catch (HostAbort abort) {
      throw propagateAbort(abort);
    } finally {
      nesting--;
    }
  }

  private HostAbort propagateAbort(HostAbort signal) {
    if (nesting == 1) retire();
    return unwindAbort(signal);
  }

  private void retire() {
    retired = true;
    jobs.clear();
    unhandled = null;
  }

  public void cancel() {
    retire();
    throw new GuestException("Cancelled", "Execution limit exceeded");
  }

  @SuppressWarnings("unchecked")
  public void enter(Frame f, Instruction instruction) {
    var bindings = (Map<String, Binding>) instruction.data();
    boolean parameterBody = instruction.left() != 0;
    boolean instantiateVars =
        (parameterBody || f.pc == 1 && instruction.right() == 0) && !f.code.vars().isEmpty();
    if (bindings.isEmpty() && !instantiateVars) return;
    // Bindings added to an environment that already exists can shadow cached lookups.
    if (f.pc != 1) f.env = new Environment(f.env);
    else bindingsChanged();
    boolean global = f.env.cells == globals.cells;
    for (var entry : bindings.entrySet()) {
      String name = entry.getKey();
      var existing = f.env.cells.get(name);
      if (global) {
        boolean function = entry.getValue().function() != null;
        if (function && !globalObject.extensible && !globalObject.properties.containsKey(name))
          throw new GuestException(
              "TypeError", "Nonextensible global object", GuestException.Origin.GLOBAL_DECLARATION);
        if (globalObject.properties.containsKey(name)) {
          PropertyAttributes flags = globalObject.attributes(name);
          if (!flags.configurable() && (!function || !flags.writable() || !flags.enumerable()))
            throw new GuestException(
                function ? "TypeError" : "SyntaxError",
                "Restricted global " + name,
                GuestException.Origin.GLOBAL_DECLARATION);
        }
        if (existing != null && existing.intrinsic) {
          existing.get();
          continue;
        }
      }
      if (existing != null && !(entry.getValue().function() != null && existing.variable))
        throw new GuestException("SyntaxError", "Duplicate " + entry.getKey());
    }
    if (instantiateVars) {
      for (String id : f.code.vars()) {
        var prior = f.env.cells.get(id);
        if (global && !globalObject.extensible && !globalObject.properties.containsKey(id))
          throw new GuestException(
              "TypeError", "Nonextensible global object", GuestException.Origin.GLOBAL_DECLARATION);
        if (global && prior != null && !prior.variable)
          throw new GuestException("SyntaxError", "Duplicate " + id);
      }
      for (String id : f.code.vars()) {
        BindingCell variable =
            f.env.cells.computeIfAbsent(id, k -> new BindingCell(false, UNDEFINED));
        if (parameterBody) {
          BindingCell parameter = f.env.parent.cells.get(id);
          if (parameter != null) variable.value = parameter.value;
        }
        variable.variable = true;
        if (global) {
          if (!globalObject.properties.containsKey(id)) {
            globalObject.properties.put(id, variable);
            globalObject.setAttributes(
                id, new PropertyAttributes(true, true, f.code.legacyForTests()));
          }
        }
      }
    }
    for (var entry : bindings.entrySet()) {
      Binding binding = entry.getValue();
      if (entry.getKey().startsWith("#")) {
        f.env.cells.put(entry.getKey(), new BindingCell(true, new Brand()));
        continue;
      }
      Object v = binding.function() == null ? EMPTY : new Closure(this, binding.function(), f.env);
      if (v instanceof Closure fn)
        fn.properties.put("name", entry.getKey().equals("*default*") ? "default" : entry.getKey());
      var cell = new BindingCell(binding.constant(), v);
      cell.variable = binding.function() != null;
      f.env.cells.put(entry.getKey(), cell);
      if (global && cell.variable) {
        globalObject.properties.put(entry.getKey(), cell);
        globalObject.setAttributes(entry.getKey(), new PropertyAttributes(true, true, false));
      }
    }
  }

  public record ModuleEdge(ModuleInstance target, boolean deferred) {}

  public record ImportRef(ModuleInstance module, String name) {}

  public static final BindingCell AMBIGUOUS = new BindingCell(true, EMPTY);

  private ModuleCodeCache moduleCode;

  public void shareModuleCode(ModuleCodeCache.Store store) {
    moduleCode = new ModuleCodeCache(store);
  }

  public ModuleCodeCache moduleCode() {
    if (moduleCode == null) moduleCode = new ModuleCodeCache();
    return moduleCode;
  }

  public long moduleCodeHits() {
    check();
    return moduleCode == null ? 0 : moduleCode.hits();
  }

  /** Link a graph supplied by the host. No file or network access is implicit. */
  public Map<String, Object> runModule(String entry, ModuleResolver resolver) {
    return runModule(entry, null, resolver);
  }

  public Map<String, Object> runModule(String entry, ModuleCode compiled, ModuleResolver resolver) {
    check();
    try (var _ = new ScriptScope(entry, resolver)) {
      var graph = compiled == null ? graph(resolver) : new ModuleGraph(this, resolver);
      return ModuleLoader.runGraph(this, entry, compiled, graph);
    }
  }

  // Capture only the previous origin. This scope stays local to each Java
  // entry, including on reentry, without wrapping hot module loads in a lambda.
  private final class ScriptScope implements AutoCloseable {
    private final String previousId = scriptId;
    private final ModuleResolver previousResolver = scriptResolver;

    ScriptScope(String id, ModuleResolver resolver) {
      scriptId = id;
      scriptResolver = resolver;
    }

    @Override
    public void close() {
      scriptId = previousId;
      scriptResolver = previousResolver;
    }
  }

  public record DataModule(String id, String type) {}

  // The host entry point alone pumps jobs. An import job must never drain
  // unrelated jobs recursively while its own dependency is suspended.
  public final class Origin {
    final ModuleGraph graph;
    final String id;
    private Map<Template, JsObject> sites;
    final JsObject meta = new JsObject(RuntimeRealm.this, null);

    final boolean commonJS;

    public Origin(ModuleGraph graph, String id) {
      this(graph, id, false);
    }

    public Origin(ModuleGraph graph, String id, boolean commonJS) {
      this.commonJS = commonJS;
      this.graph = graph;
      this.id = id;
      meta.write("url", id);
    }
  }

  public void opIMPORT(Frame f) {
    var i = next(f);
    BindingCell cell = f.env.find("@origin");
    Origin origin = cell == null ? null : (Origin) cell.value;
    if (i.data().equals("meta")) {
      if (origin == null) throw new GuestException("SyntaxError", "Missing module context");
      f.regs[i.dest()] = origin.meta;
      return;
    }
    Promise p = new Promise();
    f.regs[i.dest()] = p;
    try {
      String spec = string(f.regs[i.left()]);
      Map<String, String> options = Map.of();
      if (i.right() >= 0 && f.regs[i.right()] != UNDEFINED) {
        JsObject opts = requireObject(f.regs[i.right()]);
        Object attributes = read(opts, "with");
        if (attributes != UNDEFINED) {
          JsObject attrs = requireObject(attributes);
          options = new LinkedHashMap<>();
          for (String key : attrs.ownNames()) {
            if (!attrs.enumerable(key)) continue;
            if (!(read(attrs, key) instanceof String attr))
              throw new GuestException("TypeError", "Invalid import attribute");
            options.put(key, attr);
          }
        }
      }
      Kind kind =
          switch ((String) i.data()) {
            case "source" -> Kind.DYNAMIC_SOURCE_IMPORT;
            case "defer" -> Kind.DYNAMIC_DEFERRED_IMPORT;
            default -> Kind.DYNAMIC_IMPORT;
          };
      var request = new Request(origin == null ? null : origin.id, spec, kind, options);
      jobs.addLast(
          () -> {
            try {
              if (origin == null) throw new GuestException("TypeError", "No module resolver");
              var input = origin.graph.resolve(request);
              if (kind == Kind.DYNAMIC_SOURCE_IMPORT) {
                p.resolve(origin.graph.sourceBinding(input).get(), false);
                return;
              }
              boolean deferred = kind == Kind.DYNAMIC_DEFERRED_IMPORT;
              if (request.type() == null) {
                origin.graph.importNamespace(input, p, deferred);
                return;
              }
              ModuleInstance module = origin.graph.dataModule(input, request.type());
              p.resolve(deferred ? module.deferredNamespace() : module.namespace(), false);
            } catch (GuestException e) {
              reject(
                  p,
                  e.kind() == JsException.Kind.RESOLUTION
                      ? new GuestException("TypeError", e.getMessage())
                      : e);
            } catch (java.nio.file.InvalidPathException e) {
              reject(p, new GuestException("TypeError", "Invalid module path"));
            }
          });
    } catch (GuestException e) {
      reject(p, e);
    }
  }

  public static boolean isTypeScript(String id) {
    return id.endsWith(".ts") || id.endsWith(".mts") || id.endsWith(".cts");
  }

  /** Execute a file, resolving explicit relative module paths inside its directory. */
  public Object run(Path file) throws IOException {
    check();
    var cache = DiskCodeCache.open();
    try {
      return ScopedValue.where(DiskCodeCache.ACTIVE, cache).call(() -> runFile(file));
    } finally {
      cacheHitsOnDisk += cache.hits();
      cacheMissesOnDisk += cache.misses();
    }
  }

  private long cacheHitsOnDisk, cacheMissesOnDisk;

  public long diskCacheHits() {
    check();
    return cacheHitsOnDisk;
  }

  public long diskCacheMisses() {
    check();
    return cacheMissesOnDisk;
  }

  private Object runFile(Path file) throws IOException {
    Path path = file.toRealPath();
    String id = path.toString();
    var resolver = new ModulePaths.FileEntry(this, path);
    String source = resolver.source(id);
    if (!id.endsWith(".mts") && !id.endsWith(".mjs")) {
      ScriptCompiler parser = null;
      Code script = null;
      try {
        parser = new ScriptCompiler(source, isTypeScript(id));
        script = parser.compile();
      } catch (GuestException e) {
        if (parser == null || !parser.moduleSyntax) throw e.inSource(id, source, false);
      }
      if (script != null) return runScript(script, parser.dynamicImport, id, resolver);
    }
    try (var _ = new ScriptScope(id, resolver)) {
      resolver.runModule(this);
      return UNDEFINED;
    }
  }

  public Object run(Code script, boolean dynamicImport, String id, ModuleResolver resolver) {
    check();
    ModuleAccess.suppliedEntry(this, resolver, id);
    return runScript(script, dynamicImport, id, resolver);
  }

  private Object runScript(Code script, boolean dynamicImport, String id, ModuleResolver resolver) {
    try (var _ = new ScriptScope(id, resolver)) {
      if (!dynamicImport && trace == null) return run(script);
      return boundary(
          () -> {
            // Each script captures its own resolver, while global declarations
            // remain visible to other scripts and indirect eval in this realm.
            Environment origin = new Environment(null);
            origin.cells.put("@origin", new BindingCell(true, new Origin(graph(resolver), id)));
            Environment env = new Environment(origin, globals.cells);
            Frame f = new Frame(script, env, Frame.SCRIPT);
            f.receiver = globalObject;
            return execute(f);
          });
    }
  }

  public Object evaluateCommand(String source, String id) {
    check();
    var resolver = modules();
    ModuleAccess.suppliedEntry(this, resolver, id);
    Code script;
    try {
      script = new ScriptCompiler(source).compile();
    } catch (GuestException e) {
      throw e.inSource(id, source, false);
    }
    return boundary(
        () -> {
          var env = new Environment(globals);
          env.cells.put("@origin", new BindingCell(true, new Origin(graph(resolver), id)));
          var frame = new Frame(script, env, Frame.SCRIPT);
          frame.receiver = globalObject;
          return execute(frame);
        });
  }

  public Object run(Code script) {
    return boundary(
        () -> {
          Frame scriptFrame = new Frame(script, globals, Frame.SCRIPT);
          scriptFrame.receiver = globalObject;
          return execute(scriptFrame);
        });
  }

  // Avoid constructing a varargs array once a numeric entry point has been linked.
  // Other arguments still take the normal path, including all guest coercions.
  public Object call(Object function, Object x) {
    NumericCompiler code = linkedNumeric(function, 1, x, null);
    if (code == null) return callOne(function, x);
    return Values.boxedNumber(invokeNumeric(code, ((Number) x).doubleValue(), 0));
  }

  public Object call(Object function, Object x, Object y) {
    NumericCompiler code = linkedNumeric(function, 2, x, y);
    if (code == null) return callTwo(function, x, y);
    return Values.boxedNumber(
        invokeNumeric(code, ((Number) x).doubleValue(), ((Number) y).doubleValue()));
  }

  private Object callOne(Object fn, Object x) {
    if (fn instanceof Closure c
        && c.owner == this
        && c.idleCall != null
        && c.code.params().size() == 1) return reuseCall(c, x, null);
    return call(fn, new Object[] {x});
  }

  private Object callTwo(Object fn, Object x, Object y) {
    if (fn instanceof Closure c
        && c.owner == this
        && c.idleCall != null
        && c.code.params().size() == 2) return reuseCall(c, x, y);
    return call(fn, new Object[] {x, y});
  }

  // Detach before importing arguments. Even a Java Number conversion can reenter the realm.
  // Failed calls discard their activation, as do calls with suspended or captured locals.
  private Object reuseCall(Closure c, Object x, Object y) {
    begin();
    try {
      Frame f = c.idleCall;
      c.idleCall = null;
      framedCalls++;
      f.opt = optimized(c.code, f.regs);
      f.loops = 0;
      int base = f.code.instructions().getFirst().left();
      f.regs[base] = importValue(x);
      if (f.code.params().size() == 2) f.regs[base + 1] = importValue(y);
      Object result = execute(f);
      check();
      clearCall(f, base);
      return result;
    } catch (HostAbort abort) {
      throw propagateAbort(abort);
    } finally {
      nesting--;
    }
  }

  // Only keep a completed synchronous host entry after clearing its arguments and locals.
  private static void clearCall(Frame f, int base) {
    resetCall(f, base);
    f.callee.idleCall = f;
  }

  private static void resetCall(Frame f, int base) {
    int locals = base + f.code.params().size();
    Arrays.fill(f.regs, 0, locals, null);
    Arrays.fill(f.regs, locals, f.regs.length, EMPTY);
    f.pc = 0;
    f.result = UNDEFINED;
    f.env = f.callee.outer;
    f.typedArgs = 0;
    f.typedReturn = f.numeric = false;
  }

  private NumericCompiler linkedNumeric(Object function, int arity, Object x, Object y) {
    check();
    if (!(function instanceof Closure c) || c.owner != this || c.classConstructor || trace != null)
      return null;
    NumericCompiler fast = c.compiled;
    if (fast == null || !fast.primitive || fast.arity != arity || !fast.valid()) return null;
    if (!(x instanceof Integer || x instanceof Double)) return null;
    if (arity == 2 && !(y instanceof Integer || y instanceof Double)) return null;
    return fast;
  }

  public Object call(Object function, Object... args) {
    return boundary(
        () -> {
          if (function instanceof Closure c && c.owner == this && !c.classConstructor) {
            Object value = specialized(c, args, null);
            if (value != EMPTY) return value;
          }
          if (function instanceof Builtin b && b.owner == this
              || function instanceof JsProxy p && p.owner == this && p.callable
              || function instanceof ErrorConstructor e && e.owner == this
              || exportedCallback(function)) {
            Object[] converted = new Object[args.length];
            for (int i = 0; i < args.length; i++) converted[i] = importValue(args[i]);
            if (function instanceof HostFunction host) return invokeHost(host, converted);
            return invokeCallback(function, UNDEFINED, converted);
          }
          Frame f = frame(function, args, Frame.HOST_CALL);
          Object result = start(f);
          Closure c = f.callee;
          if ((c.attempted || execution == ExecutionMode.BASELINE)
              // The fixed-arity entry already checked a primitive method's argument guards.
              && (c.compiled == null || c.compiled.primitive)
              && c.idleCall == null
              && !c.code.usesArguments()
              && !c.code.async()
              && !c.code.generator()
              && !c.classConstructor
              && !c.code.legacyForTests()
              && f.regs.length <= 128
              && c.code.params().size() >= 1
              && c.code.params().size() <= 2) {
            Instruction first = c.code.instructions().getFirst();
            if (first.op() == Op.LOCALS) clearCall(f, first.left());
          }
          return result;
        });
  }

  // A strict module may contain wrappers and nested lexical scopes. Walk
  // only ordinary binding maps and stop at any declaration or import.
  private boolean unshadowedHost(Environment env, String name) {
    if (env.cells == globals.cells) return true;
    for (var scope = env; scope != null && scope != globals; scope = scope.parent) {
      if (!(scope.cells instanceof HashMap) || scope.cells.containsKey(name)) return false;
      if (scope.parent == globals) return scope.cells.containsKey("@origin");
    }
    return false;
  }

  private void promote(Closure c) {
    c.compiled =
        NumericCompiler.compile(
            c.code,
            name -> {
              var cell = c.outer.cells.get(name);
              // A linked leaf has no external reads or calls. Checking the binding
              // at entry is sufficient because neither body can reenter guest code.
              if (cell != null
                  && cell.value instanceof Closure target
                  && target != c
                  && !target.classConstructor
                  && target.owner == this) {
                if (!target.attempted) {
                  var leaf = NumericCompiler.compile(target.code, ignored -> null);
                  if (leaf != null) {
                    target.compiled = leaf;
                    target.attempted = true;
                  }
                }
                if (target.compiled != null
                    && target.compiled.primitive
                    && target.compiled.leaf()) {
                  return new NumericCompiler.Link(
                      target.compiled, new LinkCheck(c.outer, name, cell, target));
                }
              }
              if (!unshadowedHost(c.outer, name)) return null;
              var global = globals.cells.get(name);
              if (global == null || !global.constant) return null;
              // Native functions keep their object identity for scripts. Numeric code calls
              // the body behind it.
              if (global.value instanceof Builtin b && b.owner == this) {
                if (b.body instanceof NumericUnary numeric) return numeric;
                if (b.body instanceof NativeDefinition.ModuleFunction body)
                  return new NativeHost(body);
                return null;
              }
              return global.value instanceof HostFunction host
                      && !(host instanceof ErrorConstructor)
                  ? host
                  : null;
            });
    c.attempted = true;
  }

  private NumericCompiler bindNumeric(Object function, int arity) {
    check();
    if (!(function instanceof Closure c) || c.owner != this || c.classConstructor)
      throw new GuestException("TypeError", "Expected local function");
    if (execution == ExecutionMode.BASELINE || c.code.params().size() != arity) return null;
    if (!c.attempted) promote(c);
    if (trace != null) return null;
    return c.compiled != null && c.compiled.primitive && !c.compiled.linked() ? c.compiled : null;
  }

  public DoubleUnaryOperator bindUnary(Object function) {
    NumericCompiler code = bindNumeric(function, 1);
    return code == null ? x -> number(call(function, x)) : x -> invokeNumeric(code, x, 0);
  }

  public DoubleBinaryOperator bindBinary(Object function) {
    NumericCompiler code = bindNumeric(function, 2);
    return code == null
        ? (x, y) -> number(call(function, x, y))
        : (x, y) -> invokeNumeric(code, x, y);
  }

  private double invokeNumeric(NumericCompiler code, double x, double y) {
    begin();
    try {
      compiledCalls++;
      double value = code.direct(this, x, y);
      check();
      return value;
    } catch (HostAbort abort) {
      throw propagateAbort(abort);
    } finally {
      nesting--;
    }
  }

  // Numeric code does not run for a tail call or where stacks are captured, for the reasons
  // given in invoke, but the closure is still promoted so other tiers see the same decision.
  private Object specialized(Closure c, Object[] args, Frame caller) {
    if (execution == ExecutionMode.BASELINE) return EMPTY;
    if (!c.attempted && (execution == ExecutionMode.EAGER || ++c.calls >= 64)) {
      promote(c);
    }
    if (c.compiled == null
        || trace != null
        || caller != null && canTailCall(caller)
        || !c.compiled.valid()
        || !c.compiled.accepts(args)) return EMPTY;
    compiledCalls++;
    return c.compiled.run(this, args);
  }

  Object invokeHost(HostFunction h, Object... args) {
    if (h instanceof NumericUnary || h instanceof NativeHost || h instanceof ErrorConstructor)
      return importValue(h.invoke(args));
    var previous = beforeCallback();
    try {
      return importValue(h.invoke(args));
    } catch (GuestException | HostAbort e) {
      throw e;
    } catch (RuntimeException ex) {
      throw GuestException.callbackFailure(ex);
    } finally {
      afterCallback(previous);
    }
  }

  public Object invokeUnary(HostFunction host, double x) {
    return invokeHost(host, Values.boxedNumber(x));
  }

  public Object importValue(Object v) {
    if (v == null
        || v == UNDEFINED
        || v instanceof String
        || v instanceof Boolean
        || v instanceof BigInteger
        || v instanceof Symbol
        || v instanceof JsObject o && o.owner == this) return v;
    if (v instanceof Double) return v;
    if (v instanceof Integer n && n >= 0 && n < 256) return SmallIntegers.values[n];
    if (v instanceof Number n) return n.doubleValue();
    if (exportedCallback(v)) return v;
    throw new IllegalArgumentException("Unsupported or foreign value");
  }

  public PropertyAccessor restrictedCallee;

  private JsObject argumentsObject(Object[] args, int dest) {
    ArrayBuiltins.arrays(this);
    JsObject result = new ArgumentsObject(this);
    result.properties.put("callee", restrictedCallee);
    result.setAttributes("callee", PropertyAttributes.FIXED);
    result.properties.put("length", (double) args.length);
    result.setAttributes("length", PropertyAttributes.METHOD);
    result.properties.put(iteratorKey, arrayValues);
    result.setAttributes(iteratorKey, PropertyAttributes.METHOD);
    for (int i = 0; i < args.length; i++)
      result.properties.put(
          Values.integerString(i), dest == Frame.HOST_CALL ? importValue(args[i]) : args[i]);
    return result;
  }

  private Frame frame(Object fn, Object[] args, int dest) {
    if (!(fn instanceof Closure c) || c.owner != this)
      throw new GuestException("TypeError", "Expected local function");
    int arity = c.code.params().size();
    Instruction first = c.code.instructions().getFirst();
    if (first.op() == Op.LOCALS) {
      Frame result = new Frame(c.code, c.outer, dest);
      int base = first.left();
      Arrays.fill(result.regs, base + arity, result.regs.length, EMPTY);
      for (int i = 0; i < arity; i++) {
        Object value = arg(args, i);
        result.regs[base + i] = dest == Frame.HOST_CALL ? importValue(value) : value;
      }
      if (dest == Frame.HOST_CALL) for (int i = arity; i < args.length; i++) importValue(args[i]);
      if (c.code.usesArguments()) result.regs[base + arity] = argumentsObject(args, dest);
      return prepare(result, c);
    }
    Environment params = new Environment(c.outer);
    for (int i = 0; i < arity; i++) {
      Object value = i < args.length ? args[i] : UNDEFINED;
      if (dest == Frame.HOST_CALL) value = importValue(value);
      if (c.code.params().get(i).startsWith("...")) {
        Object[] rest = new Object[Math.max(0, args.length - i)];
        for (int k = 0; k < rest.length; k++)
          rest[k] = dest == Frame.HOST_CALL ? importValue(args[i + k]) : args[i + k];
        value = elements(rest);
      }
      BindingCell param = new BindingCell(false, value);
      param.variable = true;
      params.cells.put(c.code.params().get(i), param);
    }
    if (dest == Frame.HOST_CALL) for (int i = arity; i < args.length; i++) importValue(args[i]);
    if (!c.code.arrow()
        && c.code.usesArguments()
        && !params.cells.containsKey("arguments")
        && !((Map<?, ?>) c.code.instructions().getFirst().data()).containsKey("arguments")) {
      params.cells.put("arguments", new BindingCell(false, argumentsObject(args, dest)));
    }
    return prepare(new Frame(c.code, params, dest), c);
  }

  private Frame prepare(Frame result, Closure c) {
    framedCalls++;
    result.opt = optimized(c.code, result.regs);
    if (c.code.arrow()) {
      result.receiver = c.lexicalThis;
      result.newTarget = c.lexicalTarget;
    } else result.newTarget = UNDEFINED;
    result.callee = c;
    return result;
  }

  private OptimizedCode optimized(Code code, Object[] regs) {
    if (execution == ExecutionMode.BASELINE) return null;
    return code.methods().optimized(code, regs, execution == ExecutionMode.EAGER);
  }

  // Bounds the JVM stack used by optimized activations calling each other directly. Deeper
  // calls go through the trampoline, which enforces the guest depth limit as before.
  private static final int DIRECT_NESTING = 96;

  // Guest frames one trampoline will run. The next call is cancelled, well before the JVM stack
  // would overflow. Every path that calls without a frame checks it the same way.
  private static final int GUEST_DEPTH = 4096;
  // The deepest caller that may still call: its callee is the last frame allowed. Numeric code
  // may call one linked leaf of its own, so its caller must leave room for two frames.
  private static final int CALLER_DEPTH = GUEST_DEPTH - 1, NUMERIC_CALLER_DEPTH = GUEST_DEPTH - 2;

  // Run an optimized callee as a JVM call. If it pushes a frame of its own, deoptimizes or
  // leaves the optimized code, the trampoline continues it as an ordinary child frame.
  private void runDirect(Frame f, Frame called, int dest) {
    called.caller = f;
    called.depth = f.depth + 1;
    called.nesting = f.nesting + 1;
    called.program = CompiledBody.baseline(called.code);
    if (trace != null) trace.active = called;
    if (finished(f, called, called.opt.run(this, called)) && dest != Frame.DISCARD)
      f.regs[dest] = called.result;
  }

  // Optimized code calls a plain closure without the generic dispatch in invoke. Every other
  // callee, and any closure the numeric tier may still take, goes through the usual path.
  @SuppressWarnings("unchecked")
  public void callOptimized(Frame f) {
    var i = f.code.instructions().get(f.pc);
    Object[] r = f.regs;
    if (r[i.left()] instanceof Closure c
        && c.owner == this
        && c.attempted
        && c.compiled == null
        && !c.classConstructor
        && shadowPrototype == null
        && f.nesting < DIRECT_NESTING
        && f.depth <= CALLER_DEPTH
        && !f.program.tailCall(f.pc)) {
      Code code = c.code;
      var first = code.instructions().getFirst();
      var indices = (List<Integer>) i.data();
      boolean plain =
          first.op() == Op.LOCALS && !code.usesArguments() && !code.async() && !code.generator();
      for (int k = 0; plain && k < indices.size(); k++)
        if (r[indices.get(k)] instanceof Spread) plain = false;
      if (plain) {
        next(f);
        framedCalls++;
        Frame called = new Frame(code, c.outer, i.dest());
        int base = first.left(), arity = code.params().size();
        Arrays.fill(called.regs, base + arity, called.regs.length, EMPTY);
        for (int k = 0; k < arity; k++)
          called.regs[base + k] = k < indices.size() ? r[indices.get(k)] : UNDEFINED;
        prepare(called, c);
        if (i.right() >= 0 && !code.arrow()) called.receiver = r[i.right()];
        if (called.opt != null) runDirect(f, called, i.dest());
        else {
          called.caller = f;
          f.child = called;
        }
        return;
      }
    }
    opEVAL(f);
  }

  /**
   * The numeric tier's code invoke would run for a call to this function with this many numbers.
   */
  public NumericCompiler numericTarget(Object fn, int argc) {
    if (!(fn instanceof Closure c)
        || c.owner != this
        || c.classConstructor
        || !c.attempted
        || shadowPrototype != null
        || trace != null
        || argc > 2
        || argc != c.code.params().size()) return null;
    NumericCompiler fast = c.compiled;
    return fast != null && fast.primitive && fast.valid() ? fast : null;
  }

  // The test in front of a numeric callee at a frameless call site: invoke's conditions for
  // its numeric branch, other than that the arguments are numbers.
  public static boolean numeric(
      NumericCompiler expected,
      Object fn,
      RuntimeRealm realm,
      Activation caller,
      int pc,
      int depth,
      int nesting) {
    return fn instanceof Closure c
        && c.compiled == expected
        && c.owner == realm
        && c.attempted
        && !c.classConstructor
        && realm.shadowPrototype == null
        && depth <= NUMERIC_CALLER_DEPTH
        && expected.valid();
  }

  // invoke's numeric branch, for a caller that has the arguments unboxed: the CALL's step, then
  // the numeric tier's code. An argument that was not a number comes as PASSED, as does a
  // number with those bits, and then nothing happens and the result is PASSED.
  public double callNumeric(MethodHandle code, Activation caller, int pc, double x, double y) {
    if (Double.doubleToRawLongBits(x) == PASSED || Double.doubleToRawLongBits(y) == PASSED)
      return Double.longBitsToDouble(PASSED);
    caller.pc = pc;
    tick();
    caller.pc = pc + 1;
    compiledCalls++;
    try {
      return TierSupport.number((double) code.invokeExact(this, x, y));
    } catch (RuntimeException | Error e) {
      throw e;
    } catch (Throwable e) {
      throw new AssertionError(e);
    }
  }

  // A one-argument call from optimized code to a built-in of this realm, taking the same branch
  // as invoke with the same steps and frame position, for a caller with or without a frame.
  // DECLINED before anything has happened if the callee is not such a built-in.
  public Object hostCall(Activation f, Object fn, Object receiver, Object arg, int pc) {
    if (!(fn instanceof Builtin builtin)
        || builtin.owner != this
        || shadowPrototype != null
        || arg instanceof Spread) return DECLINED;
    f.pc = pc;
    tick();
    f.pc = pc + 1;
    Object value = unaryBuiltin(builtin.body, arg);
    return value != EMPTY ? value : builtin.body.apply(receiver, new Object[] {arg});
  }

  // The built-ins that invoke and hostCall run with one argument without building an argument
  // array, or EMPTY for the rest.
  private static Object unaryBuiltin(NativeBody body, Object arg) {
    if (body instanceof NumericUnary unary && arg instanceof Double x) return unary.apply(x);
    if (body instanceof NativeDefinition.ModuleFunction function && !(arg instanceof Spread))
      return function.invokeOne(arg);
    return EMPTY;
  }

  // Direct calls from optimized code: enterCall builds the callee's frame, the caller passes
  // each argument, then beginCall, the callee's own code and endCall or endNumber run it. A null
  // frame from enterCall means the caller takes the general CALL path, which has not charged a
  // step yet.
  public Frame enterCall(Frame f, Object fn, int pc, int dest) {
    if (!(fn instanceof Closure c)
        || c.owner != this
        || !c.attempted
        || c.compiled != null
        || c.classConstructor
        || shadowPrototype != null
        || f.nesting >= DIRECT_NESTING
        || f.depth > CALLER_DEPTH) return null;
    Code code = c.code;
    int base = code.methods().directBase(code);
    if (base < 0) return null;
    f.pc = pc;
    tick();
    f.pc = pc + 1;
    framedCalls++;
    Frame called = new Frame(code, c.outer, dest);
    int arity = code.methods().arity(code);
    // Generic code may be compiled only once the arguments are in place, since speculation
    // looks at them. Specialized code that already exists can take numbers unboxed.
    var ready = execution == ExecutionMode.BASELINE ? null : code.methods().ready();
    called.opt = ready;
    Object[] regs = called.regs;
    for (int k = base; k < base + arity; k++) regs[k] = UNDEFINED;
    if (ready == null || ready.readsEmpty) Arrays.fill(regs, base + arity, regs.length, EMPTY);
    if (code.arrow()) {
      called.receiver = c.lexicalThis;
      called.newTarget = c.lexicalTarget;
    } else called.newTarget = UNDEFINED;
    called.callee = c;
    return called;
  }

  public void receiver(Frame called, Object value) {
    if (!called.code.arrow()) called.receiver = value;
  }

  public void argument(Frame called, int k, Object value) {
    var methods = called.code.methods();
    if (k < methods.arity(called.code)) called.regs[methods.directBase(called.code) + k] = value;
  }

  public void numberArgument(Frame called, int k, double value) {
    if (k >= called.code.methods().arity(called.code)) return;
    if (called.opt != null && called.opt.typedParam(k)) {
      called.typedArgs |= 1 << k;
      switch (k) {
        case 0 -> called.d0 = value;
        case 1 -> called.d1 = value;
        case 2 -> called.d2 = value;
        default -> called.d3 = value;
      }
    } else
      called.regs[called.code.methods().directBase(called.code) + k] = Values.boxedNumber(value);
  }

  // Anything other than the optimized code's own entry reads parameters from registers.
  private static void boxArguments(Frame called) {
    int typed = called.typedArgs;
    if (typed == 0) return;
    called.typedArgs = 0;
    int base = called.code.methods().directBase(called.code);
    double[] values = {called.d0, called.d1, called.d2, called.d3};
    for (int k = 0; k < 4; k++)
      if ((typed & (1 << k)) != 0) called.regs[base + k] = Values.boxedNumber(values[k]);
  }

  // The caller runs the callee's code itself, through a call site that can inline it. A null
  // result means the callee could not be optimized and is now the caller's child frame.
  public OptimizedCode beginCall(Frame f, Frame called, boolean number) {
    if (called.opt == null) called.opt = optimized(called.code, called.regs);
    called.caller = f;
    if (called.opt == null) {
      f.child = called;
      return null;
    }
    called.depth = f.depth + 1;
    called.nesting = f.nesting + 1;
    called.program = CompiledBody.baseline(called.code);
    called.typedReturn = number;
    if (trace != null) trace.active = called;
    return called.opt;
  }

  // After the callee's code ran or refused to start. Anything but a completed call leaves the
  // callee as the caller's child frame for the trampoline.
  private boolean finished(Frame f, Frame called, boolean ran) {
    if (ran) optimizedRuns++;
    else called.opt = null;
    boxArguments(called);
    if (called.child != null || called.pc != called.code.instructions().size()) {
      called.typedReturn = false;
      f.child = called;
      return false;
    }
    tick();
    if (trace != null) trace.active = f;
    return true;
  }

  public void endCall(Frame f, Frame called, boolean ran, int dest) {
    if (finished(f, called, ran)) f.regs[dest] = called.result;
  }

  // As endCall, for a caller that keeps the result unboxed. Anything but a completed call with
  // a number result sets f.missed, and the caller then takes its general path.
  public double endNumber(Frame f, Frame called, boolean ran, int dest) {
    if (!finished(f, called, ran)) {
      f.missed = true;
      return 0;
    }
    if (called.numeric) return called.dresult;
    if (called.result instanceof Double d) return d;
    f.regs[dest] = called.result;
    f.missed = true;
    return 0;
  }

  // Frameless calls. Optimized code calls an optimized function as a JVM method that keeps its
  // registers in locals and has an Activation instead of a frame. Steps, positions and the
  // caller chain are those of the same call made with a frame. The callee builds a frame only
  // for an instruction that needs one, and then carries on in its ordinary code. When it cannot
  // finish there it returns SUSPENDED, and each frameless caller in turn builds its own frame
  // and adopts its callee's, until the trampoline has the same chain a framed call leaves.
  public static final Object SUSPENDED = new Marker(), DECLINED = new Marker();

  // So frameless code can tell either from a result with one instanceof.
  public static final class Marker {
    private Marker() {}
  }

  // A frameless entry that returns a double gives this NaN for any other value, which waits
  // here for the caller to take. Nothing waiting means DECLINED, so a site that always
  // declines stores nothing.
  public static final long PASSED = 0x7ff8_0000_7061_7373L;
  private static final Object PASSED_NULL = new Object();
  private Object passed;

  public double pass(Object value) {
    if (value instanceof Double number) return TierSupport.number(number);
    if (value != DECLINED) passed = value == null ? PASSED_NULL : value;
    return Double.longBitsToDouble(PASSED);
  }

  public Object taken() {
    Object value = passed;
    if (value == null) return DECLINED;
    passed = null;
    return value == PASSED_NULL ? null : value;
  }

  // The result of such an entry for a caller that wants it boxed.
  public Object boxed(double value) {
    return Double.doubleToRawLongBits(value) == PASSED ? taken() : Values.boxedNumber(value);
  }

  // The frame a frameless callee left for the trampoline, until its caller adopts it.
  private Frame handed;

  /** The code a frameless call to this function would run now, ignoring how deep the call is. */
  public OptimizedCode framelessTarget(Object fn) {
    return fn instanceof Closure c
            && c.owner == this
            && c.attempted
            && c.compiled == null
            && !c.classConstructor
            && shadowPrototype == null
        ? c.code.methods().frameless()
        : null;
  }

  // The test in front of each frameless callee at a call site: enterCall's conditions, and the
  // callee still running the code this site was linked to.
  public static boolean frameless(
      OptimizedCode expected,
      Object fn,
      RuntimeRealm realm,
      Activation caller,
      int pc,
      int depth,
      int nesting) {
    return fn instanceof Closure c
        && c.code.methods().frameless() == expected
        && c.owner == realm
        && c.attempted
        && c.compiled == null
        && !c.classConstructor
        && realm.shadowPrototype == null
        && nesting < DIRECT_NESTING
        && depth <= CALLER_DEPTH;
  }

  public Activation enterFrameless(Closure callee, Activation caller, int pc) {
    caller.pc = pc;
    tick();
    caller.pc = pc + 1;
    framelessCalls++;
    // Without traces nothing can ask where a call is until it needs a frame, calls something
    // or runs out of steps, so its Activation waits until then.
    if (trace == null) return null;
    var called = new Activation(callee, caller);
    trace.active = called;
    return called;
  }

  public Activation activation(Activation called, Closure callee, Activation caller) {
    return called != null ? called : new Activation(callee, caller);
  }

  public void leaveFrameless(Activation called, Closure callee, Activation caller, int end) {
    if (called == null) {
      if (remaining > 0) {
        remaining--;
        return;
      }
      called = new Activation(callee, caller);
    }
    called.pc = end;
    pay();
    if (trace != null) trace.active = called.caller;
  }

  // A cached name lookup, or DECLINED without a step for cachedGet to do the whole thing.
  public Object framelessGet(Activation f, Closure c, int site, int pc) {
    Object[] cache = c.names;
    if (cache != null
        && cache[site] instanceof NameHit hit
        && hit.env == c.outer
        && hit.epoch == bindingEpoch) {
      Object value = hit.cell.value;
      if (value != EMPTY && !(value instanceof LazyBinding)) {
        hit.misses = 0;
        return payAt(f, pc) ? value : DECLINED;
      }
    }
    return DECLINED;
  }

  // The receiver as opTHIS gives it, unless that would replace it with a boxed one.
  public Object framelessThis(Activation f, Object receiver, boolean boxes, int pc) {
    if (receiver instanceof DerivedThis || receiver == EMPTY) return DECLINED;
    if (boxes && !(receiver instanceof JsObject)) return DECLINED;
    return payAt(f, pc) ? receiver : DECLINED;
  }

  // Instructions that take nothing from a frame but their operands and their position.
  private Instruction step(Activation f, int pc) {
    f.pc = pc;
    pay();
    f.pc = pc + 1;
    return f.callee.code.instructions().get(pc);
  }

  public Object framelessLiteral(Activation f, int pc) {
    return literal(step(f, pc));
  }

  public void framelessDefine(Activation f, Object target, Object computed, Object value, int pc) {
    define(step(f, pc), target, computed, value);
  }

  public void framelessAppend(Activation f, Object array, Object value, int pc) {
    append(step(f, pc), (JsObject) array, value);
  }

  // The frame enterCall would have built, taking the activation's place among the callers. The
  // caller stores the registers that are live at pc.
  public Frame materialize(
      OptimizedCode code, Activation called, Object receiver, int depth, int nesting, int pc) {
    Closure c = called.callee;
    Code body = c.code;
    framedCalls++;
    Frame f = new Frame(body, c.outer, Frame.DISCARD);
    int base = body.methods().directBase(body), arity = body.methods().arity(body);
    Object[] regs = f.regs;
    for (int k = base; k < base + arity; k++) regs[k] = UNDEFINED;
    Arrays.fill(regs, base + arity, regs.length, EMPTY);
    if (body.arrow()) {
      f.receiver = c.lexicalThis;
      f.newTarget = c.lexicalTarget;
    } else {
      f.receiver = receiver;
      f.newTarget = UNDEFINED;
    }
    f.callee = c;
    f.caller = called.caller;
    f.opt = code;
    f.depth = depth;
    f.nesting = nesting;
    f.program = CompiledBody.baseline(body);
    f.pc = pc;
    if (trace != null) trace.active = f;
    return f;
  }

  // After the function's ordinary code ran in a frame built part way through a frameless call.
  public Object finishFrameless(Frame f, boolean ran) {
    if (!ran) f.opt = null;
    if (f.child != null || f.pc != f.code.instructions().size()) return suspend(f);
    tick();
    if (trace != null) trace.active = f.caller;
    return f.result;
  }

  public Object suspend(Frame f) {
    handed = f;
    return SUSPENDED;
  }

  // A caller with a frame takes the frame its frameless callee left as its child.
  public void adopt(Frame f, int dest) {
    Frame child = handed;
    handed = null;
    child.caller = f;
    child.dest = dest;
    f.child = child;
  }

  public Object adoptFrameless(Frame f, int dest) {
    adopt(f, dest);
    return suspend(f);
  }

  public boolean unwind(Frame f, Object returned, GuestException error) {
    JsException pending = transfer(f, returned, error);
    if (pending instanceof HostAbort abort) throw abort;
    return pending == null;
  }

  // A cleanup can supersede a JavaScript completion but cannot suppress a host abort.
  private JsException transfer(Frame f, Object returned, JsException error) {
    while (f.active != null) {
      var t = f.active;
      Handler h = t.handler;
      f.env = t.outer;
      if (t.cleaning && t.pendingError instanceof HostAbort abort) error = abort;
      if (error instanceof GuestException guest && !t.cleaning && !t.caught && h.catcher() >= 0) {
        t.caught = true;
        f.pc = h.catcher();
        f.result = UNDEFINED;
        if (h.name() != null) {
          f.env = new Environment(f.env);
          f.env.cells.put(h.name(), new BindingCell(false, reason(guest)));
        }
        return null;
      }
      if (!t.cleaning && h.cleanup() >= 0) {
        t.cleaning = true;
        t.pendingReturn = returned;
        t.pendingError = error;
        t.completion = f.result;
        f.result = UNDEFINED;
        f.pc = h.cleanup();
        return null;
      }
      f.active = t.parent;
      if (returned == EMPTY && error == null) {
        f.pc = h.end();
        return null;
      }
    }
    if (error != null) return error;
    f.result = returned;
    f.pc = f.code.instructions().size();
    return null;
  }

  // Optimized code handles a throw inside its own try statements as executeFrames would, but
  // without leaving its method. Anything not handled here goes on to the callers.
  public void caught(Frame f, JsException e) {
    if (e instanceof HostAbort abort) unwindAbort(abort);
    else if (e.kind() == JsException.Kind.CANCELLED) throw e;
    if (trace != null && e instanceof GuestException guest && guest.frames().isEmpty())
      guest.capture(stackTrace());
    JsException pending = transfer(f, EMPTY, e);
    if (pending != null) throw pending;
    if (trace != null) trace.active = f;
  }

  public Instruction next(Frame f) {
    tick();
    return f.code.instructions().get(f.pc++);
  }

  public void opTRY(Frame f) {
    var i = next(f);
    var data = i.data();

    f.active = new ActiveTry(f, (Handler) data);
    if (i.right() == 0) f.result = UNDEFINED;
  }

  public static final Symbol iteratorKey = new Symbol("Symbol.iterator"),
      asyncIteratorKey = new Symbol("Symbol.asyncIterator");

  public Object read(JsObject object, Object key) {
    return read(object, key, object);
  }

  public Object read(JsObject object, Object key, Object receiver) {
    Object value = receiver == object ? object.get(key) : object.lookup(key, receiver);
    if (value instanceof BindingCell cell) return cell.get();
    if (value instanceof PropertyAccessor acc)
      return acc.read() == null ? UNDEFINED : invokeCallback(acc.read(), receiver);
    return value;
  }

  public final class Cursor {
    final Object source;
    public JsObject iterator;
    public Object advance;
    int index;
    public boolean done;

    boolean async, asyncFromSync;
    public boolean stepping;
    public String operation;
    public Object input;

    public Cursor(JsObject direct) {
      source = iterator = direct;
      advance = read(direct, "next");
    }

    public Cursor(Object source, boolean async) {
      this.async = asyncFromSync = async;
      this.source = source;
      if (source instanceof String) return;
      JsObject obj = box(source);
      Object method = async ? read(obj, asyncIteratorKey) : UNDEFINED;
      if (method == UNDEFINED || method == null) method = read(obj, iteratorKey);
      else asyncFromSync = false;
      if (intrinsicArrayIteration(obj, method)) return;
      if (method != UNDEFINED) iterator = requireObject(invokeCallback(method, source));
      else if (obj instanceof Generator g && (async || !g.async)) {
        iterator = obj;
        asyncFromSync = async && !g.async;
      } else throw new GuestException("TypeError", "Not iterable");
      if (iterator != null) advance = read(iterator, "next");
    }

    public Object step(boolean skip) {
      if (done) return UNDEFINED;
      tick();
      if (iterator != null) {
        stepping = true;
        // With the intrinsic next captured at iterator acquisition only the cursor sees
        // the result. Keep the actual iterator for mutation, manual next() and closing.
        if (iterator instanceof KeyedCollection.KeyIterator it
            && it.usesIntrinsicNext(RuntimeRealm.this, advance)) {
          Object value = boundary(it::nextValue);
          done = it.exhausted();
          stepping = false;
          return skip ? UNDEFINED : value;
        }
        JsObject item = requireObject(invokeCallback(advance, iterator));
        done = truth(read(item, "done"));
        Object value = done || skip ? UNDEFINED : read(item, "value");
        stepping = false;
        return value;
      }
      if (source instanceof String text) {
        if (index < text.length()) {
          int start = index;
          index += Character.charCount(text.codePointAt(index));
          return text.substring(start, index);
        }
      } else {
        JsObject array = (JsObject) source;
        if (index < number(array.get("length"))) {
          String key = Values.integerString(index++);
          return skip ? UNDEFINED : read(array, key);
        }
      }
      done = true;
      return UNDEFINED;
    }

    public void closeAbrupt(GuestException cause) {
      if (stepping || cause.kind() == JsException.Kind.CANCELLED) return;
      closeAfterFailure();
    }

    void closeAfterFailure() {
      try {
        close();
      } catch (GuestException e) {
        if (e.kind() == JsException.Kind.CANCELLED) throw e;
      }
    }

    public void close() {
      if (done || iterator == null) return;
      done = true;
      Object method = read(iterator, "return");
      if (method != null && method != UNDEFINED) requireObject(invokeCallback(method, iterator));
    }
  }

  public void opITER(Frame f) {
    var i = next(f);
    f.regs[i.dest()] = new Cursor(f.regs[i.left()], i.right() != 0);
  }

  public void opPULL(Frame f) {
    var i = next(f);
    Cursor it = (Cursor) f.regs[i.left()];
    it.stepping = true;
    String op = it.operation;
    it.operation = null;
    JsObject item;
    boolean returning = "return".equals(op);
    if ("delegate".equals(i.data())) {
      f.regs[i.right()] = returning;
      // The first delegated next receives one explicit undefined argument.
      if (op == null) {
        op = "next";
        it.input = UNDEFINED;
      }
    }
    if (returning) {
      Object fn = it.iterator == null ? UNDEFINED : read(it.iterator, "return");
      if (it.async && !it.asyncFromSync && (fn == null || fn == UNDEFINED)) {
        Promise input = resolved(it.input), completion = new Promise();
        input.observe(
            () ->
                completion.resolve(
                    input.rejected ? input.result : iteration(input.result, true), input.rejected));
        f.regs[i.dest()] = completion;
        return;
      }
      item =
          fn == null || fn == UNDEFINED
              ? iteration(it.input, true)
              : requireObject(invokeCallback(fn, it.iterator, it.input));
    } else if ("throw".equals(op)) {
      Object fn = it.iterator == null ? UNDEFINED : read(it.iterator, "throw");
      if (fn == null || fn == UNDEFINED) {
        it.close();
        throw new GuestException("TypeError", "Missing delegated throw");
      }
      item = requireObject(invokeCallback(fn, it.iterator, it.input));
    } else if (it.iterator == null) item = iteration(it.step(false), it.done);
    else
      item =
          requireObject(
              op == null
                  ? invokeCallback(it.advance, it.iterator)
                  : invokeCallback(it.advance, it.iterator, it.input));
    if (it.asyncFromSync) {
      boolean done = truth(read(item, "done"));
      Promise value, wrapped = new Promise();
      Object raw = read(item, "value");
      try {
        value = resolved(raw);
      } catch (GuestException error) {
        if (!done && !returning && error.kind() != JsException.Kind.CANCELLED)
          it.closeAfterFailure();
        reject(wrapped, error);
        f.regs[i.dest()] = wrapped;
        return;
      }
      value.observe(
          () -> {
            if (value.rejected && !done && !returning) it.closeAfterFailure();
            wrapped.resolve(
                value.rejected ? value.result : iteration(value.result, done), value.rejected);
          });
      f.regs[i.dest()] = wrapped;
    } else f.regs[i.dest()] = item;
  }

  private record Spread(List<Object> values) {}

  public void opSPREAD(Frame f) {
    var i = next(f);
    var it = new Cursor(f.regs[i.left()], false);
    var args = new ArrayList<Object>();
    while (!it.done) {
      var v = it.step(false);
      if (!it.done) args.add(v);
    }
    f.regs[i.dest()] = new Spread(args);
  }

  public void opAPPEND(Frame f) {
    var i = next(f);
    append(i, (JsObject) f.regs[i.left()], f.regs[i.right()]);
  }

  private void append(Instruction i, JsObject array, Object value) {
    int index = integer(array.get("length"));
    switch ((int) i.data()) {
      case 0 -> array.write(Values.integerString(index), value);
      case 1 -> {
        Cursor it = new Cursor(value, false);
        while (!it.done) {
          Object item = it.step(false);
          if (!it.done) array.write(Values.integerString(index++), item);
        }
      }
      case 2 -> array.write("length", index + 1d);
    }
  }

  public void opSTEP(Frame f) {
    var i = next(f);
    f.regs[i.dest()] = ((Cursor) f.regs[i.left()]).step(i.right() != 0);
  }

  public void opREST(Frame f) {
    var i = next(f);
    Cursor it = (Cursor) f.regs[i.left()];
    List<Object> values = new ArrayList<>();
    while (!it.done) {
      Object v = it.step(false);
      if (!it.done) values.add(v);
    }
    f.regs[i.dest()] = elements(values.toArray());
  }

  public void opITER_READY(Frame f) {
    var i = next(f);
    ((Cursor) f.regs[i.left()]).stepping = false;
  }

  public void opCLOSE(Frame f) {
    var i = next(f);
    Cursor cursor = (Cursor) f.regs[i.left()];
    // A failed next/done/value operation does not trigger IteratorClose.
    if (cursor.stepping) return;
    try {
      cursor.close();
    } catch (GuestException error) {
      if (error.kind() == JsException.Kind.CANCELLED || f.active.pendingError == null) throw error;
    }
  }

  public void opCOERCE(Frame f) {
    var i = next(f);
    Object value = f.regs[i.left()];
    if (value == null || value == UNDEFINED)
      throw new GuestException("TypeError", "Missing binding source");
  }

  public void opCOPY(Frame f) {
    var i = next(f);
    var r = f.regs;
    Set<Object> skip = new HashSet<>();
    for (Object key : (List<?>) i.data())
      skip.add(key instanceof Integer n ? propertyKey(r[n]) : key);
    JsObject copy = i.right() == 1 ? (JsObject) r[i.dest()] : new JsObject(this, objectPrototype);
    Object source = r[i.left()];
    if (source != null && source != UNDEFINED) {
      JsObject src = box(source);
      for (Object key : JsProxy.keys(src))
        if (!skip.contains(key) && src.enumerable(key)) copy.write(key, read(src, key));
    }
    r[i.dest()] = copy;
  }

  public void opYIELD(Frame f) {
    for (var handler = f.active; handler != null; handler = handler.parent)
      if (handler.pendingError instanceof HostAbort abort) throw abort;
    f.yieldSlot = next(f).dest();
  }

  public void opTHROW(Frame f) {
    var i = next(f);
    var a = i.left();
    var r = f.regs;
    throw GuestException.guest(r[a]);
  }

  public void opRESOURCE(Frame f) {
    var i = next(f);
    f.regs[i.dest()] = DisposableStack.binding(this, f.regs[i.left()], (boolean) i.data());
  }

  public void opDISPOSE(Frame f) {
    var i = next(f);
    f.regs[i.dest()] =
        ((DisposableStack) f.regs[i.left()])
            .dispose(f.active.pendingError instanceof GuestException guest ? guest : null);
  }

  public void opCOMPLETE(Frame f) {
    next(f);
    unwind(f, EMPTY, null);
  }

  public void opRESUME(Frame f) {
    next(f);

    var t = f.active;
    f.active = t.parent;
    f.result = t.completion;
    f.env = t.outer;
    if (t.pendingError != null) throw t.pendingError;
    if (t.pendingJump != null) exitLoop(f, t.pendingJump, t.remainingHandlers);
    else if (t.pendingReturn != EMPTY) unwind(f, t.pendingReturn, null);
  }

  // Only the compatibility runner can compile a with statement.
  private Map<String, BindingCell> objectScope(JsObject obj) {
    return new AbstractMap<>() {
      public Set<Entry<String, BindingCell>> entrySet() {
        return Collections.emptySet();
      }

      public boolean containsKey(Object key) {
        if (!obj.has(key)) return false;
        Object excluded = read(obj, unscopablesKey);
        return !(excluded instanceof JsObject list && truth(read(list, key)));
      }

      public BindingCell get(Object key) {
        if (!containsKey(key)) return null;
        return new BindingCell(false, UNDEFINED) {
          @Override
          public Object get() {
            return read(obj, key);
          }

          @Override
          void set(Object next, boolean strict) {
            if (!JsProxy.put(RuntimeRealm.this, obj, key, next, obj) && strict)
              throw new GuestException("TypeError", "Read-only property");
          }
        };
      }
    };
  }

  public void opENTER(Frame f) {
    Instruction i = next(f);
    if (i.left() < 0) {
      f.env = new Environment(f.env, objectScope(box(f.regs[i.right()])));
      f.env.dynamic = true;
    } else enter(f, i);
  }

  public void opREGEXP(Frame f) {
    var i = next(f);
    regexes();
    f.regs[i.dest()] = new RegExp(this, (RegExp.Literal) i.data());
  }

  public void opREBIND(Frame f) {
    next(f);
    Environment copy = new Environment(f.env.parent);
    f.env.cells.forEach((key, c) -> copy.cells.put(key, new BindingCell(c.constant, c.value)));
    f.env = copy;
  }

  public void opLEAVE(Frame f) {
    next(f);

    f.env = f.env.parent;
  }

  public void opVALUE(Frame f) {
    var i = next(f);
    var d = i.dest();
    var data = i.data();
    var r = f.regs;
    r[d] = data;
  }

  public void opLOCALS(Frame f) {
    var i = next(f);
    if (i.right() != 0) Arrays.fill(f.regs, i.dest(), i.right(), UNDEFINED);
  }

  public void opRESET_LOCALS(Frame f) {
    var i = next(f);
    Arrays.fill(f.regs, i.left(), i.right(), EMPTY);
  }

  public void opREAD_LOCAL(Frame f) {
    var i = next(f);
    f.regs[i.dest()] = localValue(f, i);
  }

  private static Object localValue(Frame f, Instruction i) {
    Object value = f.regs[i.left()];
    if (value == EMPTY)
      throw new GuestException(
          "ReferenceError", "Uninitialized " + i.data(), GuestException.Origin.UNINITIALIZED);
    return value;
  }

  public void opWRITE_LOCAL(Frame f) {
    var i = next(f);
    var a = i.left();
    var b = i.right();
    var d = i.dest();
    var data = i.data();
    var r = f.regs;

    if (r[d] == EMPTY)
      throw new GuestException(
          "ReferenceError", "Uninitialized " + data, GuestException.Origin.UNINITIALIZED);
    if (b != 0) throw new GuestException("TypeError", "Assignment to constant " + data);
    r[d] = r[a];
  }

  public void opINIT(Frame f) {
    var i = next(f);
    var a = i.left();
    var data = i.data();
    var r = f.regs;
    f.env.cells.get(data).value = r[a];
  }

  public void opTYPE_NAME(Frame f) {
    var i = next(f);
    var d = i.dest();
    var data = i.data();
    var r = f.regs;

    if (i.right() != 0) {
      r[d] = typeOf(localValue(f, i));
      return;
    }
    BindingCell cell = f.env.find((String) data);
    r[d] = typeOf(cell == null ? read(globalObject, data) : cell.get());
  }

  public void opMOVE(Frame f) {
    var i = next(f);
    var a = i.left();
    var d = i.dest();
    var r = f.regs;
    r[d] = r[a];
  }

  public void opOPTIONAL(Frame f) {
    var i = next(f);
    var a = i.left();
    var b = i.right();
    var d = i.dest();
    var data = i.data();
    var r = f.regs;

    if (r[a] == null || r[a] == UNDEFINED) {
      r[d] = b == 1 ? true : UNDEFINED;
      f.pc = (Integer) data;
    }
  }

  public void opPRESENT(Frame f) {
    var i = next(f);
    var a = i.left();
    var data = i.data();
    var r = f.regs;

    if (r[a] != null && r[a] != UNDEFINED) f.pc = (Integer) data;
  }

  public void opTRUE(Frame f) {
    var i = next(f);
    var a = i.left();
    var data = i.data();
    var r = f.regs;

    if (truth(r[a])) f.pc = (Integer) data;
  }

  public void opGET(Frame f) {
    var i = next(f);
    var d = i.dest();
    var data = i.data();
    var r = f.regs;
    BindingCell cell = f.env.find((String) data);
    if (cell != null) r[d] = cell.get();
    else if (globalObject.has(data)) r[d] = read(globalObject, data);
    else
      throw new GuestException(
          "ReferenceError",
          "Unknown " + data + " at offset " + i.offset(),
          GuestException.Origin.UNBOUND_READ);
  }

  // Bumped whenever an environment that code may already have searched gains or loses a
  // binding. A cached lookup is valid while the epoch and the starting environment match.
  private long bindingEpoch;

  public void bindingsChanged() {
    bindingEpoch++;
  }

  // Whether a linked numeric callee is still what the name refers to. The lookup is only
  // repeated after some binding has changed, as the name caches do.
  private final class LinkCheck implements BooleanSupplier {
    private final Environment scope;
    private final String name;
    private final BindingCell cell;
    private final Closure target;
    private long epoch = -1;

    LinkCheck(Environment scope, String name, BindingCell cell, Closure target) {
      this.scope = scope;
      this.name = name;
      this.cell = cell;
      this.target = target;
    }

    @Override
    public boolean getAsBoolean() {
      if (epoch != bindingEpoch) {
        if (scope.cells.get(name) != cell) return false;
        epoch = bindingEpoch;
      }
      return cell.value == target;
    }
  }

  private static final class NameHit {
    Environment env;
    BindingCell cell;
    long epoch;
    int misses;
  }

  // GET from optimized code. A closure caches the binding each site found, so later calls
  // from the same scope skip the search. The cache lives on the closure, so it never keeps
  // another realm alive through shared code.
  public void cachedGet(Frame f, int site, int sites) {
    Closure c = f.callee;
    Object[] cache = c == null ? null : c.names;
    if (cache != null && cache[site] instanceof NameHit hit) {
      if (hit.env == f.env && hit.epoch == bindingEpoch) {
        Object value = hit.cell.value;
        if (value != EMPTY && !(value instanceof LazyBinding)) {
          hit.misses = 0;
          tick();
          f.regs[f.code.instructions().get(f.pc++).dest()] = value;
          return;
        }
      } else if (++hit.misses > 8) {
        // A scope made afresh on every pass through a loop never hits. A function's own scope
        // is new on every call but then hits for the rest of the call.
        opGET(f);
        return;
      }
    }
    var i = f.code.instructions().get(f.pc);
    opGET(f);
    if (c == null) return;
    // Only bindings found in ordinary environments; global object properties and object
    // scopes can change without an environment changing.
    String name = (String) i.data();
    for (Environment e = f.env; e != null; e = e.parent) {
      if (e.dynamic) return;
      BindingCell cell = e.cells.get(name);
      if (cell == null) continue;
      if (cell.getClass() != BindingCell.class) return;
      if (c.names == null) c.names = new Object[sites];
      NameHit hit = c.names[site] instanceof NameHit old ? old : new NameHit();
      hit.env = f.env;
      hit.cell = cell;
      hit.epoch = bindingEpoch;
      c.names[site] = hit;
      return;
    }
  }

  public void opRESOLVE(Frame f) {
    var i = next(f);
    String name = (String) i.data();
    for (Environment env = f.env; env != null; env = env.parent)
      if (env.cells.containsKey(name)) {
        f.regs[i.dest()] = true;
        return;
      }
    f.regs[i.dest()] = globalObject.has(name);
  }

  public void opSET(Frame f) {
    var i = next(f);
    var a = i.left();
    var data = i.data();
    var r = f.regs;

    if (i.right() != 0 && Boolean.FALSE.equals(r[i.right() - 1]) && f.code.legacyForTests()) {
      JsProxy.put(this, globalObject, data, r[a], globalObject);
      return;
    }
    if (i.right() != 0 && Boolean.FALSE.equals(r[i.right() - 1]))
      throw new GuestException(
          "ReferenceError", "Unresolvable assignment " + data, GuestException.Origin.UNBOUND_WRITE);
    var cell = f.env.writable((String) data);
    if (cell == null) {
      if (!globalObject.has(data)) throw new GuestException("ReferenceError", "Unknown " + data);
      if (!JsProxy.put(this, globalObject, data, r[a], globalObject))
        throw new GuestException("TypeError", "Global assignment rejected");
      return;
    }
    if (cell.constant) throw new GuestException("TypeError", "Assignment to constant " + data);
    cell.set(r[a], !f.code.legacyForTests());
  }

  public void opARRAY(Frame f) {
    var i = next(f);
    f.regs[i.dest()] = literal(i);
  }

  public void opOBJECT(Frame f) {
    var i = next(f);
    f.regs[i.dest()] = literal(i);
  }

  // The value of an OBJECT or ARRAY instruction.
  private JsObject literal(Instruction i) {
    var data = i.data();
    if (i.op() == Op.OBJECT)
      return data instanceof Layout initial ? initial.instantiate(this) : new Literal(this);
    if (data instanceof Elements initial) {
      if (arrayConstructor == null) ArrayBuiltins.arrays(this);
      var result = new JsObject(this, arrayPrototype, initial.instantiate(this));
      result.array = true;
      return result;
    }
    return array((Integer) data);
  }

  private void prepareConstruction(Frame f, Object[] args, JsObject target) {
    f.constructing = true;
    f.newTarget = target;
    if (f.callee.derived) {
      f.receiver = new DerivedThis(f.callee, target);

      if (f.callee.implicit) superCall(f, args, f.callee.prototype);
    } else {
      Object proto = read(target, "prototype");
      f.receiver =
          new JsObject(
              this, proto instanceof JsObject o ? o : functionRealm(target).objectPrototype);
      ClassDefinition.initialize(this, (JsObject) f.receiver, f.callee.initializers);
    }
  }

  private int superDepth;

  private Object superCall(Frame f, Object[] args, JsObject base) {
    if (!(f.receiver instanceof DerivedThis binding))
      throw new GuestException("ReferenceError", "Invalid super call");
    JsObject target = binding.target;
    Object value;
    if (base instanceof JsProxy || base instanceof Bound || base != null && base.owner != this) {
      if (!constructor(base)) throw new GuestException("TypeError", "Invalid base constructor");
      value = constructReflect(base, args, target);
    } else if (base instanceof Closure c) {
      if (superDepth >= 128) cancel();
      superDepth++;
      try {
        Frame call = frame(c, args, Frame.DISCARD);
        prepareConstruction(call, args, target);
        value = execute(call);
      } finally {
        superDepth--;
      }
    } else {
      if (base instanceof Builtin b) {
        if (b.construct instanceof TargetConstructor) value = b.construct.apply(target, args);
        else if (b.construct != null) value = b.construct.apply(UNDEFINED, args);
        else if (b == arrayConstructor) value = b.body.apply(UNDEFINED, args);
        else if (b == promiseConstructor)
          value = PromiseBuiltins.constructPromise(this, arg(args, 0));
        else if (b == objectConstructor || b.get("prototype") == iteratorPrototype)
          value = new JsObject(this, objectPrototype);
        else throw new GuestException("TypeError", "Invalid base constructor");
      } else if (base instanceof ErrorConstructor error) {
        value = error.invoke(args);
      } else throw new GuestException("TypeError", "Missing base constructor");
      if (!(base instanceof Builtin b && b.construct instanceof TargetConstructor)
          && value instanceof JsObject obj
          && target.get("prototype") instanceof JsObject proto) obj.prototype = proto;
    }
    if (binding.value != EMPTY) throw new GuestException("ReferenceError", "Duplicate super call");
    binding.value = requireObject(value);
    ClassDefinition.initialize(this, (JsObject) value, binding.constructor.initializers);
    return value;
  }

  public void opNEW_TARGET(Frame f) {
    var i = next(f);
    f.regs[i.dest()] = f.newTarget == null ? UNDEFINED : f.newTarget;
  }

  public void opSUPER(Frame f) {
    var i = next(f);
    if ((boolean) i.data()) {
      if (f.receiver instanceof DerivedThis binding && binding.value == EMPTY)
        throw new GuestException("ReferenceError", "Missing super call").completionOf(f.callee);
      if (f.home() == null) throw new GuestException("ReferenceError", "Missing home object");
      f.regs[i.dest()] = f.home().prototype;
    } else {
      JsObject base =
          f.receiver instanceof DerivedThis binding ? binding.constructor.prototype : null;
      f.regs[i.dest()] = new Builtin(this, "super", 0, (s, a) -> superCall(f, a, base));
    }
  }

  public void opTHIS(Frame f) {
    Object receiver = f.receiver instanceof DerivedThis binding ? binding.value : f.receiver;
    if (receiver == EMPTY) throw new GuestException("ReferenceError", "Must call super first");
    var i = next(f);
    var d = i.dest();
    var r = f.regs;
    if (i.data() == Boolean.TRUE && !(receiver instanceof JsObject))
      f.receiver =
          receiver = receiver == null || receiver == UNDEFINED ? globalObject : box(receiver);
    r[d] = receiver;
  }

  public void opDEFINE(Frame f) {
    var i = next(f);
    var a = i.left();
    var b = i.right();
    var data = i.data();
    var r = f.regs;
    define(i, r[a], data instanceof Integer slot ? r[slot] : null, r[b]);
  }

  private void define(Instruction i, Object target, Object computed, Object value) {
    Object key = i.data() instanceof Integer ? propertyKey(computed) : i.data();
    ((JsObject) target).write(key, value);
  }

  public void opGETTER(Frame f) {
    var i = next(f);
    var a = i.left();
    var b = i.right();
    var data = i.data();
    var r = f.regs;

    if (data instanceof Integer slot) data = propertyKey(r[slot]);
    var props = ((JsObject) r[a]).properties;
    PropertyAccessor prior =
        props.get(data) instanceof PropertyAccessor acc ? acc : new PropertyAccessor(null, null);
    Closure fn = (Closure) r[b];
    props.put(
        data,
        i.op() == Op.GETTER
            ? new PropertyAccessor(fn, prior.write())
            : new PropertyAccessor(prior.read(), fn));
  }

  public void opPUT(Frame f) {
    var i = next(f);
    var a = i.left();
    var b = i.right();
    var data = i.data();
    var r = f.regs;

    if (r[a] == null || r[a] == UNDEFINED) throw new GuestException("TypeError", "Nullish base");
    Object key = data instanceof Integer slot ? propertyKey(r[slot]) : data;
    if (key instanceof PrivateName p) {
      key = f.env.resolve(p.id()).value;
      if (!(r[a] instanceof JsObject receiver) || !receiver.properties.containsKey(key))
        throw new GuestException("TypeError", "Invalid private receiver");
    }
    if (f.code.legacyForTests()
        && !(key instanceof Brand)
        && !(r[a] instanceof JsObject mapped
            && mapped.properties.get(key) instanceof BindingCell)) {
      Object receiver = i.dest() > 0 ? r[i.dest() - 1] : r[a];
      JsProxy.put(this, box(r[a]), key, r[b], receiver);
      return;
    }
    if (i.dest() > 0 || !(r[a] instanceof JsObject)) {
      Object receiver = i.dest() > 0 ? r[i.dest() - 1] : r[a];
      JsObject base = i.dest() > 0 ? requireObject(r[a]) : box(r[a]).prototype;
      if (!JsProxy.put(this, base, key, r[b], receiver))
        throw new GuestException("TypeError", "Property assignment rejected");
      return;
    }
    JsObject o = (JsObject) r[a];
    if (!(key instanceof Brand) && o instanceof JsProxy proxy) {
      if (!JsProxy.put(this, proxy, key, r[b], proxy))
        throw new GuestException("TypeError", "Proxy rejected assignment");
      return;
    }
    if (o instanceof TypedArray t && t.indexed(key)) {
      t.write(key, r[b]);
      return;
    }
    if (o instanceof ModuleNamespace) throw new GuestException("TypeError", "Read-only namespace");
    if (!(key instanceof Brand) && !o.properties.containsKey(key)) {
      JsObject proto = o.prototype;
      for (; proto != null; proto = proto.prototype) {
        if (proto instanceof JsProxy || proto instanceof TypedArray typed && typed.indexed(key)) {
          if (!JsProxy.put(this, proto, key, r[b], o))
            throw new GuestException("TypeError", "Property assignment rejected");
          return;
        }
        if (proto instanceof ModuleNamespace || proto.properties.containsKey(key)) break;
      }
      // A first expando with no inherited descriptor needs only one prototype walk.
      if (proto == null && o.properties == JsObject.EMPTY_PROPERTIES && o.extensible) {
        o.putOwn(key, r[b]);
        return;
      }
    }
    Object current = key instanceof Brand ? o.properties.get(key) : o.get(key);
    if (current instanceof BindingCell mapped) {
      if (mapped.constant) {
        throw new GuestException("TypeError", "Read-only property");
      }
      if (o.properties.containsKey(key)) mapped.value = r[b];
      else o.write(key, r[b]);
      return;
    }
    if (current instanceof PropertyAccessor acc) {
      if (acc.write() == null) {
        throw new GuestException("TypeError", "No setter");
      }
      if (!(acc.write() instanceof Closure setterFn) || setterFn.owner != this) {
        invokeCallback(acc.write(), o, r[b]);
        return;
      }
      Frame setter = frame(acc.write(), new Object[] {r[b]}, Frame.DISCARD);
      setter.receiver = o;
      {
        setter.caller = f;
        f.child = setter;
      }
    } else if (key instanceof Brand) {
      if (!o.attributes(key).writable()) throw new GuestException("TypeError", "Private method");
      o.properties.put(key, r[b]);
    } else if ((o.extensible || o.properties.containsKey(key)) && o.writable(key)) {
      if (o.array) o.write(key, r[b], true);
      else o.write(key, r[b]);
    } else throw new GuestException("TypeError", "Read-only property");
  }

  public void opPROTO(Frame f) {
    var i = next(f);
    var a = i.left();
    var b = i.right();
    var r = f.regs;

    if (r[b] == null || r[b] instanceof JsObject) ((JsObject) r[a]).prototype = (JsObject) r[b];
  }

  public void opPROPERTY_KEY(Frame f) {
    var i = next(f);
    Object base = f.regs[i.right()];
    if (base == null || base == UNDEFINED) throw new GuestException("TypeError", "Nullish base");
    f.regs[i.dest()] = propertyKey(f.regs[i.left()]);
  }

  public Object primitiveRead(Object property, Object receiver) {
    if (property instanceof PropertyAccessor ac)
      return ac.read() == null ? UNDEFINED : invokeCallback(ac.read(), receiver);
    return property;
  }

  public void opPROPERTY(Frame f) {
    var i = next(f);
    var a = i.left();
    var d = i.dest();
    var data = i.data();
    var r = f.regs;

    if (r[a] == null || r[a] == UNDEFINED) throw new GuestException("TypeError", "Nullish base");
    Object key = data instanceof Integer slot ? propertyKey(r[slot]) : data;
    if (key instanceof PrivateName p) {
      key = f.env.resolve(p.id()).value;
      if (!(r[a] instanceof JsObject receiver) || !receiver.properties.containsKey(key))
        throw new GuestException("TypeError", "Invalid private receiver");
    }
    if ("caller".equals(key) && r[a] instanceof Closure fn && fn.code.legacyForTests()) {
      Activation active = f;
      while (active != null && active.callee != fn) active = active.caller;
      Activation caller = active == null ? null : active.caller;
      r[d] = caller != null && caller.body().legacyForTests() ? caller.callee : null;
      return;
    }
    if (r[a] instanceof GuestException err) {
      if (key.equals("constructor")) {
        var ctor = globals.cells.get(err.kind().jsName());
        r[d] = ctor == null ? UNDEFINED : ctor.get();
        return;
      }
      if (key.equals("name")) r[d] = err.kind().jsName();
      else if (key.equals("message")) r[d] = err.detail();
      else {
        ErrorBuiltins.errors(this);
        r[d] = baseError.proto.get(key);
      }
      return;
    }
    if (r[a] instanceof Double || r[a] instanceof Boolean || r[a] instanceof Symbol) {
      if (r[a] instanceof Symbol) SymbolBuiltins.symbols(this);
      else NumberBuiltins.numbers(this);
      r[d] =
          primitiveRead(
              (r[a] instanceof Double
                      ? numberPrototype
                      : r[a] instanceof Boolean ? booleanPrototype : symbolPrototype)
                  .lookup(key, r[a]),
              r[a]);
      return;
    }
    if (r[a] instanceof BigInteger) {
      NumberBuiltins.numbers(this);
      r[d] = primitiveRead(bigIntPrototype.lookup(key, r[a]), r[a]);
      return;
    }
    if (r[a] instanceof String text) {
      long index = JsObject.index(key);
      if (key.equals("length")) r[d] = (double) text.length();
      else
        r[d] =
            index >= 0 && index < text.length()
                ? String.valueOf(text.charAt((int) index))
                : primitiveRead(StringBuiltins.stringMethod(this, key, r[a]), r[a]);
      return;
    }
    if (r[a] instanceof JsObject o) {
      Object value =
          key instanceof Brand
              ? o.properties.get(key)
              : i.right() > 0 ? o.lookup(key, r[i.right() - 1]) : o.get(key);
      if (value instanceof BindingCell mapped) {
        r[d] = mapped.get();
        return;
      }
      if (value instanceof PropertyAccessor acc) {
        if (acc.read() == null && key instanceof Brand)
          throw new GuestException("TypeError", "Private accessor has no getter");
        if (acc.read() == null) r[d] = UNDEFINED;
        else {
          if (!(acc.read() instanceof Closure getterFn) || getterFn.owner != this) {
            r[d] = invokeCallback(acc.read(), i.right() > 0 ? r[i.right() - 1] : o);
            return;
          }
          Frame getter = frame(acc.read(), new Object[0], d);
          getter.receiver = i.right() > 0 ? r[i.right() - 1] : o;
          {
            getter.caller = f;
            f.child = getter;
          }
        }
      } else r[d] = value;
      return;
    }
    if (!(r[a] instanceof HostNamespace ns))
      throw new GuestException("TypeError", "Expected host namespace");
    r[d] = ns.methods().get(key);
    if (r[d] == null) r[d] = UNDEFINED;
  }

  public void opCLASS(Frame f) {
    var i = next(f);
    var d = i.dest();
    var data = i.data();
    var r = f.regs;
    r[d] = ClassDefinition.createClass(this, (ClassBody) data, f, i.left() != 0);
    if (i.left() != 0) f.env = f.env.parent;
  }

  public void opNAME(Frame f) {
    var i = next(f);
    Closure fn = (Closure) f.regs[i.left()];
    if (!"".equals(fn.properties.get("name"))) return;
    Object key = ClassDefinition.nameKey(this, f, i.data());
    String name = Values.functionName(key);
    fn.properties.put("name", (i.right() == 1 ? "get " : i.right() == 2 ? "set " : "") + name);
  }

  public void opFUNCTION(Frame f) {
    var i = next(f);
    var d = i.dest();
    var data = i.data();
    var r = f.regs;

    Closure fn;
    if (data instanceof NamedFunction named) {
      Environment lexical = new Environment(f.env);
      fn = new Closure(this, named.code(), lexical);
      lexical.cells.put(named.id(), new BindingCell(true, fn));
      fn.properties.put("name", named.id());
    } else fn = new Closure(this, (Code) data, f.env);
    fn.method = i.right() != 0;
    if (fn.method) fn.home = (JsObject) r[i.left()];
    if (fn.code.arrow()) {
      fn.lexicalThis = f.receiver;
      fn.lexicalTarget = f.newTarget;
      fn.home = f.home();
    }
    r[d] = fn;
  }

  public void opEVAL(Frame f) {
    if (shadowPrototype == null) {
      invoke(f);
      return;
    }
    // An exported function can construct a ShadowRealm long after linking.
    // Its resolver and canonical importer still come from that function's module.
    Frame previous = shadowCaller;
    shadowCaller = f;
    try {
      invoke(f);
    } finally {
      shadowCaller = previous;
    }
  }

  @SuppressWarnings("unchecked")
  private void invoke(Frame f) {
    var i = next(f);
    var a = i.left();
    var b = i.right();
    var d = i.dest();
    var data = i.data();
    var r = f.regs;

    var indices = (List<Integer>) data;
    // Keep primitive arguments in registers, including the first call when
    // the compiler can prove the argument expressions numeric.
    if (i.op() == Op.CALL
        && execution != ExecutionMode.BASELINE
        && r[a] instanceof Closure fn
        && fn.owner == this
        && !fn.classConstructor
        && f.depth <= NUMERIC_CALLER_DEPTH
        && indices.size() <= 2
        && indices.size() == fn.code.params().size()) {
      Object x = indices.isEmpty() ? 0d : r[indices.getFirst()];
      Object y = indices.size() < 2 ? 0d : r[indices.get(1)];
      if (x instanceof Double left && y instanceof Double right) {
        if (!fn.attempted
            && (execution == ExecutionMode.EAGER
                || fn.calls >= 63
                || f.program.numericCall(f.pc - 1))) promote(fn);
        NumericCompiler fast = fn.compiled;
        // A tail call takes the general path, where the callee replaces this frame and its
        // remaining steps are never taken. Numeric code has no activations, so it does not
        // run where stacks are captured.
        if (fast != null && fast.primitive && fast.valid() && trace == null && !canTailCall(f)) {
          compiledCalls++;
          r[d] = fast.direct(this, left, right);
          return;
        }
      }
    }
    if (i.op() == Op.CALL
        && r[a] instanceof Builtin builtin
        && builtin.owner == this
        && indices.size() == 1) {
      Object value = unaryBuiltin(builtin.body, r[indices.getFirst()]);
      if (value != EMPTY) {
        r[d] = value;
        return;
      }
    }
    // A fixed-size array here can be eliminated when the JVM inlines the constructor.
    if (i.op() == Op.CONSTRUCT
        && r[a] instanceof Builtin ctor
        && ctor.owner == this
        && ctor.construct != null
        && ctor != promiseConstructor
        && indices.size() == 1) {
      Object x = r[indices.getFirst()];
      if (!(x instanceof Spread)) {
        r[d] = ctor.construct.apply(UNDEFINED, new Object[] {x});
        return;
      }
    }
    // Keep the varargs arrays passed to public HostFunction callbacks independent.
    Object[] args =
        indices.isEmpty() && r[a] instanceof Builtin ? NO_ARGUMENTS : new Object[indices.size()];
    boolean spread = false;
    for (int k = 0; k < args.length; k++) {
      args[k] = r[indices.get(k)];
      spread |= args[k] instanceof Spread;
    }
    if (spread) {
      var all = new ArrayList<Object>();
      for (Object value : args) {
        if (value instanceof Spread list) all.addAll(list.values());
        else all.add(value);
      }
      args = all.toArray();
    }
    if (r[a] instanceof JsObject foreign
        && foreign.owner != this
        && !(foreign instanceof JsProxy)) {
      r[d] = callRelated(foreign, b < 0 ? UNDEFINED : r[b], args, i.op() == Op.CONSTRUCT);
      return;
    }
    if (r[a] instanceof Closure fn && fn.classConstructor && i.op() != Op.CONSTRUCT)
      throw new GuestException("TypeError", "Class requires new");
    if (r[a] instanceof JsProxy proxy) {
      Object[] actual = args;
      r[d] =
          boundary(
              () ->
                  proxy.invoke(
                      this, b < 0 ? UNDEFINED : r[b], actual, i.op() == Op.CONSTRUCT, proxy));
    } else if (i.op() == Op.EVAL && r[a] == evalFunction) r[d] = evaluate(arg(args, 0), f);
    else if (i.op() == Op.CONSTRUCT && promiseConstructor != null && r[a] == promiseConstructor)
      r[d] = PromiseBuiltins.constructPromise(this, arg(args, 0));
    else if (i.op() == Op.CONSTRUCT && r[a] instanceof Builtin ctor && ctor.construct != null)
      r[d] = ctor.construct.apply(UNDEFINED, args);
    else if (r[a] instanceof Builtin nativeFn
        && (i.op() != Op.CONSTRUCT
            || nativeFn == arrayConstructor
            || nativeFn == objectConstructor))
      r[d] = nativeFn.body.apply(b < 0 ? UNDEFINED : r[b], args);
    else if (r[a] instanceof ErrorConstructor ctor) {
      ErrorValue error = (ErrorValue) ctor.invoke(args);
      if (trace == null) error.capture(f);
      r[d] = error;
    } else if (i.op() == Op.CONSTRUCT) {
      Frame called = frame(r[a], args, d);
      if (called.callee.method
          || called.code.arrow()
          || called.code.generator()
          || called.code.async())
        throw new GuestException("TypeError", "Generator is not constructible");
      prepareConstruction(called, args, called.callee);
      {
        called.caller = f;
        f.child = called;
      }
    } else if (r[a] instanceof StringPadding pad) r[d] = pad.apply(b < 0 ? UNDEFINED : r[b], args);
    else if (r[a] instanceof HostFunction h) {
      r[d] = invokeHost(h, args);
    } else {
      if (r[a] instanceof Closure fn && fn.owner == this && f.depth <= NUMERIC_CALLER_DEPTH) {
        Object v = specialized(fn, args, f);
        if (v != EMPTY) {
          r[d] = v;
          return;
        }
      }
      var called = frame(r[a], args, d);
      if (b >= 0 && !called.code.arrow()) called.receiver = r[b];
      if (called.code.async()) r[d] = boundary(() -> start(called));
      else if (called.code.generator()) r[d] = GeneratorBuiltins.generator(this, called);
      else if (called.opt != null
          && i.op() == Op.CALL
          && f.nesting < DIRECT_NESTING
          && f.depth <= CALLER_DEPTH
          && !f.program.tailCall(f.pc - 1)) runDirect(f, called, d);
      else {
        called.caller = f;
        f.child = called;
      }
    }
  }

  public void opRESULT(Frame f) {
    var i = next(f);
    var a = i.left();
    var r = f.regs;

    if (f.dest == Frame.SCRIPT) f.result = r[a];
  }

  public void opRETURN(Frame f) {
    var i = next(f);
    var a = i.left();
    var r = f.regs;

    unwind(f, r[a], null);
  }

  public void opSAVE_ENV(Frame f) {
    var i = next(f);
    var d = i.dest();
    var r = f.regs;
    r[d] = f.env;
  }

  public void opEXIT_LOOP(Frame f) {
    var i = next(f);
    exitLoop(f, i, i.right());
  }

  // A jump crosses only handlers between its source and its lexical target.
  // Each finally can suspend, or replace the jump with another completion.
  private void exitLoop(Frame f, Instruction jump, int handlers) {
    while (handlers > 0) {
      handlers--;
      ActiveTry t = f.active;
      if (t.pendingError instanceof HostAbort abort) throw abort;
      f.env = t.outer;
      if (!t.cleaning && t.handler.cleanup() >= 0) {
        t.cleaning = true;
        t.pendingJump = jump;
        t.remainingHandlers = handlers;
        t.completion = f.result;
        f.result = UNDEFINED;
        f.pc = t.handler.cleanup();
        return;
      }
      f.active = t.parent;
    }
    f.env = (Environment) f.regs[jump.left()];
    f.pc = (Integer) jump.data();
  }

  public void opKEYS(Frame f) {
    var i = next(f);
    var a = i.left();
    var d = i.dest();
    var r = f.regs;
    r[d] = r[a] == null || r[a] == UNDEFINED ? Collections.emptyIterator() : box(r[a]).enumerate();
  }

  public void opNEXT(Frame f) {
    var i = next(f);
    Object source = f.regs[i.left()];
    if (source instanceof Cursor values) {
      f.regs[i.dest()] = values.step(false);
      if (values.done) f.pc = (int) i.data();
    } else {
      Iterator<?> keys = (Iterator<?>) source;
      if (keys.hasNext()) f.regs[i.dest()] = keys.next();
      else f.pc = (int) i.data();
    }
  }

  public void opDELETE(Frame f) {
    var i = next(f);
    var a = i.left();
    var d = i.dest();
    var data = i.data();
    var r = f.regs;

    // Identifier deletion is emitted only for non-strict test code.
    if (a < 0) {
      for (Environment env = f.env; env != null && env != globals; env = env.parent) {
        if (env.cells.containsKey(data)) {
          r[d] = false;
          return;
        }
      }
      if (!globalObject.attributes(data).configurable()) {
        r[d] = false;
        return;
      }
      globals.cells.remove(data);
      bindingsChanged();
      globalObject.remove(data);
      r[d] = true;
      return;
    }
    if (i.right() > 0) throw new GuestException("ReferenceError", "Cannot delete super property");
    Object key = data instanceof Integer slot ? propertyKey(r[slot]) : data;
    if (key instanceof PrivateName p) {
      key = f.env.resolve(p.id()).value;
      if (!(r[a] instanceof JsObject receiver) || !receiver.properties.containsKey(key))
        throw new GuestException("TypeError", "Invalid private receiver");
    }
    if (r[a] == null || r[a] == UNDEFINED)
      throw new GuestException("TypeError", "Missing receiver");
    if (f.code.legacyForTests()) {
      r[d] = JsProxy.delete(box(r[a]), key);
      return;
    }
    if (r[a] instanceof JsProxy proxy) {
      boolean ok = JsProxy.delete(proxy, key);
      if (!ok) throw new GuestException("TypeError", "Proxy rejected deletion");
      r[d] = ok;
      return;
    }
    if (r[a] instanceof String text
        && (key.equals("length")
            || JsObject.index(key) >= 0 && JsObject.index(key) < text.length()))
      throw new GuestException("TypeError", "String property is not configurable");
    if (r[a] instanceof JsObject target) {
      target.materializePrototype(key);
      if (target instanceof TypedArray t && t.validIndex(key)
          || !target.attributes(key).configurable()
          || target == globalObject
              && target.properties.get(key) instanceof BindingCell c
              && !c.intrinsic) {
        throw new GuestException("TypeError", "Cannot delete property");
      } else {
        if (target == globalObject) {
          globals.cells.remove(key);
          bindingsChanged();
        }
        target.remove(key);
        r[d] = true;
      }
    } else r[d] = true;
  }

  public void opJUMP(Frame f) {
    var i = next(f);
    var data = i.data();
    f.pc = (Integer) data;
  }

  public void opFALSE(Frame f) {
    var i = next(f);
    var a = i.left();
    var data = i.data();
    var r = f.regs;

    if (!truth(r[a])) f.pc = (Integer) data;
  }

  public void opADD(Frame f) {
    var i = next(f);
    var a = i.left();
    var b = i.right();
    var d = i.dest();
    var r = f.regs;

    if (r[a] instanceof Double left && r[b] instanceof Double right)
      r[d] = Values.boxedNumber(left + right);
    else r[d] = Values.binary("+", r[a], r[b]);
  }

  public void opLESS(Frame f) {
    var i = next(f);
    var a = i.left();
    var b = i.right();
    var d = i.dest();
    var r = f.regs;

    if (r[a] instanceof Double left && r[b] instanceof Double right) r[d] = left < right;
    else r[d] = Values.binary("<", r[a], r[b]);
  }

  public void opPRIVATE_IN(Frame f) {
    var i = next(f);
    Object receiver = f.regs[i.left()];
    if (!(receiver instanceof JsObject
        || receiver instanceof HostFunction
        || receiver instanceof GuestException))
      throw new GuestException("TypeError", "Private membership requires an object");
    Object brand = f.env.resolve((String) i.data()).value;
    f.regs[i.dest()] = receiver instanceof JsObject obj && obj.properties.containsKey(brand);
  }

  public void opBINARY(Frame f) {
    var i = next(f);
    var a = i.left();
    var b = i.right();
    var d = i.dest();
    var data = i.data();
    var r = f.regs;
    r[d] = Values.binary((String) data, r[a], r[b]);
  }

  public void opUPDATE(Frame f) {
    var i = next(f);
    var a = i.left();
    var b = i.right();
    var d = i.dest();
    var data = i.data();
    var r = f.regs;

    Object primitive = numericPrimitive(r[a]);
    boolean increment = data.equals("++");
    if (primitive instanceof BigInteger n) {
      r[b] = n;
      r[d] = increment ? n.add(BigInteger.ONE) : n.subtract(BigInteger.ONE);
    } else {
      double n = number(primitive);
      r[b] = primitive instanceof Double ? primitive : Values.boxedNumber(n);
      r[d] = Values.boxedNumber(increment ? n + 1 : n - 1);
    }
  }

  public void opUNARY(Frame f) {
    var i = next(f);
    var a = i.left();
    var d = i.dest();
    var data = i.data();
    var r = f.regs;
    r[d] =
        switch ((String) data) {
          case "~" -> Values.bitNot(numericPrimitive(r[a]));
          case "!" -> !truth(r[a]);
          case "-" -> Values.negate(numericPrimitive(r[a]));
          case "string" -> string(r[a]);
          case "typeof" -> typeOf(r[a]);
          case "void" -> UNDEFINED;
          default -> number(r[a]);
        };
  }

  // A loop in code still running in baseline, either because it had not been compiled when the
  // activation began or because it left optimized code. Enter optimized code at the loop header.
  private void backEdge(Frame f) {
    if (f.yieldSlot >= 0 || ++f.loops < (f.callee == null ? 64 : 16)) return;
    f.loops = 0;
    var code = optimized(f.code, f.regs);
    if (code != null && code.enters(f.pc)) f.opt = code;
  }

  // Generic optimized code at a loop header with every live register in the frame.
  public boolean loopHot(Frame f) {
    if (f.yieldSlot >= 0) return false;
    var code = f.code.methods().hot(f.code, f.regs);
    if (code == null || code == f.opt || !code.enters(f.pc)) return false;
    f.opt = code;
    return true;
  }

  private static boolean canTailCall(Frame f) {
    if (f.constructing || !f.program.tailCall(f.pc - 1)) return false;
    for (ActiveTry t = f.active; t != null; t = t.parent) {
      if (t.pendingError instanceof HostAbort
          || !t.cleaning && (!t.caught || t.handler.cleanup() >= 0)) return false;
    }
    return true;
  }

  GuestStack trace;

  public void enableStack() {
    trace = new GuestStack();
  }

  public List<JsFrame> stackTrace() {
    return trace == null ? List.of() : trace.snapshot();
  }

  public List<JsFrame> errorStack(Object value) {
    return value instanceof ErrorValue error ? error.frames : List.of();
  }

  public Object execute(Frame first) {
    if (trace == null) return executeFrames(first);
    if (trace.active != null) trace.callers.push(trace.active);
    try {
      return executeFrames(first);
    } finally {
      trace.active = trace.callers.poll();
    }
  }

  private Object executeFrames(Frame first) {
    if (first.callee != null && first.callee.classConstructor && !first.constructing)
      throw new GuestException("TypeError", "Class requires new");
    Frame top = first;
    int depth = 1;
    while (true) {
      if (depth > GUEST_DEPTH) cancel();
      Frame f = top;
      if (trace != null) trace.active = f;

      try {
        // Completion errors from a derived constructor belong to its caller.
        if (f.pc == f.code.instructions().size()) {
          tick();
          top = (Frame) f.caller;
          depth--;
          if (f.constructing
              && !(f.result instanceof JsObject
                  || f.result instanceof HostFunction
                  || f.result instanceof GuestException)) {
            if (f.callee.derived && f.result != UNDEFINED)
              throw new GuestException("TypeError", "Invalid derived constructor return")
                  .completionOf(f.callee);
            f.result = f.receiver instanceof DerivedThis binding ? binding.value : f.receiver;
            if (f.result == EMPTY)
              throw new GuestException("ReferenceError", "Missing super call")
                  .completionOf(f.callee);
          }
          if (top == null) return f.result;
          if (f.dest != Frame.DISCARD) top.regs[f.dest] = f.result;
          continue;
        }

        f.depth = depth;
        f.nesting = 0;
        if (f.program == null) f.program = CompiledBody.baseline(f.code);
        if (f.opt != null && f.opt.run(this, f)) optimizedRuns++;
        else {
          f.opt = null;
          int from = f.pc;
          f.program.run(this, f);
          if (f.pc <= from && f.child == null && execution != ExecutionMode.BASELINE) backEdge(f);
        }
        if (f.yieldSlot >= 0) return f.regs[f.suspension().left()];
        // Optimized callers that ran callees directly may hand over a chain of suspended frames.
        while (f.child != null) {
          Frame next = f.child;
          f.child = null;
          if (canTailCall(f)) {
            next.caller = f.caller;
            next.dest = f.dest;
          } else depth++;
          f = next;
          top = next;
        }

      } catch (GuestException | HostAbort e) {
        if (e instanceof HostAbort abort) unwindAbort(abort);
        else if (e.kind() == JsException.Kind.CANCELLED) throw e;
        if (trace != null && e instanceof GuestException guest && guest.frames().isEmpty())
          guest.capture(stackTrace());
        JsException pending = e;
        while (top != null) {
          pending = transfer(top, EMPTY, pending);
          if (pending == null) break;
          top = (Frame) top.caller;
          depth--;
        }
        if (pending != null) throw pending;
      }
    }
  }
}
