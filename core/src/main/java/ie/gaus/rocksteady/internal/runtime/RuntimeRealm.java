package ie.gaus.rocksteady.internal.runtime;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.Engine.display;
import static ie.gaus.rocksteady.internal.runtime.Values.EMPTY;
import static ie.gaus.rocksteady.internal.runtime.Values.NO_ARGUMENTS;
import static ie.gaus.rocksteady.internal.runtime.Values.arg;
import static ie.gaus.rocksteady.internal.runtime.Values.flat;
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
import ie.gaus.rocksteady.internal.bytecode.HostNumbers;
import ie.gaus.rocksteady.internal.bytecode.OptimizedCode;
import ie.gaus.rocksteady.internal.bytecode.TierPolicy;
import ie.gaus.rocksteady.internal.compiler.Instructions;
import ie.gaus.rocksteady.internal.compiler.Instructions.Binding;
import ie.gaus.rocksteady.internal.compiler.Instructions.Code;
import ie.gaus.rocksteady.internal.compiler.Instructions.Handler;
import ie.gaus.rocksteady.internal.compiler.Instructions.Instruction;
import ie.gaus.rocksteady.internal.compiler.Instructions.Op;
import ie.gaus.rocksteady.internal.compiler.ScriptCompiler;
import ie.gaus.rocksteady.internal.compiler.ScriptCompiler.ClassBody;
import ie.gaus.rocksteady.internal.compiler.ScriptCompiler.NamedFunction;
import ie.gaus.rocksteady.internal.compiler.ScriptCompiler.PrivateName;
import ie.gaus.rocksteady.internal.compiler.ScriptCompiler.Template;
import ie.gaus.rocksteady.internal.modules.ModuleGraph;
import ie.gaus.rocksteady.internal.modules.ModuleInstance;
import ie.gaus.rocksteady.internal.modules.ModuleNamespace;
import ie.gaus.rocksteady.internal.objects.ArgumentsObject;
import ie.gaus.rocksteady.internal.objects.ArrayMap;
import ie.gaus.rocksteady.internal.objects.CachePolicy;
import ie.gaus.rocksteady.internal.objects.ElementSites;
import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.objects.PropertyAccessor;
import ie.gaus.rocksteady.internal.objects.PropertyAttributes;
import ie.gaus.rocksteady.internal.objects.PropertyCache;
import ie.gaus.rocksteady.internal.objects.PropertyCache.Elements;
import ie.gaus.rocksteady.internal.objects.PropertyCache.Layout;
import ie.gaus.rocksteady.internal.objects.PropertyCache.Literal;
import ie.gaus.rocksteady.internal.objects.PropertyDescriptors;
import ie.gaus.rocksteady.internal.objects.Shape;
import ie.gaus.rocksteady.internal.objects.ShapedMap;
import ie.gaus.rocksteady.internal.objects.Symbol;
import ie.gaus.rocksteady.internal.regexp.RegExp;
import ie.gaus.rocksteady.internal.regexp.RegExpBuiltins;
import ie.gaus.rocksteady.internal.regexp.RegExpState;
import ie.gaus.rocksteady.internal.runtime.Errors.ErrorConstructor;
import ie.gaus.rocksteady.internal.runtime.Errors.ErrorValue;
import ie.gaus.rocksteady.internal.runtime.Functions.Bound;
import ie.gaus.rocksteady.internal.runtime.Functions.Brand;
import ie.gaus.rocksteady.internal.runtime.Functions.Builtin;
import ie.gaus.rocksteady.internal.runtime.Functions.Closure;
import ie.gaus.rocksteady.internal.runtime.Functions.DerivedThis;
import ie.gaus.rocksteady.internal.runtime.Functions.NativeBody;
import ie.gaus.rocksteady.internal.runtime.Functions.NumericUnary;
import ie.gaus.rocksteady.internal.runtime.Functions.TargetConstructor;
import ie.gaus.rocksteady.internal.runtime.Values.SmallIntegers;
import java.math.BigInteger;
import java.nio.file.*;
import java.util.*;
import java.util.function.*;

/** A JavaScript global environment and job queue confined to the thread that created it. */
public final class RuntimeRealm {
  private final ExecutionMode execution;
  public long cacheHits;
  // Calls that ran in a frame, newly built or reused. Tests use it to check that a call took a
  // path without one, whichever tier provided it.
  private long framedCalls;
  long optimizedRuns, deoptimizations, exits, framelessCalls;

  // The test JVM counts the runs of optimized code and the frameless calls for diagnostics. Other
  // JVMs leave the counts out of the call paths.
  public static final boolean COUNTERS = Boolean.getBoolean("rocksteady.counters");
  // Framed calls that found no optimized code, so ran baseline from their first instruction.
  private long baselineCalls;
  // Shaped lookups an inline cache could not answer. Only counted where the cache is refilled.
  public long cacheMisses;

  public long propertyCacheHits() {
    check();
    return cacheHits;
  }

  public Map<String, Long> diagnostics() {
    check();
    var counters = new LinkedHashMap<String, Long>();
    counters.put("optimizedRuns", optimizedRuns + framelessCalls);
    counters.put("framelessCalls", framelessCalls);
    counters.put("framedCalls", framedCalls);
    counters.put("deoptimizations", deoptimizations);
    counters.put("optimizedExits", exits);
    counters.put("moduleCodeHits", scripts.moduleCodeHits());
    counters.put("propertyCacheHits", cacheHits);
    counters.put("propertyCacheMisses", cacheMisses);
    counters.put("baselineCalls", baselineCalls);
    counters.put("skippedBodies", CompiledBody.skippedBodies.get());
    counters.put("tooLargeBodies", CompiledBody.tooLargeBodies.get());
    counters.put("tooLargeSpeculations", CompiledBody.tooLargeSpeculations.get());
    counters.put("optimizerBuilds", CompiledBody.optimizerBuilds.get());
    counters.put("optimizerNanos", CompiledBody.optimizerNanos.get());
    counters.put("baselineNanos", CompiledBody.baselineNanos.get());
    return Collections.unmodifiableMap(counters);
  }

  public void tick() {
    charge(1);
  }

  // The step counting level. EXACT charges each instruction and each return; COARSE charges
  // each loop iteration and each call of a closure. Built-in work charges at both levels. The
  // coarse steps look for a stop only when a slice runs out, so their fast path is a
  // subtraction and a test.
  public final boolean exact;

  // The step of an instruction or a return, which only the exact level charges.
  public void instructionStep() {
    if (exact) charge(1);
  }

  // The step of a call of a built-in from optimized code, at pc of the caller f. A caller
  // without a frame has no Activation until it needs one, so f can be null. A framed caller
  // stored pc + 1 already, as the frame goes on after the call.
  private void hostStep(Activation f, int pc) {
    if (exact && (--remaining < 0 || retired || Thread.currentThread().isInterrupted()))
      exactCallStop(f, pc);
  }

  // The slow path of an exact call step at pc of the caller f. The stop shows the call at pc,
  // and a caller that goes on is after the call again.
  private void exactCallStop(Activation f, int pc) {
    if (f == null) {
      refillTop(pc);
      return;
    }
    f.pc = pc;
    refillAt(f);
    f.pc = pc + 1;
  }

  // refillAt for a caller without an Activation, whose position comes from the JVM stack.
  private void refillTop(int pc) {
    if (trace == null) {
      refill();
      return;
    }
    trace.topPc = pc;
    try {
      refill();
    } finally {
      trace.topPc = GuestStack.NONE;
    }
  }

  // The step of a call of a closure at the coarse level. The callee is not on the guest stack
  // yet, so a stop here shows the call in its caller, as at the exact level.
  public void callStep() {
    if (!exact && --remaining < 0) refill();
  }

  // A jump in baseline code. At the coarse level some jumps back to the same pc or before are a
  // loop iteration (see CompiledBody.loopHeads). The frame is after the jump, as the exact level
  // has it at a step of the next instruction.
  public void jumpStep(Frame f, int target) {
    if (!exact
        && target < f.pc
        && f.code.methods().loopHeads(f.code).get(target)
        && --remaining < 0) refill();
  }

  // A loop iteration in framed code at the coarse level, where pc is the position after the jump.
  public void loopStep(Activation f, int pc) {
    if (--remaining < 0) {
      f.pc = pc;
      refill();
    }
  }

  // The same in frameless code, which makes its Activation only if the step can stop there.
  public Activation loopStep(Activation f, Closure callee, Activation caller, int pc) {
    if (--remaining >= 0) return f;
    f = activation(f, callee, caller);
    f.pc = pc;
    refillAt(f);
    return f;
  }

  // The slow path of a step at f.pc. The JVM stack gives the position of an activation without
  // a frame, but that is the position of the instruction, and the step comes before it. So a
  // realm that records stacks keeps the pc of the step while the step can stop.
  private void refillAt(Activation f) {
    if (trace == null || f == null || f instanceof Frame) {
      refill();
      return;
    }
    trace.topPc = f.pc;
    try {
      refill();
    } finally {
      trace.topPc = GuestStack.NONE;
    }
  }

  // tick, for a step at f.pc.
  private void exactStepAt(Activation f) {
    if (--remaining < 0 || retired || Thread.currentThread().isInterrupted()) refillAt(f);
  }

  // pay, for a step at f.pc.
  private void payStep(Activation f) {
    if (--remaining < 0) refillAt(f);
  }

  // Charges the steps of a call that a built-in does not make, if the slice covers them all. At
  // the exact level these are the instructions of the callee and its return.
  public boolean chargeCall(Code code) {
    return chargeWhole(exact ? code.instructions().size() + 1 : 1);
  }

  public BooleanSupplier interrupted;
  // At the exact level without a host predicate, the entire budget is available in one slice.
  // Otherwise each slice has Limits.STEP_SLICE steps, and the realm polls as a slice runs out.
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
  // Only the exact level takes these steps, and its callers test the level. This method stays as
  // small as possible, so that the JIT inlines it into each step of generated code.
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
      payStep(f);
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
        payStep(f);
      }
      f.pc = callee.code.instructions().size();
      payStep(f);
    }
  }

  // A step at pc of a call that may have no Activation yet. False, having done nothing, if it
  // has none and the step could stop there.
  // Only the exact level calls this, so it stays small enough for the JIT to inline.
  public boolean payAt(Activation f, int pc) {
    if (f == null) {
      if (remaining <= 0) return false;
      remaining--;
      return true;
    }
    f.pc = pc;
    payStep(f);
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
    remaining = Math.min(Limits.STEP_SLICE, left);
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
      if (!exact && remaining > Limits.STEP_SLICE) {
        // Coarse steps look for a stop only as a slice runs out, also in cleanup.
        laterSlices = remaining - Limits.STEP_SLICE;
        remaining = Limits.STEP_SLICE;
      }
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

  // Shaped, so that a property site can prove with shapes alone that it lacks a key.
  public final JsObject objectPrototype = new JsObject(this, null, new ShapedMap());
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
  public RegExpState regexState;

  public void regexes() {
    if (regexPrototype == null) {
      regexPrototype = new JsObject(this, objectPrototype, new ShapedMap());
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

  public final class Promise extends JsObject {
    final List<Runnable> reactions = new ArrayList<>();
    public boolean settled, rejected, locked;
    public Object result;

    public Promise() {
      super(RuntimeRealm.this, promisePrototype);
      if (promiseConstructor == null) PromiseBuiltins.promises(RuntimeRealm.this);
    }

    public void observe(Runnable action) {
      if (rejected && jobQueue.unhandled != null) jobQueue.unhandled.remove(this);
      if (settled) jobs.addLast(action);
      else reactions.add(action);
    }

    public void settle(Object value, boolean failed) {
      if (settled) return;
      settled = true;
      result = value;
      rejected = failed;
      if (failed && jobQueue.unhandledRejection != null && reactions.isEmpty()) {
        if (jobQueue.unhandled == null) jobQueue.unhandled = new LinkedHashSet<>();
        jobQueue.unhandled.add(this);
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
    if (trace != null) value.capture(error.frames().isEmpty() ? caughtTrace() : error.frames());
    else value.headingOnly();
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
      return callbackBoundary(() -> proxy.invoke(this, receiver, args, false, proxy));
    if (fn instanceof Builtin nativeFn)
      return callbackBoundary(
          () -> nativeFn.body.apply(flat(receiver), Values.flatArguments(args)));
    if (fn instanceof HostFunction h) return invokeHost(h, args);
    return callbackBoundary(
        () -> {
          Frame called = frame(fn, args, Frame.DISCARD);
          if (!called.code.arrow()) called.receiver = receiver;
          // The built-in that calls back can test the result for String.
          return flat(start(called));
        });
  }

  public ExecutionMode execution() {
    return execution;
  }

  // Whether calls with frames still warm this function up towards a frameless entry.
  public boolean warming(Closure c) {
    return execution != ExecutionMode.BASELINE
        && trace == null
        && shadowPrototype == null
        && methods(c.code).cold();
  }

  // One activation a built-in keeps for all its calls of a function that needs a frame. A nested
  // call gets its own. Register-only functions cannot leak their local slots. Null for others.
  public Frame reusableFrame(Closure c, Object receiver) {
    if (c.code.usesArguments()
        || c.code.async()
        || c.code.generator()
        || c.code.params().size() > 4
        || c.code.instructions().getFirst().op() != Op.LOCALS) return null;
    // Sloppy code boxes a primitive receiver again for each call, so it cannot keep one.
    receiver = CallEntry.stableThis(this, c.code.boxesThis(), receiver);
    if (receiver == DECLINED) return null;
    Frame f = buildFrame(c, NO_ARGUMENTS, Frame.DISCARD);
    if (!c.code.arrow()) f.receiver = receiver;
    return f;
  }

  // Runs that activation with the arguments it declares, and clears it for the next call.
  public Object runReused(Frame f, Object x, Object y, Object z, Object w) {
    int arity = f.code.params().size();
    int base = f.code.instructions().getFirst().left();
    Object[] r = f.regs;
    if (arity > 0) r[base] = x;
    if (arity > 1) r[base + 1] = y;
    if (arity > 2) r[base + 2] = z;
    if (arity > 3) r[base + 3] = w;
    framedCalls++;
    Object result =
        callbackBoundary(
            () -> {
              callStep();
              return execute(f);
            });
    int locals = base + arity;
    Arrays.fill(r, 0, locals, null);
    Arrays.fill(r, locals, r.length, EMPTY);
    f.pc = 0;
    f.result = UNDEFINED;
    f.env = f.callee.outer;
    return result;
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
      return callbackBoundary(() -> p.invoke(this, UNDEFINED, args, true, newTarget));
    if (fn.owner != this) return callRelated(fn, UNDEFINED, args, newTarget);
    if (fn instanceof Bound bound && bound.target instanceof JsObject target)
      return constructReflect(
          target, bound.combine.apply(args), newTarget == bound ? target : newTarget);
    Object value;
    if (!(fn instanceof Closure)) Values.flatArguments(args);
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
    return callbackBoundary(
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

  // Shaped, so that a property site can find a method for a string receiver with shapes alone.
  public final JsObject stringPrototype = new JsObject(this, objectPrototype, new ShapedMap());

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
    if (v instanceof Rope rope) v = rope.toString();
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
  // Set once by the host before any code runs, and inherited by related and shadow realms.
  public boolean forceStrict;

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
                      params.toString(), body, generator, async, !forceStrict);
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

  /// An array that takes the values as its elements. The array is not copied.
  public JsObject packed(Object[] values) {
    JsObject result = array(0);
    result.properties = new ArrayMap(values, values.length);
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
            && !((ShapedMap) objectPrototype.properties).indexed()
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
    if (out.flags != null && out.flags.remove(key) != null) attributeChanges++;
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
    // Most operands are in int range, where truncation is the full conversion. The remainder
    // operation is a library call, so the code does it only for values out of range, NaN and the
    // infinities.
    if (x > -2147483649d && x < 2147483648d) return (int) x;
    return (int) (long) (x % 4294967296d);
  }

  public static double half(double x) {
    double magnitude = Math.abs(x);
    if (magnitude >= 65520) return Math.copySign(Double.POSITIVE_INFINITY, x);
    double step = Math.scalb(1d, Math.max(-14, Math.getExponent(magnitude)) - 10);
    return Math.rint(x / step) * step;
  }

  private Builtin evalFunction;

  // Scripts that the realm compiles itself, such as a related realm's evalScript.
  public Code scriptCode(String source) {
    return new ScriptCompiler(source, false, !forceStrict).compile();
  }

  private Object evaluate(Object source, Frame caller, boolean callerStrict) {
    if (!(flat(source) instanceof String text)) return source;
    return callbackBoundary(
        () -> {
          ScriptCompiler parser =
              new ScriptCompiler(text, false, caller == null ? !forceStrict : !callerStrict);
          if (caller != null) {
            Set<String> privateNames = new HashSet<>();
            for (Environment e = caller.env; e != null; e = e.parent)
              for (var entry : e.cells.entrySet())
                if (entry.getKey().startsWith("#") && entry.getValue().value instanceof Brand)
                  privateNames.add(entry.getKey());
            parser.evalContext(privateNames, caller.code.classInitializer());
            parser.evalScope(EvalScope.inFunction(this, caller), EvalScope.inWith(caller));
          }
          if (caller != null) {
            parser.directFunctionEval = caller.newTarget != null;
            parser.allowSuperProperty = caller.home() != null;
            parser.allowSuperCall = caller.receiver instanceof DerivedThis;
          }
          Code code = parser.compile();
          Frame frame = EvalScope.frame(this, code, caller);
          frame.evalCaller = caller;
          if (caller != null) frame.newTarget = caller.newTarget;
          frame.evalHome = caller == null ? null : caller.home();
          if (caller != null) CallEntry.boxThis(this, caller);
          frame.receiver = caller == null ? globalObject : caller.receiver;
          return execute(frame);
        });
  }

  BinaryData binary;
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
  // Those of the nested calls that guest code made through built-ins; the rest are the host's.
  int callbacks;
  private boolean retired;

  public final ModuleResolver configuredModules;
  // Cold work for the host, kept apart so this class holds what guest code runs.
  public final ScriptRunner scripts;
  public final HostBridge hostBridge = new HostBridge(this);
  public final JobQueue jobQueue = new JobQueue(this);

  public RuntimeRealm() {
    this(Limits.DEFAULT_BUDGET);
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
  FinalizationRegistry finalizers;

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
    this(budget, cleanupSteps, execution, false, configuredModules, reuseModules);
  }

  public RuntimeRealm(
      long budget,
      long cleanupSteps,
      ExecutionMode execution,
      boolean exact,
      ModuleResolver configuredModules,
      boolean reuseModules) {
    this.exact = exact;
    this.configuredModules =
        reuseModules && configuredModules == null ? id -> null : configuredModules;
    this.scripts = new ScriptRunner(this, reuseModules);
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
    evalFunction =
        new Builtin(this, "eval", 1, (self, args) -> evaluate(arg(args, 0), null, false));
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
      // Non-writable global properties: sloppy assignment leaves them alone.
      globals.cells.get(id).variable = globals.cells.get(id).silent = true;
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
  IdentityHashMap<HostFunction, Boolean> exportedCallbacks;

  private boolean exportedCallback(Object value) {
    return value instanceof HostFunction
        && exportedCallbacks != null
        && exportedCallbacks.containsKey(value);
  }

  public Map<String, Symbol> symbolRegistry;

  public Map<String, Symbol> symbolRegistry() {
    if (symbolRegistry == null) symbolRegistry = new HashMap<>();
    return symbolRegistry;
  }

  public String scriptId;
  ModuleResolver scriptResolver;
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
              parent.exact,
              parent.configuredModules,
              false);
      child.interrupted = parent.interrupted;
      child.forceStrict = parent.forceStrict;
      child.symbolRegistry = parent.symbolRegistry();
      var site = parent.shadowCaller == null ? null : parent.shadowCaller.env.find("@origin");
      var origin = site == null ? null : (Origin) site.value;
      child.scriptResolver = origin == null ? parent.scriptResolver : origin.graph.resolver();
      child.scriptId = origin == null ? parent.scriptId : origin.id;
      graph = child.scriptResolver == null ? null : new ModuleGraph(child, child.scriptResolver);
    }
  }

  private RuntimeRealm family = this;

  public boolean related(RuntimeRealm realm) {
    return family == realm.family;
  }

  public JsObject createRelatedRealm() {
    check();
    RuntimeRealm child = new RuntimeRealm(budget, cleanupSteps, execution, exact, null, false);
    child.forceStrict = forceStrict;
    child.family = family;
    child.hostBridge.namespaceWithAgent(
        "$262",
        Map.of(
            "createRealm",
            a -> child.createRelatedRealm(),
            "detachArrayBuffer",
            a -> BinaryData.detach(arg(a, 0)),
            "evalScript",
            a -> child.scripts.run(child.scriptCode(string(arg(a, 0))))),
        null);
    child.symbolRegistry = symbolRegistry();
    JsObject record = new JsObject(this, objectPrototype);
    record.write("global", child.globalObject);
    child.method(
        record,
        "evalScript",
        1,
        (self, args) -> child.scripts.run(child.scriptCode(string(arg(args, 0)))));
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
    int suspended = target.nesting, suspendedCallbacks = target.callbacks;
    target.nesting = nesting;
    target.callbacks = callbacks;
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
      target.callbacks = suspendedCallbacks;
    }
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
      if (interrupted == null && exact) remaining = budget - cleanupSteps;
      else {
        remaining = 0;
        laterSlices = budget - cleanupSteps;
      }
    }
    if (nesting - callbacks >= Limits.HOST_NESTING) {
      retire();
      throw new GuestException("Cancelled", "Host calls nested too deeply");
    }
    nesting++;
  }

  // Guest code calling a closure through a built-in or an accessor is recursion, not the host
  // nesting calls, so it is limited like guest frames and fails with an error scripts can catch.
  // Each level of callbacks also nests on the JVM stack, which can be small. The first levels fit
  // in any supported stack. A deeper level starts only if a probe finds enough free stack, so that
  // the RangeError comes from this check and not from the JVM.
  private void enterCallback() {
    if (nesting == 0) begin();
    else {
      check();
      if (callbacks >= Limits.GUEST_DEPTH) throw tooDeep();
      if (callbacks >= roomy && callbacks >= Limits.CHECKED_CALLBACKS) {
        if (!StackProbe.room()) throw tooDeep();
        roomy = callbacks + 1;
      }
      nesting++;
    }
    callbacks++;
  }

  private void leaveCallback() {
    callbacks--;
    nesting--;
    // The probe of a level holds until the callback below it returns. Until then the stack below
    // changes only inside one level, and the headroom holds more than that.
    if (roomy > callbacks + 1) roomy = callbacks + 1;
  }

  // Levels of callbacks below which the last probe found enough free stack.
  private int roomy;

  // The JVM nesting that a callback starts at. It leaves Limits.CALLBACK_NESTING activations for
  // each level, so that the stack that a level takes has a bound.
  static final int CALLBACK_BASE = Limits.JVM_NESTING - Limits.CALLBACK_NESTING;

  static {
    // The path to the RangeError must not load or link a class while the stack is short, where
    // the JVM can run out of stack in an initializer and break the class for all realms.
    StackProbe.room();
    tooDeep().getMessage();
    try {
      for (var c : new Class<?>[] {ErrorValue.class, ErrorBuiltins.class, JsException.Kind.class})
        Class.forName(c.getName(), true, c.getClassLoader());
    } catch (ClassNotFoundException e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  static GuestException tooDeep() {
    return new GuestException("RangeError", "Maximum call stack size exceeded");
  }

  // As boundary, for a call of a closure on behalf of guest code. Each one nests on the JVM
  // stack, so enterCallback limits the levels by the free stack as well as by their number.
  public <T> T callbackBoundary(Supplier<T> action) {
    enterCallback();
    try {
      T v = action.get();
      check();
      return v;
    } catch (HostAbort abort) {
      throw propagateAbort(abort);
    } finally {
      leaveCallback();
    }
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
    jobQueue.unhandled = null;
  }

  public void cancel() {
    retire();
    throw new GuestException("Cancelled", "Execution limit exceeded");
  }

  // Declarations of a script, function, block or strict eval. Sloppy eval code uses EvalScope.
  @SuppressWarnings("unchecked")
  public void enter(Frame f, Instruction instruction) {
    var bindings = (Map<String, Binding>) instruction.data();
    boolean parameterBody = instruction.left() != 0;
    boolean body = f.pc == 1 && instruction.right() == 0;
    boolean instantiateVars = (parameterBody || body) && !f.code.vars().isEmpty();
    boolean blockFunctions = body && !f.code.blockFunctions().isEmpty();
    // A parameter body always gets its scope: sloppy eval code in it declares vars there.
    if (bindings.isEmpty() && !instantiateVars && !parameterBody && !blockFunctions) return;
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
            globalObject.setAttributes(id, new PropertyAttributes(true, true, false));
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
    if (blockFunctions) BlockFunctionVars.declareScript(this, f.env, f.code.blockFunctions());
  }

  public void opHOIST(Frame f) {
    BlockFunctionVars.copy(this, f, (String) next(f).data());
  }

  public record ModuleEdge(ModuleInstance target, boolean deferred) {}

  public record ImportRef(ModuleInstance module, String name) {}

  public static final BindingCell AMBIGUOUS = new BindingCell(true, EMPTY);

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
            if (!(flat(read(attrs, key)) instanceof String attr))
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

  // One and two arguments go without a varargs array.
  // Numbers go to the typed entry. Everything else is in callOne and callTwo, so that what the
  // JIT inlines into the host's loop stays small.
  public Object call(Object fn, Object x) {
    OptimizedCode code = hostTarget(fn);
    HostNumbers numbers;
    if (code != null && x instanceof Double left && (numbers = code.hostNumbers(1)) != null)
      return boxed(hostTyped(numbers, (Closure) fn, left, 0));
    return callOne(code, fn, x);
  }

  public Object call(Object fn, Object x, Object y) {
    OptimizedCode code = hostTarget(fn);
    HostNumbers numbers;
    if (code != null
        && x instanceof Double left
        && y instanceof Double right
        && (numbers = code.hostNumbers(2)) != null)
      return boxed(hostTyped(numbers, (Closure) fn, left, right));
    return callTwo(code, fn, x, y);
  }

  private Object callOne(OptimizedCode code, Object fn, Object x) {
    if (code == null && execution == ExecutionMode.EAGER)
      code = eagerTarget(fn, new Object[] {x}, 0);
    if (code != null) return hostFrameless(code, (Closure) fn, 1, x, null, null);
    return call(fn, new Object[] {x});
  }

  private Object callTwo(OptimizedCode code, Object fn, Object x, Object y) {
    if (code == null && execution == ExecutionMode.EAGER)
      code = eagerTarget(fn, new Object[] {x, y}, 0);
    if (code != null) return hostFrameless(code, (Closure) fn, 2, x, y, null);
    return call(fn, new Object[] {x, y});
  }

  // The frameless entry a host call to this function can take, or null.
  private OptimizedCode hostTarget(Object fn) {
    Closure c = trace == null && shadowPrototype == null ? localClosure(fn) : null;
    return c != null ? c.code.methods().host(exact) : null;
  }

  /// The compiled code of a body for the step counting level of this realm.
  ///
  /// @param code the body
  /// @return the code that a call of the body in this realm runs
  public CompiledBody methods(Code code) {
    return code.methods().level(exact);
  }

  // Eager mode compiles a function for its first call, so a call can run it without a frame from
  // the start. The arguments start at from. Speculation looks at them as they will be once
  // imported.
  public OptimizedCode eagerTarget(Object fn, Object[] args, int from) {
    Closure c = localClosure(fn);
    if (execution != ExecutionMode.EAGER || trace != null || c == null || !methods(c.code).cold())
      return null;
    Instruction first = c.code.instructions().getFirst();
    if (first.op() != Op.LOCALS) return null;
    Object[] regs = new Object[c.code.registers()];
    for (int k = 0; k < Math.min(args.length - from, c.code.params().size()); k++) {
      Object value = args[from + k];
      regs[first.left() + k] = value instanceof Number ? 0d : value;
    }
    methods(c.code).optimized(c.code, regs, true);
    return hostTarget(fn);
  }

  // A host call straight into the function's frameless entry, with Doubles passed to its typed
  // entry if it has one. The function builds frames only if it needs them, and then they run
  // here as a call with frames would.
  private Object hostFrameless(
      OptimizedCode code, Closure c, int passed, Object x, Object y, Object[] rest) {
    begin();
    try {
      Object result = enterHost(code, c, passed, x, y, rest);
      check();
      return result;
    } catch (HostAbort abort) {
      throw propagateAbort(abort);
    } finally {
      nesting--;
    }
  }

  // As hostFrameless, inside a boundary.
  private Object enterHost(
      OptimizedCode code, Closure c, int passed, Object x, Object y, Object[] rest) {
    if (passed == 1) x = importValue(x);
    else if (passed == 2) {
      x = importValue(x);
      y = importValue(y);
    } else if (passed > 2) {
      Object[] imported = new Object[passed];
      for (int k = 0; k < passed; k++) imported[k] = importValue(rest[k]);
      rest = imported;
    }
    try {
      Object result =
          switch (passed) {
            case 0 -> (Object) code.host(0).invokeExact(c, this, (Object) UNDEFINED);
            case 1 -> (Object) code.host(1).invokeExact(c, this, (Object) UNDEFINED, x);
            case 2 -> (Object) code.host(2).invokeExact(c, this, (Object) UNDEFINED, x, y);
            default -> (Object) code.host(passed).invokeExact(c, this, (Object) UNDEFINED, rest);
          };
      return result == SUSPENDED ? execute(takeHanded()) : result;
    } catch (RuntimeException | Error e) {
      throw e;
    } catch (Throwable e) {
      throw new AssertionError(e);
    }
  }

  // The typed entry left frames to run. Their result takes the place of the entry's.
  private double resume() {
    passed = null;
    return pass(execute(takeHanded()));
  }

  private Frame takeHanded() {
    Frame f = handed;
    handed = null;
    return f;
  }

  // bindUnary and bindBinary: numbers in and out, through the typed entry if there is one. The
  // closure was checked when bound; what can change is checked here, as hostTarget would.
  double hostNumber(Closure c, CompiledBody body, int passed, double x, double y) {
    OptimizedCode code = trace == null && shadowPrototype == null ? body.host() : null;
    HostNumbers numbers = code == null ? null : code.hostNumbers(passed);
    if (numbers == null)
      return number(passed == 1 ? call(c, (Object) x) : call(c, (Object) x, (Object) y));
    double value = hostTyped(numbers, c, x, y);
    return Double.doubleToRawLongBits(value) == PASSED ? number(taken()) : value;
  }

  /** A function of this realm that can be called without new, or null. */
  public Closure callbackClosure(Object fn) {
    return localClosure(fn);
  }

  // A call from a built-in through the entry a host call takes. Null if the function has none
  // yet: calls with frames warm it up, as host calls do. Traces need frames.
  public OptimizedCode callbackEntry(Closure c) {
    return trace == null && shadowPrototype == null ? c.code.methods().host(exact) : null;
  }

  // A built-in's call through the frameless entry, with the arguments the callee declares. The
  // built-in runs inside a boundary already, so the values are this realm's.
  public Object callFrameless(
      OptimizedCode code,
      Closure c,
      Object receiver,
      int passed,
      Object x,
      Object y,
      Object z,
      Object w) {
    enterCallback();
    try {
      Object result =
          switch (passed) {
            case 0 -> (Object) code.host(0).invokeExact(c, this, receiver);
            case 1 -> (Object) code.host(1).invokeExact(c, this, receiver, x);
            case 2 -> (Object) code.host(2).invokeExact(c, this, receiver, x, y);
            case 3 -> (Object) code.host(3).invokeExact(c, this, receiver, new Object[] {x, y, z});
            default ->
                (Object) code.host(4).invokeExact(c, this, receiver, new Object[] {x, y, z, w});
          };
      if (result == SUSPENDED) result = execute(takeHanded());
      check();
      return result;
    } catch (HostAbort abort) {
      throw propagateAbort(abort);
    } catch (RuntimeException | Error e) {
      throw e;
    } catch (Throwable e) {
      throw new AssertionError(e);
    } finally {
      leaveCallback();
    }
  }

  // hostTyped for a built-in. A copy, so that the JIT's profile of the entries a host calls is
  // not mixed with those of every callback.
  public double callbackTyped(HostNumbers numbers, Closure c, double x, double y) {
    enterCallback();
    try {
      double value = numbers.call(c, this, x, y);
      if (Double.doubleToRawLongBits(value) == PASSED && passed == SUSPENDED) value = resume();
      check();
      return value;
    } catch (HostAbort abort) {
      throw propagateAbort(abort);
    } finally {
      leaveCallback();
    }
  }

  // A host call with numbers into the typed entry. Anything but a number comes back as PASSED,
  // the value waiting in the realm. Kept small so the JIT inlines it into the host's loop.
  private double hostTyped(HostNumbers numbers, Closure c, double x, double y) {
    begin();
    try {
      double value = numbers.call(c, this, x, y);
      if (Double.doubleToRawLongBits(value) == PASSED && passed == SUSPENDED) value = resume();
      check();
      return value;
    } catch (HostAbort abort) {
      throw propagateAbort(abort);
    } finally {
      nesting--;
    }
  }

  public Object call(Object function, Object... args) {
    return boundary(
        () -> {
          if (localClosure(function) instanceof Closure c) {
            OptimizedCode code = args.length <= TierPolicy.MAX_HOST_ARITY ? hostTarget(c) : null;
            if (code == null
                && args.length <= TierPolicy.MAX_HOST_ARITY
                && execution == ExecutionMode.EAGER) code = eagerTarget(c, args, 0);
            if (code != null)
              return enterHost(
                  code,
                  c,
                  args.length,
                  args.length > 0 ? args[0] : null,
                  args.length > 1 ? args[1] : null,
                  args);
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
          return start(frame(function, args, Frame.HOST_CALL));
        });
  }

  Object invokeHost(HostFunction h, Object... args) {
    Values.flatArguments(args);
    if (h instanceof NumericUnary || h instanceof ErrorConstructor)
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

  public Object importValue(Object v) {
    if (v instanceof Double) return v;
    if (v == null
        || v == UNDEFINED
        || v instanceof String
        || v instanceof Boolean
        || v instanceof BigInteger
        || v instanceof Symbol
        || v instanceof JsObject o && o.owner == this) return v;
    if (v instanceof Rope rope) return rope.toString();
    if (v instanceof Integer n && n >= 0 && n < 256) return SmallIntegers.values[n];
    if (v instanceof Number n) return n.doubleValue();
    if (exportedCallback(v)) return v;
    throw new IllegalArgumentException("Unsupported or foreign value");
  }

  public PropertyAccessor restrictedCallee;

  // The frame of a call, which takes the call's step.
  private Frame frame(Object fn, Object[] args, int dest) {
    Frame f = buildFrame(fn, args, dest);
    callStep();
    return f;
  }

  private Frame buildFrame(Object fn, Object[] args, int dest) {
    if (!(fn instanceof Closure c) || c.owner != this)
      throw new GuestException("TypeError", "Expected local function");
    int arity = c.code.params().size();
    Instruction first = c.code.instructions().getFirst();
    if (first.op() == Op.LOCALS) {
      Frame result = new Frame(c.code, c.outer, dest);
      result.args = CallEntry.kept(c.code, args, dest);
      int base = first.left();
      Arrays.fill(result.regs, base + arity, result.regs.length, EMPTY);
      for (int i = 0; i < arity; i++) {
        Object value = arg(args, i);
        result.regs[base + i] = dest == Frame.HOST_CALL ? importValue(value) : value;
      }
      if (dest == Frame.HOST_CALL) for (int i = arity; i < args.length; i++) importValue(args[i]);
      CallEntry.arguments(this, c, args, dest == Frame.HOST_CALL, result.regs, base);
      return prepare(result, c);
    }
    Environment params = new Environment(c.outer);
    for (int i = 0; i < arity; i++) {
      Object value = i < args.length ? args[i] : UNDEFINED;
      if (dest == Frame.HOST_CALL) value = importValue(value);
      if (c.code.shape().rest() && i == arity - 1) {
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
    CallEntry.arguments(this, c, args, dest == Frame.HOST_CALL, params);
    Frame result = new Frame(c.code, params, dest);
    result.args = CallEntry.kept(c.code, args, dest);
    return prepare(result, c);
  }

  private Frame prepare(Frame result, Closure c) {
    framedCalls++;
    result.opt = optimized(c.code, result.regs);
    // Outside BASELINE: the first calls of a body (see TierPolicy.WARM), and bodies the
    // optimizer gave up on.
    if (result.opt == null) baselineCalls++;
    if (c.code.arrow()) {
      result.receiver = c.lexicalThis;
      result.newTarget = c.lexicalTarget;
    } else result.newTarget = UNDEFINED;
    result.callee = c;
    return result;
  }

  private OptimizedCode optimized(Code code, Object[] regs) {
    if (execution == ExecutionMode.BASELINE) return null;
    return methods(code).optimized(code, regs, execution == ExecutionMode.EAGER);
  }

  // The deepest caller that may still call: its callee is the last frame allowed.
  private static final int CALLER_DEPTH = Limits.GUEST_DEPTH - 1;

  // Whether a caller this deep may call on the JVM stack rather than through the trampoline.
  private static boolean nests(int depth, int nesting) {
    return nesting < Limits.JVM_NESTING && depth <= CALLER_DEPTH;
  }

  // Run an optimized callee as a JVM call. If it pushes a frame of its own, deoptimizes or
  // leaves the optimized code, the trampoline continues it as an ordinary child frame.
  private void runDirect(Frame f, Frame called, int dest) {
    called.caller = f;
    called.depth = f.depth + 1;
    called.nesting = f.nesting + 1 + called.opt.extraNesting;
    called.program = CompiledBody.baseline(called.code);
    if (trace != null) runRecorded(f, called);
    else if (!called.opt.run(this, called)) called.opt = null;
    else if (COUNTERS) optimizedRuns++;
    if (called.child == called) called.child = null;
    if (called.child != null || called.pc != called.code.instructions().size()) {
      f.child = called;
      return;
    }
    instructionStep();
    if (dest != Frame.DISCARD) f.regs[dest] = called.result;
  }

  // runDirect in a realm that records stacks. The callee takes the place of the caller in the
  // entry of the caller. This is a separate method, so that runDirect stays small.
  private void runRecorded(Frame f, Frame called) {
    int at = trace.top(f);
    if (at >= 0) trace.entries[at] = called;
    try {
      if (!called.opt.run(this, called)) called.opt = null;
      else if (COUNTERS) optimizedRuns++;
    } finally {
      if (at >= 0) trace.entries[at] = f;
    }
  }

  // A one-argument call from optimized code to a built-in of this realm, taking the same branch
  // as invoke with the same steps and frame position, for a caller with or without a frame.
  // DECLINED before anything has happened if the callee is not such a built-in.
  public Object hostCall(Activation f, Object fn, Object receiver, Object arg, int pc) {
    if (!(fn instanceof Builtin builtin)
        || builtin.owner != this
        || builtin.callsThrough != 0
        || shadowPrototype != null
        || arg instanceof Spread) return DECLINED;
    hostStep(f, pc);
    Object value = unaryBuiltin(builtin.body, arg);
    return value != EMPTY ? value : builtin.body.apply(flat(receiver), new Object[] {flat(arg)});
  }

  // hostCall with any other number of arguments.
  public Object hostCall(Activation f, Object fn, Object receiver, Object[] args, int pc) {
    if (!(fn instanceof Builtin builtin)
        || builtin.owner != this
        || builtin.callsThrough != 0
        || shadowPrototype != null) return DECLINED;
    for (Object arg : args) if (arg instanceof Spread) return DECLINED;
    hostStep(f, pc);
    return builtin.body.apply(
        flat(receiver), args.length == 0 ? NO_ARGUMENTS : Values.flatArguments(args));
  }

  // A call with new from optimized code to a built-in that callBuiltin constructs without a frame,
  // with the same step. DECLINED before anything has happened for any other callee.
  public Object hostConstruct(Activation f, Object fn, Object[] args, int pc) {
    if (!(fn instanceof Builtin builtin)
        || builtin.owner != this
        || shadowPrototype != null
        || builtin == promiseConstructor
        || builtin.construct == null && builtin != arrayConstructor && builtin != objectConstructor)
      return DECLINED;
    for (Object arg : args) if (arg instanceof Spread) return DECLINED;
    hostStep(f, pc);
    args = args.length == 0 ? NO_ARGUMENTS : Values.flatArguments(args);
    return builtin.construct != null
        ? builtin.construct.apply(UNDEFINED, args)
        : builtin.body.apply(UNDEFINED, args);
  }

  public Object tailHostCall(Activation f, Object fn, Object receiver, Object[] args, int pc) {
    Object value = hostCall(f, fn, receiver, args, pc);
    if (value == DECLINED) return DECLINED;
    hosted = value;
    return HOSTED;
  }

  // A built-in of one number as a frameless call site sees it: its operation, which is the same
  // object in every realm for a Math method, so the site can call it directly. Null for others.
  public DoubleUnaryOperator unaryTarget(Object fn) {
    return fn instanceof Builtin b
            && b.owner == this
            && b.body instanceof NumericUnary unary
            && shadowPrototype == null
        ? unary.operation()
        : null;
  }

  // The test in front of such a callee at the site.
  public static boolean unary(
      DoubleUnaryOperator expected,
      Object fn,
      RuntimeRealm realm,
      Activation caller,
      int pc,
      int depth,
      int nesting) {
    return fn instanceof Builtin b
        && b.body instanceof NumericUnary unary
        && unary.operation() == expected
        && b.owner == realm
        && realm.shadowPrototype == null;
  }

  // hostCall for that callee with the number unboxed.
  public double callUnary(DoubleUnaryOperator operation, Activation f, int pc, double x) {
    hostStep(f, pc);
    return TierSupport.number(NumericUnary.apply(operation, x));
  }

  // The test in front of a built-in with a shortcut (Builtin.shortcut) at a frameless call site.
  public static boolean shortcut(byte kind, Object fn, RuntimeRealm realm) {
    return fn instanceof Builtin b
        && b.shortcut == kind
        && b.owner == realm
        && realm.shadowPrototype == null;
  }

  // The shortcuts do what the built-in does for a common receiver, with the step and the
  // positions of hostCall, but without an argument array and with the number unboxed. For any
  // other receiver they call hostCall, which takes the step.
  public double charCodeAt(Activation f, Object fn, Object receiver, double x, int pc) {
    if (receiver instanceof Rope rope) receiver = rope.toString();
    if (!(receiver instanceof String s)) return pass(hostCall(f, fn, receiver, (Object) x, pc));
    hostStep(f, pc);
    int i = (int) x;
    return i >= 0 && i < s.length() ? s.charAt(i) : Double.NaN;
  }

  public double charCodeAt(Activation f, Object fn, Object receiver, Object arg, int pc) {
    return arg instanceof Double x
        ? charCodeAt(f, fn, receiver, (double) x, pc)
        : pass(hostCall(f, fn, receiver, arg, pc));
  }

  public double push(Activation f, Object fn, Object receiver, Object arg, int pc) {
    ArrayMap elements = plainArray(receiver);
    if (elements == null || !elements.packed() || arg instanceof Spread)
      return pass(hostCall(f, fn, receiver, arg, pc));
    hostStep(f, pc);
    elements.append(arg);
    return elements.count();
  }

  public Object pop(Activation f, Object fn, Object receiver, int pc) {
    ArrayMap elements = plainArray(receiver);
    int last = elements == null || !elements.packed() ? -1 : elements.count() - 1;
    // A guest null, an accessor or a cell needs the general path.
    Object value = last < 0 ? null : elements.at(last);
    if (value == null || value instanceof PropertyAccessor || value instanceof BindingCell)
      return hostCall(f, fn, receiver, NO_ARGUMENTS, pc);
    hostStep(f, pc);
    var array = (JsObject) receiver;
    array.remove(Values.integerString(last));
    array.write("length", (double) last);
    return value;
  }

  // hostCall in tail position. The caller carries on to its return with the value, which waits
  // in hosted, as a built-in leaves the caller's frame in place.
  public Object tailHostCall(Activation f, Object fn, Object receiver, Object arg, int pc) {
    Object value = hostCall(f, fn, receiver, arg, pc);
    if (value == DECLINED) return DECLINED;
    hosted = value;
    return HOSTED;
  }

  private Object hosted;

  public Object hosted() {
    Object value = hosted;
    hosted = null;
    return value;
  }

  // The built-ins that invoke and hostCall run with one argument without building an argument
  // array, or EMPTY for the rest.
  private static Object unaryBuiltin(NativeBody body, Object arg) {
    if (body instanceof NumericUnary unary && arg instanceof Double x) return unary.apply(x);
    if (body instanceof NativeDefinition.ModuleFunction function && !(arg instanceof Spread))
      return function.invokeOne(flat(arg));
    return EMPTY;
  }

  // Frameless calls. Optimized code calls an optimized function as a JVM method that keeps its
  // registers in locals and has an Activation instead of a frame. Steps, positions and the
  // caller chain are those of the same call made with a frame. The callee builds a frame only
  // for an instruction that needs one, and then carries on in its ordinary code. When it cannot
  // finish there it returns SUSPENDED, and each frameless caller in turn builds its own frame
  // and adopts its callee's, until the trampoline has the same chain a framed call leaves.
  public static final Object SUSPENDED = new Marker(), DECLINED = new Marker();
  // From a call in tail position that did not replace the caller. See tailHostCall.
  public static final Object HOSTED = new Marker();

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
    Closure c = localClosure(fn);
    return c != null && shadowPrototype == null ? methods(c.code).frameless() : null;
  }

  // A function of this realm that can be called without new, or null.
  Closure localClosure(Object fn) {
    return fn instanceof Closure c && c.owner == this && !c.classConstructor ? c : null;
  }

  // The test in front of each frameless callee at a call site: a plain closure of this realm,
  // room on the guest and JVM stacks, and the callee still running the code this site was
  // linked to.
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
        && c.owner == realm.leanSelf
        && !c.classConstructor
        && nests(depth, nesting);
  }

  // The same at the exact level. Each level has its own test, so that each test is as small as
  // the JIT needs to inline it.
  public static boolean framelessExact(
      OptimizedCode expected,
      Object fn,
      RuntimeRealm realm,
      Activation caller,
      int pc,
      int depth,
      int nesting) {
    return fn instanceof Closure c
        && c.code.methods().exactFrameless() == expected
        && c.owner == realm.leanSelf
        && !c.classConstructor
        && nests(depth, nesting);
  }

  // The test in front of a linked frameless callee: a closure of the linked body, owned by a
  // realm that takes the usual form, and room on the guest and JVM stacks. The site does not link
  // a class constructor, an arrow function for new or a body that runs other code (see
  // CompiledBody.linked), so the test does not look at those.
  public static boolean lean(
      Code expected,
      Object fn,
      RuntimeRealm realm,
      Activation caller,
      int pc,
      int depth,
      int nesting) {
    return fn instanceof Closure c
        && c.code == expected
        && c.owner == realm.leanSelf
        && nests(depth, nesting);
  }

  // The same for new, which also needs a closure that new can take as a plain function.
  public static boolean leanConstructible(
      Code expected,
      Object fn,
      RuntimeRealm realm,
      Activation caller,
      int pc,
      int depth,
      int nesting) {
    return fn instanceof Closure c
        && c.code == expected
        && c.owner == realm.leanSelf
        && nests(depth, nesting)
        && !c.method
        && c.initializers == null;
  }

  // recorded for a site that links one code for many bodies.
  public static boolean recordedShared(
      OptimizedCode expected,
      boolean construct,
      Object fn,
      RuntimeRealm realm,
      Activation caller,
      int pc,
      int depth,
      int nesting) {
    return fn instanceof Closure c
        && realm.methods(c.code).frameless() == expected
        && c.owner == realm.recordedSelf
        && !c.classConstructor
        && nests(depth, nesting)
        && (!construct || !c.method && c.initializers == null && !c.code.arrow());
  }

  // The test for a call that records its callee, in a realm that records stacks.
  public static boolean recorded(
      Code expected,
      boolean construct,
      Object fn,
      RuntimeRealm realm,
      Activation caller,
      int pc,
      int depth,
      int nesting) {
    return fn instanceof Closure c
        && c.code == expected
        && c.owner == realm.recordedSelf
        && nests(depth, nesting)
        && (!construct || !c.method && c.initializers == null);
  }

  /// Tells if calls without a frame in this realm record their callees.
  ///
  /// @return true if the realm records stacks
  public boolean records() {
    return recordedSelf == this;
  }

  // The realm itself while calls without a frame can take their usual form, else null. The
  // other field is the realm itself while they record their callees. A call site then tests the
  // owner of the callee and the form with one compare. Neither applies in a shadow realm.
  public RuntimeRealm leanSelf = this, recordedSelf;

  public void relinkSelf() {
    boolean plain = shadowPrototype == null;
    leanSelf = plain && trace == null ? this : null;
    recordedSelf = plain && trace != null ? this : null;
  }

  // The start of a call that records its callee. Returns what endRecorded takes.
  public int enterRecorded(Object fn, int depth) {
    return trace.push(fn, depth + 1);
  }

  public void endRecorded(int at) {
    trace.size = at;
  }

  // The same for a call in tail position, whose callee takes the place of the caller. The step
  // comes first, because a stop in the step shows the call in its caller.
  public int enterTail(Object fn, Activation caller, int pc, int depth) {
    if (exact) tailCallerExact(this, caller, pc);
    else tailCaller(this, caller, pc);
    return trace.tail(fn, caller, depth);
  }

  public void endTail(int at, Activation caller) {
    trace.tailEnd(at, caller);
  }

  // The same for a callee of `new`, which constructFrame accepts without the steps a class
  // constructor or an initializer adds.
  public static boolean constructible(
      OptimizedCode expected,
      Object fn,
      RuntimeRealm realm,
      Activation caller,
      int pc,
      int depth,
      int nesting) {
    return frameless(expected, fn, realm, caller, pc, depth, nesting)
        && fn instanceof Closure c
        && !c.method
        && c.initializers == null
        && !c.code.arrow();
  }

  // The same at the exact level.
  public static boolean constructibleExact(
      OptimizedCode expected,
      Object fn,
      RuntimeRealm realm,
      Activation caller,
      int pc,
      int depth,
      int nesting) {
    return framelessExact(expected, fn, realm, caller, pc, depth, nesting)
        && fn instanceof Closure c
        && !c.method
        && c.initializers == null
        && !c.code.arrow();
  }

  // Function.prototype.call or apply of this realm as a frameless call site sees it: the kind of
  // call through it, or 0. The site then calls the function that the built-in calls.
  public byte callsThrough(Object fn) {
    return fn instanceof Builtin b
            && b.owner == this
            && shadowPrototype == null
            && (b.callsThrough == Builtin.CALL || b.callsThrough == Builtin.APPLY)
        ? b.callsThrough
        : 0;
  }

  // The test in front of such a callee at the site.
  public static boolean callsThrough(
      byte kind, Object fn, RuntimeRealm realm, Activation caller, int pc, int depth, int nesting) {
    return fn instanceof Builtin b
        && b.callsThrough == kind
        && b.owner == realm
        && realm.shadowPrototype == null;
  }

  // The arguments that apply passes on from this array-like, if it can read them without guest
  // code, and with the step that apply takes for each one already taken. Null, with no step
  // taken, if apply must do it. The slice must also keep a step for the call, so that no step
  // here or at the call runs it out, and exhaustion happens where it does with a frame.
  public Object[] appliedQuickly(Object list) {
    if (list == null || list == UNDEFINED) return NO_ARGUMENTS;
    ArrayMap elements =
        list instanceof ArgumentsObject a && a.properties instanceof ArrayMap own
            ? own
            : plainArray(list);
    if (elements == null || !elements.packed()) return null;
    int n = elements.count();
    if (n > Limits.MAX_APPLY_ARGUMENTS
        || remaining <= n
        || retired
        || Thread.currentThread().isInterrupted()) return null;
    Object[] values = new Object[n];
    for (int k = 0; k < n; k++) {
      Object value = elements.at(k);
      // A hole or a null needs the general path, and so does an accessor.
      if (value == null || value instanceof PropertyAccessor) return null;
      values[k] = value instanceof BindingCell cell ? cell.get() : value;
    }
    remaining -= n;
    return values;
  }

  // Gives back the steps of appliedQuickly when the call it was for declined.
  public void refund(int steps) {
    remaining += steps;
  }

  /// Tells if a frameless call site can construct with this function.
  ///
  /// @param fn the callee of `new`
  /// @return true for a plain function of this realm
  public boolean constructs(Object fn) {
    Closure c = localClosure(fn);
    return c != null && !c.method && c.initializers == null && !c.code.arrow();
  }

  // The caller's pc for a frameless entry from the host, which has no caller.
  public static final int HOST_PC = -2;

  // The step of a frameless call at the coarse level. The call site takes it in front of the
  // entry of a closure, so the callee has no entry code. The step comes before a realm that
  // records stacks puts the callee in its guest stack. The caller can be null, as a caller
  // without a frame has no Activation. A framed caller stored pc + 1 already. The exact level
  // charges the call instruction at its own pc, and the coarse level charges the call after it,
  // as callStep does in a frame.
  public static void callStep(RuntimeRealm realm, Activation caller, int pc) {
    if (--realm.remaining < 0) realm.callStepAt(caller, pc);
    if (COUNTERS) realm.framelessCalls++;
  }

  // The same at the exact level.
  public static void callStepExact(RuntimeRealm realm, Activation caller, int pc) {
    if (--realm.remaining < 0 || realm.retired || Thread.currentThread().isInterrupted())
      realm.exactCallStop(caller, pc);
    if (COUNTERS) realm.framelessCalls++;
  }

  // The step of a frameless call from the host, which takes a step at the coarse level.
  // It returns the nesting of the callee: a callback has only part of the JVM nesting.
  public static int hostCallStep(RuntimeRealm realm) {
    if (--realm.remaining < 0) realm.refill();
    if (COUNTERS) realm.framelessCalls++;
    return realm.callbacks == 0 ? 1 : CALLBACK_BASE + 1;
  }

  // At the exact level a call from the host takes no step, but it is a function call, where the
  // realm notices an interrupt.
  public static int hostCallStepExact(RuntimeRealm realm) {
    if (realm.retired || Thread.currentThread().isInterrupted()) realm.cancel();
    if (COUNTERS) realm.framelessCalls++;
    return realm.callbacks == 0 ? 1 : CALLBACK_BASE + 1;
  }

  // The slow path of the coarse step of a frameless call, after the step is counted.
  private void callStepAt(Activation caller, int pc) {
    if (caller == null) {
      refillTop(pc + 1);
      return;
    }
    caller.pc = pc + 1;
    refillAt(caller);
  }

  // A frameless call in tail position takes its step, then the callee runs in the caller's place.
  // A caller without an Activation gives the callee no caller.
  public static Activation tailCaller(RuntimeRealm realm, Activation caller, int pc) {
    if (--realm.remaining < 0) realm.callStepAt(caller, pc);
    return caller == null ? null : caller.caller;
  }

  public static Activation tailCallerExact(RuntimeRealm realm, Activation caller, int pc) {
    if (--realm.remaining < 0 || realm.retired || Thread.currentThread().isInterrupted())
      realm.exactCallStop(caller, pc);
    return caller == null ? null : caller.caller;
  }

  // tailCaller after enterTail took the step.
  public static Activation tailCallerTaken(RuntimeRealm realm, Activation caller, int pc) {
    return caller == null ? null : caller.caller;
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
    payStep(called);
  }

  // A cached name lookup, or DECLINED without a step for cachedGet to do the whole thing.
  public Object framelessGet(Activation f, Closure c, int site, int sites, int pc) {
    Object value = framelessGetCoarse(c, site, sites, pc);
    return value == DECLINED || payAt(f, pc) ? value : DECLINED;
  }

  // framelessGet at the coarse level, which takes no step for a name.
  public Object framelessGetCoarse(Closure c, int site, int sites, int pc) {
    Object[] cache = c.names;
    NameHit hit =
        cache != null
                && cache[site] instanceof NameHit cached
                && cached.env == c.outer
                && cached.epoch == bindingEpoch
            ? cached
            : framelessHit(c, site, sites, (String) c.code.instructions().get(pc).data(), false);
    if (hit == null) return DECLINED;
    Object value = hit.cell.value;
    if (value == EMPTY || value instanceof LazyBinding) return DECLINED;
    hit.misses = 0;
    return value;
  }

  // What cachedGet would cache for a call without a frame, which reads its closure's scope. A
  // fresh closure then needs no frame to fill its cache. A site that writes caches only a cell
  // that opSET can change with no other effect: not a constant and not an import.
  private NameHit framelessHit(Closure c, int site, int sites, String name, boolean writes) {
    for (Environment e = c.outer; e != null; e = e.parent) {
      if (e.with != null) return null;
      BindingCell cell = e.cells.get(name);
      if (cell == null) continue;
      if (cell.getClass() != BindingCell.class) return null;
      if (writes && (cell.constant || !e.imports.isEmpty() && e.imports.contains(name)))
        return null;
      if (c.names == null) c.names = new Object[sites];
      NameHit hit = c.names[site] instanceof NameHit old ? old : new NameHit();
      hit.env = c.outer;
      hit.cell = cell;
      hit.epoch = bindingEpoch;
      // The reference that resolve gives for this binding.
      hit.holder = e.cells == globals.cells ? globals : e;
      c.names[site] = hit;
      return hit;
    }
    return null;
  }

  // The cached binding of a name site of a call without a frame, or null.
  private NameHit framelessHit(Closure c, int site, int sites, int pc, boolean writes) {
    Object[] cache = c.names;
    if (cache != null
        && cache[site] instanceof NameHit cached
        && cached.env == c.outer
        && cached.epoch == bindingEpoch) return cached;
    return framelessHit(c, site, sites, (String) c.code.instructions().get(pc).data(), writes);
  }

  // RESOLVE of a name that an environment holds, as opRESOLVE finds it. A with object, the
  // global object and a missing name can change without a new epoch, so these give DECLINED
  // without a step.
  public Object framelessResolve(Activation f, Closure c, int site, int sites, int pc) {
    Object holder = framelessResolveCoarse(c, site, sites, pc);
    return holder == DECLINED || payAt(f, pc) ? holder : DECLINED;
  }

  // framelessResolve at the coarse level, which takes no step for a name.
  public Object framelessResolveCoarse(Closure c, int site, int sites, int pc) {
    NameHit hit = framelessHit(c, site, sites, pc, false);
    if (hit == null) return DECLINED;
    hit.misses = 0;
    return hit.holder;
  }

  // SET of a cached binding, with the reference that RESOLVE gave or null if the SET resolves
  // the name itself. It is the same cell that opSET finds. A binding in its temporal dead zone,
  // or a reference to a different binding, gives false before any effect, and opSET does the
  // step with a frame.
  public boolean framelessSet(
      Activation f, Closure c, Object ref, Object value, int site, int sites, int pc) {
    BindingCell cell = framelessCell(c, ref, site, sites, pc);
    if (cell == null || !payAt(f, pc)) return false;
    cell.value = value;
    return true;
  }

  // framelessSet at the coarse level, which takes no step for a name.
  public boolean framelessSetCoarse(
      Closure c, Object ref, Object value, int site, int sites, int pc) {
    BindingCell cell = framelessCell(c, ref, site, sites, pc);
    if (cell == null) return false;
    cell.value = value;
    return true;
  }

  // The cell that framelessSet writes, or null if opSET must do the step with a frame.
  private BindingCell framelessCell(Closure c, Object ref, int site, int sites, int pc) {
    NameHit hit = framelessHit(c, site, sites, pc, true);
    if (hit == null || ref != null && ref != hit.holder || hit.cell.value == EMPTY) return null;
    hit.misses = 0;
    return hit.cell;
  }

  // The receiver as opTHIS gives it, unless that would box a primitive: the box must be the
  // same object for the whole call. The global object for a missing one is always the same.
  public Object framelessThis(Activation f, Object receiver, boolean boxes, int pc) {
    receiver = framelessThisCoarse(receiver, boxes);
    return receiver != DECLINED && payAt(f, pc) ? receiver : DECLINED;
  }

  // framelessThis at the coarse level, which takes no step for the receiver.
  public Object framelessThisCoarse(Object receiver, boolean boxes) {
    receiver = Construction.receiver(receiver);
    if (receiver instanceof DerivedThis || receiver == EMPTY) return DECLINED;
    return CallEntry.stableThis(this, boxes, receiver);
  }

  // Instructions that take nothing from a frame but their operands and their position.
  private Instruction step(Activation f, int pc) {
    f.pc = pc;
    if (exact) payStep(f);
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

  // The arguments object of a frameless call, as a call with a frame makes it. The values come
  // from guest code, so they need no import.
  public Object framelessArguments(Closure callee, Object[] args) {
    return ArgumentsObject.create(this, callee, args, false, null, 0, null);
  }

  // The frame an ordinary call would have built, taking the activation's place among the
  // callers. The caller stores the registers that are live at pc.
  public Frame materialize(
      OptimizedCode code, Activation called, Object receiver, int depth, int nesting, int pc) {
    Closure c = called.callee;
    Code body = c.code;
    framedCalls++;
    if (HandoverStats.ON) HandoverStats.count("materialize at " + HandoverStats.op(called, pc));
    Frame f = new Frame(body, c.outer, Frame.DISCARD);
    int base = body.methods().directBase(body), arity = body.methods().arity(body);
    Object[] regs = f.regs;
    for (int k = base; k < base + arity; k++) regs[k] = UNDEFINED;
    Arrays.fill(regs, base + arity, regs.length, EMPTY);
    if (body.arrow()) {
      f.receiver = c.lexicalThis;
      f.newTarget = c.lexicalTarget;
    } else if (receiver instanceof Construction construction) {
      f.receiver = construction.object;
      f.newTarget = construction.target;
      f.constructing = true;
    } else {
      f.receiver = receiver;
      f.newTarget = UNDEFINED;
    }
    f.callee = c;
    f.caller = called.caller;
    f.opt = code;
    f.depth = depth;
    f.nesting = nesting + code.extraNesting;
    f.program = CompiledBody.baseline(body);
    f.pc = pc;
    if (trace != null) {
      int at = trace.top(c);
      if (at >= 0) trace.entries[at] = f;
    }
    return f;
  }

  // The callers of f are frameless calls on the JVM stack, and an instruction needs their frames.
  // The frame stops before the instruction, as for a child frame. Each frameless caller then
  // makes its frame and adopts its callee, and the trampoline runs the instruction again. The
  // instruction gives back its step, as it takes the step again then.
  private void rerun(Frame f) {
    f.pc--;
    f.child = f;
    if (exact) remaining++;
  }

  // After the function's ordinary code ran in a frame built part way through a frameless call.
  public Object finishFrameless(Frame f, boolean ran) {
    if (f.child == f) f.child = null;
    if (!ran) f.opt = null;
    if (f.child != null || f.pc != f.code.instructions().size()) return suspend(f);
    return f.result;
  }

  // The same at the exact level, with the step of the return.
  public Object finishFramelessExact(Frame f, boolean ran) {
    if (f.child == f) f.child = null;
    if (!ran) f.opt = null;
    if (f.child != null || f.pc != f.code.instructions().size()) return suspend(f);
    charge(1);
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
    if (HandoverStats.ON) {
      HandoverStats.uncount("materialize at " + HandoverStats.op(f, f.pc));
      HandoverStats.count("materialize to adopt after " + HandoverStats.op(f, f.pc - 1));
    }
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
          f.env.catchClause = true;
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
      guest.capture(caughtTrace());
    JsException pending = transfer(f, EMPTY, e);
    if (pending != null) throw pending;
  }

  public Instruction next(Frame f) {
    instructionStep();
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

  // Built-ins read properties here and test the values for String, so a rope becomes flat.
  public Object read(JsObject object, Object key, Object receiver) {
    Object value = receiver == object ? object.get(key) : object.lookup(key, receiver);
    if (value instanceof BindingCell cell) return flat(cell.get());
    if (value instanceof PropertyAccessor acc)
      return acc.read() == null ? UNDEFINED : flat(invokeCallback(acc.read(), receiver));
    return flat(value);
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
      source = flat(source);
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
          Object value = callbackBoundary(it::nextValue);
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
    // The compiler's own errors, such as a call as an assignment target in sloppy code.
    if (i.data() instanceof String message) throw new GuestException("ReferenceError", message);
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

  public void opENTER(Frame f) {
    Instruction i = next(f);
    if (i.left() < 0) {
      f.env = new Environment(f.env, new WithScope(this, box(f.regs[i.right()])));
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
      jumpStep(f, (Integer) data);
      f.pc = (Integer) data;
    }
  }

  public void opPRESENT(Frame f) {
    var i = next(f);
    var a = i.left();
    var data = i.data();
    var r = f.regs;

    if (r[a] != null && r[a] != UNDEFINED) {
      jumpStep(f, (Integer) data);
      f.pc = (Integer) data;
    }
  }

  public void opTRUE(Frame f) {
    var i = next(f);
    var a = i.left();
    var data = i.data();
    var r = f.regs;

    if (truth(r[a])) {
      jumpStep(f, (Integer) data);
      f.pc = (Integer) data;
    }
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

  private static final class NameHit {
    Environment env;
    BindingCell cell;
    // The environment that holds the cell, as resolve gives it. Only sites without a frame set it.
    Environment holder;
    long epoch;
    int misses;
  }

  // A name that cachedGet already caches for this scope, as the framed entry reads it first:
  // the step at pc, or DECLINED without a step for cachedGet to do the whole thing.
  public Object framedGet(Frame f, int site, int pc) {
    Object[] cache = f.callee == null ? null : f.callee.names;
    if (cache != null
        && cache[site] instanceof NameHit hit
        && hit.env == f.env
        && hit.epoch == bindingEpoch) {
      Object value = hit.cell.value;
      if (value != EMPTY && !(value instanceof LazyBinding)) {
        hit.misses = 0;
        f.pc = pc;
        if (exact) pay();
        return value;
      }
    }
    return DECLINED;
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
          instructionStep();
          f.regs[f.code.instructions().get(f.pc++).dest()] = value;
          return;
        }
      } else if (++hit.misses > CachePolicy.NAME_MISSES) {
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
      if (e.with != null) return;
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
    f.regs[i.dest()] = resolve(f.env, (String) i.data());
  }

  // A reference: the environment that holds the name, the global environment for a property of
  // the global object, or FALSE when nothing does. SET and GET_RESOLVED use it later without
  // searching again, as the spec does when code runs between resolution and use.
  private Object resolve(Environment env, String name) {
    for (Environment e = env; e != null; e = e.parent)
      if (e.with == null ? e.cells.containsKey(name) : e.with.has(name))
        return e.cells == globals.cells ? globals : e;
    return globalObject.has(name) ? globals : Boolean.FALSE;
  }

  public void opGET_RESOLVED(Frame f) {
    var i = next(f);
    String name = (String) i.data();
    Object ref = i.left() < 0 ? resolve(f.env, name) : f.regs[i.left()];
    f.regs[i.dest()] =
        switch (i.right()) {
          case Instructions.RESOLVED_THIS ->
              ref instanceof Environment e && e.with != null ? e.with.object : UNDEFINED;
          case Instructions.RESOLVED_TYPE ->
              ref == Boolean.FALSE ? "undefined" : typeOf(resolved(f, ref, i));
          default -> resolved(f, ref, i);
        };
  }

  // GetValue of a reference.
  private Object resolved(Frame f, Object ref, Instruction i) {
    String name = (String) i.data();
    if (ref instanceof Environment env) {
      if (env.with != null) return env.with.value(name, i.strict());
      BindingCell cell = env.cells.get(name);
      if (cell != null) {
        if (cell.value == EMPTY)
          throw new GuestException(
              "ReferenceError", "Uninitialized " + name, GuestException.Origin.UNINITIALIZED);
        return cell.get();
      }
      if (env == globals && (globalObject.has(name) || !i.strict()))
        return read(globalObject, name);
    }
    throw new GuestException(
        "ReferenceError",
        "Unknown " + name + " at offset " + i.offset(),
        GuestException.Origin.UNBOUND_READ);
  }

  public void opSET(Frame f) {
    var i = next(f);
    var a = i.left();
    var data = i.data();
    var r = f.regs;

    Environment from = f.env;
    if (i.right() != 0) {
      Object ref = r[i.right() - 1];
      if (Boolean.FALSE.equals(ref)) {
        if (!i.strict()) {
          implicitGlobal((String) data, r[a]);
          return;
        }
        throw new GuestException(
            "ReferenceError",
            "Unresolvable assignment " + data,
            GuestException.Origin.UNBOUND_WRITE);
      }
      if (ref instanceof Environment env) {
        if (env != globals) {
          assign(env, (String) data, r[a], i.strict());
          return;
        }
        from = globals;
      }
    }
    var cell = from.writable((String) data);
    if (cell == null) {
      if (!globalObject.has(data) && i.strict())
        throw new GuestException("ReferenceError", "Unknown " + data);
      if (!JsProxy.put(this, globalObject, data, r[a], globalObject) && i.strict())
        throw new GuestException("TypeError", "Global assignment rejected");
      return;
    }
    if (cell.constant) {
      if (cell.silent && !i.strict()) return;
      throw new GuestException("TypeError", "Assignment to constant " + data);
    }
    cell.set(r[a], i.strict());
  }

  // PutValue to a reference that RESOLVE made in an environment other than the global one.
  private void assign(Environment env, String name, Object value, boolean strict) {
    if (env.with != null) {
      env.with.set(name, value, strict);
      return;
    }
    BindingCell cell = env.cells.get(name);
    if (cell == null) {
      // Code deleted a binding that sloppy eval made after the reference found it.
      if (strict) throw new GuestException("ReferenceError", "Unknown " + name);
      cell = new BindingCell(false, value);
      cell.variable = cell.deletable = true;
      env.cells.put(name, cell);
      bindingsChanged();
      return;
    }
    if (!env.imports.isEmpty() && env.imports.contains(name))
      throw new GuestException("TypeError", "Cannot assign import");
    if (cell.value == EMPTY)
      throw new GuestException(
          "ReferenceError", "Uninitialized " + name, GuestException.Origin.UNINITIALIZED);
    if (cell.constant) {
      if (cell.silent && !strict) return;
      throw new GuestException("TypeError", "Assignment to constant " + name);
    }
    cell.set(value, strict);
  }

  // A sloppy assignment to an unresolvable name. The binding is a deletable global property,
  // kept in a cell like a var so that later reads hit the name caches.
  private void implicitGlobal(String name, Object value) {
    if (!globalObject.extensible) return;
    BindingCell cell = new BindingCell(false, value);
    cell.intrinsic = cell.variable = true;
    globals.cells.put(name, cell);
    globalObject.properties.put(name, cell);
    bindingsChanged();
  }

  // Forgets a deleted global property's binding, so the name no longer resolves.
  public void globalRemoved(Object key, BindingCell cell) {
    if (key instanceof String name && globals.cells.remove(name, cell)) bindingsChanged();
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
      // Shaped storage lets the inline caches and frameless writes use the slots of the object.
      f.receiver =
          new JsObject(
              this,
              proto instanceof JsObject o ? o : functionRealm(target).objectPrototype,
              new ShapedMap());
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
      if (superDepth >= Limits.SUPER_DEPTH) throw tooDeep();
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
        Values.flatArguments(args);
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
    if (i.data() == Boolean.TRUE && !(receiver instanceof JsObject)) {
      CallEntry.boxThis(this, f);
      receiver = f.receiver;
    }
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
    Object data = i.data();
    if (data instanceof Double index) {
      // An element of an array literal. The array is new and has no holes before this index
      // unless the literal has an elision, so the element usually goes at the end of the dense
      // part.
      var array = (JsObject) target;
      if (array.properties instanceof ArrayMap elements
          && elements.appendAt(index.longValue(), value)) return;
      array.write(Values.integerString(index.longValue()), value);
      return;
    }
    Object key = data instanceof Integer ? propertyKey(computed) : data;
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
    // An element of an array or a typed array does not need a string key.
    if (data instanceof Integer slot
        && i.dest() == 0
        && r[slot] instanceof Double n
        && ElementSites.target(r[a], n, r[b]) instanceof Object target) {
      ElementSites.store(target, n.intValue(), r[b]);
      return;
    }
    Object key = data instanceof Integer slot ? propertyKey(r[slot]) : data;
    if (key instanceof PrivateName p) {
      key = f.env.resolve(p.id()).value;
      if (!(r[a] instanceof JsObject receiver) || !receiver.properties.containsKey(key))
        throw new GuestException("TypeError", "Invalid private receiver");
    }
    // Sloppy code ignores a failed assignment. It reads its mode only where strict code throws.
    if (i.dest() > 0 || !(r[a] instanceof JsObject)) {
      Object receiver = i.dest() > 0 ? r[i.dest() - 1] : r[a];
      JsObject base = i.dest() > 0 ? requireObject(r[a]) : box(r[a]).prototype;
      if (!JsProxy.put(this, base, key, r[b], receiver) && i.strict())
        throw new GuestException("TypeError", "Property assignment rejected");
      return;
    }
    JsObject o = (JsObject) r[a];
    if (!(key instanceof Brand) && o instanceof JsProxy proxy) {
      if (!JsProxy.put(this, proxy, key, r[b], proxy) && i.strict())
        throw new GuestException("TypeError", "Proxy rejected assignment");
      return;
    }
    if (o instanceof TypedArray t && t.indexed(key)) {
      if (!t.store(key, r[b]) && i.strict())
        throw new GuestException("TypeError", "Immutable typed array");
      return;
    }
    if (o instanceof ModuleNamespace) {
      if (!i.strict()) return;
      throw new GuestException("TypeError", "Read-only namespace");
    }
    if (!(key instanceof Brand) && !o.properties.containsKey(key)) {
      JsObject proto = o.prototype;
      for (; proto != null; proto = proto.prototype) {
        if (proto instanceof JsProxy || proto instanceof TypedArray typed && typed.indexed(key)) {
          if (!JsProxy.put(this, proto, key, r[b], o) && i.strict())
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
        if (!i.strict()) return;
        throw new GuestException("TypeError", "Read-only property");
      }
      if (o.properties.containsKey(key)) mapped.set(r[b], true);
      else o.write(key, r[b]);
      return;
    }
    if (current instanceof PropertyAccessor acc) {
      if (acc.write() == null) {
        if (!i.strict()) return;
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
      if (o.array) {
        if (!o.write(key, r[b], false) && i.strict())
          throw new GuestException("TypeError", "Read-only array length");
      } else o.write(key, r[b]);
    } else if (i.strict()) throw new GuestException("TypeError", "Read-only property");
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
    // The flat string replaces the rope in the register, so that later reads take the fast path.
    if (r[a] instanceof Rope rope) r[a] = rope.toString();
    Object key = data instanceof Integer slot ? propertyKey(r[slot]) : data;
    if (key instanceof PrivateName p) {
      key = f.env.resolve(p.id()).value;
      if (!(r[a] instanceof JsObject receiver) || !receiver.properties.containsKey(key))
        throw new GuestException("TypeError", "Invalid private receiver");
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
      // Only a read from a function tests the key. Thus other reads do not do this test.
      if (o instanceof Closure fn && LegacyFunctionReflection.reads(fn, key)) {
        Object value =
            key.equals("caller")
                ? LegacyFunctionReflection.caller(f, fn)
                : LegacyFunctionReflection.arguments(this, f, fn);
        if (value == LegacyFunctionReflection.PARTIAL) rerun(f);
        else r[d] = value;
        return;
      }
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
      BindingCell self = new BindingCell(true, fn);
      self.silent = true;
      lexical.cells.put(named.id(), self);
      fn.properties.put("name", named.id());
    } else fn = new Closure(this, (Code) data, f.env);
    fn.method = i.right() != 0;
    if (fn.method) fn.home = (JsObject) r[i.left()];
    if (fn.code.arrow()) {
      if (!(f.receiver instanceof JsObject)) CallEntry.boxThis(this, f);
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

  // CALL, CONSTRUCT and EVAL from baseline, and from optimized code that did not call directly.
  @SuppressWarnings("unchecked")
  private void invoke(Frame f) {
    var i = next(f);
    var r = f.regs;
    var indices = (List<Integer>) i.data();
    boolean construct = i.op() == Op.CONSTRUCT;
    int d = i.dest();
    Object fn = r[i.left()];
    // Built-ins and host functions test their receiver and arguments for String.
    Object receiver =
        i.right() < 0 ? UNDEFINED : fn instanceof Closure ? r[i.right()] : flat(r[i.right()]);
    if (fn instanceof Builtin builtin && builtin.owner == this && indices.size() == 1) {
      Object value = oneArgument(builtin, i.op(), r[indices.getFirst()]);
      if (value != EMPTY) {
        r[d] = value;
        return;
      }
    }
    Object[] args = arguments(r, indices, fn);
    if (!(fn instanceof Closure)) Values.flatArguments(args);
    // An if chain rather than a pattern switch, which would bootstrap a type switch call site.
    if (fn instanceof JsObject foreign && foreign.owner != this && !(foreign instanceof JsProxy))
      r[d] = callRelated(foreign, receiver, args, construct);
    else if (fn instanceof JsProxy proxy)
      r[d] = callbackBoundary(() -> proxy.invoke(this, receiver, args, construct, proxy));
    else if (fn instanceof Builtin builtin) callBuiltin(f, i, builtin, receiver, args);
    else if (fn instanceof ErrorConstructor ctor) {
      r[d] = ctor.invoke(args);
    } else if (construct) constructFrame(f, fn, args, d);
    else if (fn instanceof Closure c && c.classConstructor)
      throw new GuestException("TypeError", "Class requires new");
    else if (fn instanceof StringPadding pad) r[d] = pad.apply(receiver, args);
    else if (fn instanceof HostFunction h) r[d] = invokeHost(h, args);
    else callFrame(f, i, fn, args);
  }

  private void callBuiltin(Frame f, Instruction i, Builtin fn, Object receiver, Object[] args) {
    boolean construct = i.op() == Op.CONSTRUCT;
    Object[] r = f.regs;
    int d = i.dest();
    if (i.op() == Op.EVAL && fn == evalFunction) r[d] = evaluate(arg(args, 0), f, i.strict());
    else if (construct && fn == promiseConstructor)
      r[d] = PromiseBuiltins.constructPromise(this, arg(args, 0));
    else if (construct && fn.construct != null) r[d] = fn.construct.apply(UNDEFINED, args);
    else if (fn.callsThrough != 0 && i.op() == Op.CALL && callThrough(f, d, fn, receiver, args))
      return;
    else if (!construct || fn == arrayConstructor || fn == objectConstructor)
      r[d] = fn.body.apply(receiver, args);
    else constructFrame(f, fn, args, d);
  }

  // Function.prototype.call and apply and Reflect.apply run an ordinary closure as the caller's
  // callee on this trampoline, as the spec's tail call in them allows, rather than on a nested
  // one. Recursion through them then goes as deep as plain recursion and costs no JVM stack.
  // False before anything has happened for other targets, which take the built-in's own path.
  private boolean callThrough(Frame f, int d, Builtin fn, Object receiver, Object[] args) {
    boolean reflect = fn.callsThrough == Builtin.REFLECT_APPLY;
    if (!((reflect ? arg(args, 0) : receiver) instanceof Closure c)
        || c.owner != this
        || c.classConstructor
        || c.code.async()
        || c.code.generator()) return false;
    Object self = arg(args, reflect ? 1 : 0);
    Object[] list =
        switch (fn.callsThrough) {
          case Builtin.CALL -> ObjectBuiltins.called(args);
          case Builtin.APPLY -> ObjectBuiltins.applied(this, arg(args, 1));
          default -> JsProxy.args(this, arg(args, 2));
        };
    var called = frame(c, list, d);
    if (!c.code.arrow()) called.receiver = self;
    called.caller = f;
    f.child = called;
    return true;
  }

  // The one-argument built-ins that need no argument array, or EMPTY for any other call.
  private Object oneArgument(Builtin builtin, Op op, Object arg) {
    if (op == Op.CALL) return unaryBuiltin(builtin.body, arg);
    // A fixed-size array here can be eliminated when the JVM inlines the constructor.
    if (op == Op.CONSTRUCT
        && builtin.construct != null
        && builtin != promiseConstructor
        && !(arg instanceof Spread))
      return builtin.construct.apply(UNDEFINED, new Object[] {flat(arg)});
    return EMPTY;
  }

  private static Object[] arguments(Object[] r, List<Integer> indices, Object fn) {
    // Keep the varargs arrays passed to public HostFunction callbacks independent.
    Object[] args =
        indices.isEmpty() && fn instanceof Builtin ? NO_ARGUMENTS : new Object[indices.size()];
    boolean spread = false;
    for (int k = 0; k < args.length; k++) {
      args[k] = r[indices.get(k)];
      spread |= args[k] instanceof Spread;
    }
    if (!spread) return args;
    var all = new ArrayList<Object>();
    for (Object value : args) {
      if (value instanceof Spread list) all.addAll(list.values());
      else all.add(value);
    }
    return all.toArray();
  }

  private void constructFrame(Frame f, Object fn, Object[] args, int d) {
    if (HandoverStats.ON) framedStat(f, fn);
    Frame called = frame(fn, args, d);
    if (called.callee.method
        || called.code.arrow()
        || called.code.generator()
        || called.code.async())
      throw new GuestException("TypeError", "Generator is not constructible");
    prepareConstruction(called, args, called.callee);
    called.caller = f;
    f.child = called;
  }

  private void callFrame(Frame f, Instruction i, Object fn, Object[] args) {
    if (HandoverStats.ON) framedStat(f, fn);
    int d = i.dest();
    var called = frame(fn, args, d);
    if (i.right() >= 0 && !called.code.arrow()) called.receiver = f.regs[i.right()];
    if (called.code.async()) f.regs[d] = callbackBoundary(() -> start(called));
    else if (called.code.generator()) f.regs[d] = GeneratorBuiltins.generator(this, called);
    else if (called.opt != null
        && i.op() == Op.CALL
        && nests(f.depth, f.nesting)
        && !f.program.tailCall(f.pc - 1)) runDirect(f, called, d);
    else {
      called.caller = f;
      f.child = called;
    }
  }

  private void framedStat(Frame f, Object fn) {
    HandoverStats.count(
        "framed "
            + HandoverStats.op(f, f.pc - 1)
            + (f.program != null && f.program.tailCall(f.pc - 1) ? " in tail position" : "")
            + (f.opt != null
                ? " from optimized: "
                : " from baseline (" + HandoverStats.callee(f.callee, this) + "): ")
            + HandoverStats.callee(fn, this));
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
    jumpStep(f, (Integer) jump.data());
    f.pc = (Integer) jump.data();
  }

  /// Changes of property attributes so far. A change can make a key of a prototype enumerable.
  public int attributeChanges;

  // Prototype chains that for-in loops over ordinary objects check again and again. Each entry is
  // the first prototype, the count of attribute changes at the time of the check and the shapes
  // of a chain with no enumerable string key. Null shapes record a chain that failed the check.
  // That record can only make a loop take the general path, so it needs no other test.
  private final JsObject[] quietStarts = new JsObject[CachePolicy.QUIET_CHAINS];
  private final Shape[][] quietShapes = new Shape[CachePolicy.QUIET_CHAINS][];
  private final int[] quietChanges = new int[CachePolicy.QUIET_CHAINS];
  private int quietNext;

  /// Whether a prototype and the objects after it have no enumerable string key, as the shapes and
  /// the attributes prove. False if the proof needs a closer look.
  ///
  /// @param first the first prototype, or null
  /// @return true if a for-in loop gets no key from the chain
  public boolean quietPrototypes(JsObject first) {
    if (first == null) return true;
    for (int k = 0; k < quietStarts.length; k++)
      if (quietStarts[k] == first && quietChanges[k] == attributeChanges) {
        if (quietShapes[k] == null) return false;
        if (sameChain(first, quietShapes[k])) return true;
      }
    Shape[] shapes = quietShapes(first);
    int k = quietNext;
    quietNext = (k + 1) % quietStarts.length;
    quietStarts[k] = first;
    quietShapes[k] = shapes;
    quietChanges[k] = attributeChanges;
    return shapes != null;
  }

  private static boolean sameChain(JsObject first, Shape[] shapes) {
    JsObject p = first;
    for (Shape shape : shapes) {
      if (p == null || PropertyCache.shapeOf(p) != shape) return false;
      if (p.properties instanceof ArrayMap elements && elements.indexed()) return false;
      p = p.prototype;
    }
    return p == null;
  }

  // The shapes of a chain whose ordinary objects have no index key and only string keys with
  // attributes that are not enumerable, or null.
  private static Shape[] quietShapes(JsObject first) {
    List<Shape> shapes = new ArrayList<>();
    for (JsObject p = first; p != null; p = p.prototype) {
      if (p.getClass() != JsObject.class || !(PropertyCache.shapeOf(p) instanceof Shape shape))
        return null;
      if (p.properties instanceof ArrayMap elements && elements.indexed()) return null;
      for (String key : shape.keys())
        if (p.flags == null
            || !(p.flags.get(key) instanceof PropertyAttributes a)
            || a.enumerable()) return null;
      shapes.add(shape);
    }
    return shapes.toArray(Shape[]::new);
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
      if (values.done) {
        jumpStep(f, (int) i.data());
        f.pc = (int) i.data();
      }
    } else {
      Iterator<?> keys = (Iterator<?>) source;
      if (keys.hasNext()) f.regs[i.dest()] = keys.next();
      else {
        jumpStep(f, (int) i.data());
        f.pc = (int) i.data();
      }
    }
  }

  public void opDELETE(Frame f) {
    var i = next(f);
    var a = i.left();
    var d = i.dest();
    var data = i.data();
    var r = f.regs;

    // Identifier deletion is emitted only for non-strict code.
    if (a < 0) {
      for (Environment env = f.env; env != null && env.cells != globals.cells; env = env.parent) {
        if (env.with != null) {
          if (!env.with.has(data)) continue;
          r[d] = env.with.delete((String) data);
          return;
        }
        BindingCell cell = env.cells.get(data);
        if (cell == null) continue;
        r[d] = cell.deletable;
        if (cell.deletable) {
          env.cells.remove(data);
          bindingsChanged();
        }
        return;
      }
      BindingCell global = globals.cells.get(data);
      // A lexical declaration is not a global object property and cannot be deleted.
      if (global != null && globalObject.properties.get(data) != global
          || !globalObject.attributes(data).configurable()) {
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
    // Sloppy code answers false where strict code throws, and reads its mode only there.
    if (r[a] instanceof JsProxy proxy) {
      boolean ok = JsProxy.delete(proxy, key);
      if (!ok && i.strict()) throw new GuestException("TypeError", "Proxy rejected deletion");
      r[d] = ok;
      return;
    }
    if (r[a] instanceof Rope rope) r[a] = rope.toString();
    if (r[a] instanceof String text
        && (key.equals("length")
            || JsObject.index(key) >= 0 && JsObject.index(key) < text.length())) {
      if (i.strict()) throw new GuestException("TypeError", "String property is not configurable");
      r[d] = false;
      return;
    }
    if (r[a] instanceof JsObject target) {
      boolean ok = deleteProperty(target, key);
      if (!ok && i.strict()) throw new GuestException("TypeError", "Cannot delete property");
      r[d] = ok;
    } else r[d] = true;
  }

  // [[Delete]]: whether the property is gone.
  boolean deleteProperty(JsObject target, Object key) {
    if (target instanceof JsProxy proxy) return JsProxy.delete(proxy, key);
    target.materializePrototype(key);
    if (target instanceof TypedArray t && t.validIndex(key)
        || !target.attributes(key).configurable()
        || target == globalObject
            && target.properties.get(key) instanceof BindingCell c
            && !c.intrinsic) return false;
    if (target == globalObject) {
      globals.cells.remove(key);
      bindingsChanged();
    }
    target.remove(key);
    return true;
  }

  public void opJUMP(Frame f) {
    var i = next(f);
    var data = i.data();
    jumpStep(f, (Integer) data);
    f.pc = (Integer) data;
  }

  public void opFALSE(Frame f) {
    var i = next(f);
    var a = i.left();
    var data = i.data();
    var r = f.regs;

    if (!truth(r[a])) {
      jumpStep(f, (Integer) data);
      f.pc = (Integer) data;
    }
  }

  public void opADD(Frame f) {
    var i = next(f);
    var a = i.left();
    var b = i.right();
    var d = i.dest();
    var r = f.regs;

    if (r[a] instanceof Double left && r[b] instanceof Double right)
      r[d] = Values.boxedNumber(left + right);
    else r[d] = Operators.add(r[a], r[b]);
  }

  public void opLESS(Frame f) {
    var i = next(f);
    var a = i.left();
    var b = i.right();
    var d = i.dest();
    var r = f.regs;

    if (r[a] instanceof Double left && r[b] instanceof Double right) r[d] = left < right;
    else r[d] = Operators.less(r[a], r[b]);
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
    r[d] = Operators.binary((String) data, r[a], r[b]);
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
    if (f.yieldSlot >= 0
        || ++f.loops < (f.callee == null ? TierPolicy.SCRIPT_LOOPS : TierPolicy.FUNCTION_LOOPS))
      return;
    f.loops = 0;
    if (execution == ExecutionMode.BASELINE) return;
    var code = methods(f.code).looped(f.code, f.regs, execution == ExecutionMode.EAGER);
    if (code != null && code.enters(f.pc)) f.opt = code;
  }

  // A back edge that stays in one baseline chunk. The chunk goes on unless optimized code can
  // now enter at the loop header.
  public boolean loop(Frame f) {
    if (execution != ExecutionMode.BASELINE) backEdge(f);
    return f.opt == null;
  }

  // Generic optimized code at a loop header with every live register in the frame.
  public boolean loopHot(Frame f) {
    if (f.yieldSlot >= 0) return false;
    var code = methods(f.code).hot(f.code, f.regs);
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
    GuestStack.used = true;
    relinkSelf();
  }

  public List<JsFrame> stackTrace() {
    return trace == null ? List.of() : trace.snapshot();
  }

  // The trace for an error that a trampoline or a try statement caught. The activations that
  // made the error are no longer on the JVM stack.
  private List<JsFrame> caughtTrace() {
    return trace == null ? List.of() : trace.snapshot();
  }

  public List<JsFrame> errorStack(Object value) {
    return value instanceof ErrorValue error ? error.frames : List.of();
  }

  public Object execute(Frame first) {
    if (trace == null) return executeFrames(first);
    var previous = GuestStack.CURRENT.get();
    GuestStack.CURRENT.set(trace);
    int base = trace.size;
    try {
      return executeFrames(first);
    } finally {
      trace.size = base;
      GuestStack.CURRENT.set(previous);
    }
  }

  private Object executeFrames(Frame first) {
    if (first.callee != null && first.callee.classConstructor && !first.constructing)
      throw new GuestException("TypeError", "Class requires new");
    Frame top = first;
    int depth = 1;
    // A frame left by a frameless call from the host may already have callees waiting.
    while (top.child != null) {
      Frame next = top.child;
      top.child = null;
      if (canTailCall(top)) {
        next.caller = top.caller;
        next.dest = top.dest;
      } else depth++;
      top = next;
    }
    // The entry of this trampoline in the guest stack, which holds its top frame.
    int slot = -1;
    while (true) {
      Frame f = top;
      if (trace != null) {
        if (slot < 0) slot = trace.push(f, 0);
        else trace.entries[slot] = f;
      }

      try {
        // The callee has not started, so its caller is the first that can catch this.
        if (depth > Limits.GUEST_DEPTH) throw tooDeep();
        // Completion errors from a derived constructor belong to its caller.
        if (f.pc == f.code.instructions().size()) {
          instructionStep();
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
        f.nesting = (callbacks == 0 ? 0 : CALLBACK_BASE) + (f.opt != null ? f.opt.extraNesting : 0);
        if (f.program == null) f.program = CompiledBody.baseline(f.code);
        if (f.opt != null && f.opt.run(this, f)) {
          if (COUNTERS) optimizedRuns++;
        } else {
          f.opt = null;
          int from = f.pc;
          f.program.run(this, f);
          // A chunk that stopped for optimized code has already counted its back edge.
          if (f.pc <= from
              && f.child == null
              && f.opt == null
              && execution != ExecutionMode.BASELINE) backEdge(f);
        }
        if (f.yieldSlot >= 0) return f.regs[f.suspension().left()];
        if (f.child == f) f.child = null;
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
          guest.capture(caughtTrace());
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
