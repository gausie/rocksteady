package ie.gaus.rocksteady.internal.runtime;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.Engine.display;
import static ie.gaus.rocksteady.internal.runtime.Values.EMPTY;
import static ie.gaus.rocksteady.internal.runtime.Values.NO_ARGUMENTS;
import static ie.gaus.rocksteady.internal.runtime.Values.arg;
import static ie.gaus.rocksteady.internal.runtime.Values.flat;
import static ie.gaus.rocksteady.internal.runtime.Values.integer;
import static ie.gaus.rocksteady.internal.runtime.Values.number;
import static ie.gaus.rocksteady.internal.runtime.Values.string;

import ie.gaus.rocksteady.ExecutionMode;
import ie.gaus.rocksteady.JsException;
import ie.gaus.rocksteady.JsFrame;
import ie.gaus.rocksteady.ModuleResolver;
import ie.gaus.rocksteady.internal.binary.BinaryData;
import ie.gaus.rocksteady.internal.binary.DataView;
import ie.gaus.rocksteady.internal.binary.TypedArray;
import ie.gaus.rocksteady.internal.binary.TypedArrayBuiltins;
import ie.gaus.rocksteady.internal.builtins.ArrayBuiltins;
import ie.gaus.rocksteady.internal.builtins.Box;
import ie.gaus.rocksteady.internal.builtins.DisposableStack;
import ie.gaus.rocksteady.internal.builtins.ErrorBuiltins;
import ie.gaus.rocksteady.internal.builtins.FinalizationRegistry;
import ie.gaus.rocksteady.internal.builtins.GeneratorBuiltins;
import ie.gaus.rocksteady.internal.builtins.GlobalFunctions;
import ie.gaus.rocksteady.internal.builtins.IntrinsicIterators;
import ie.gaus.rocksteady.internal.builtins.IteratorBuiltins;
import ie.gaus.rocksteady.internal.builtins.JSON;
import ie.gaus.rocksteady.internal.builtins.JsDate;
import ie.gaus.rocksteady.internal.builtins.JsMath;
import ie.gaus.rocksteady.internal.builtins.JsPromise;
import ie.gaus.rocksteady.internal.builtins.JsProxy;
import ie.gaus.rocksteady.internal.builtins.KeyedCollection;
import ie.gaus.rocksteady.internal.builtins.NumberBuiltins;
import ie.gaus.rocksteady.internal.builtins.ObjectBuiltins;
import ie.gaus.rocksteady.internal.builtins.PromiseBuiltins;
import ie.gaus.rocksteady.internal.builtins.ShadowRealmBuiltins;
import ie.gaus.rocksteady.internal.builtins.ShadowRealmBuiltins.Shadow;
import ie.gaus.rocksteady.internal.builtins.StringBuiltins;
import ie.gaus.rocksteady.internal.builtins.SymbolBuiltins;
import ie.gaus.rocksteady.internal.builtins.WeakRefBuiltins;
import ie.gaus.rocksteady.internal.builtins.WeakRefBuiltins.WeakTarget;
import ie.gaus.rocksteady.internal.bytecode.CompiledBody;
import ie.gaus.rocksteady.internal.bytecode.HostNumbers;
import ie.gaus.rocksteady.internal.bytecode.OptimizedCode;
import ie.gaus.rocksteady.internal.bytecode.TierPolicy;
import ie.gaus.rocksteady.internal.compiler.ScriptCompiler;
import ie.gaus.rocksteady.internal.diagnostics.RealmProbe;
import ie.gaus.rocksteady.internal.ir.Instructions.Code;
import ie.gaus.rocksteady.internal.ir.Instructions.Instruction;
import ie.gaus.rocksteady.internal.ir.Template;
import ie.gaus.rocksteady.internal.modules.ModuleSourceObject;
import ie.gaus.rocksteady.internal.modules.Origin;
import ie.gaus.rocksteady.internal.objects.ArgumentsObject;
import ie.gaus.rocksteady.internal.objects.ArrayMap;
import ie.gaus.rocksteady.internal.objects.CachePolicy;
import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.objects.ObjectLiterals.Literal;
import ie.gaus.rocksteady.internal.objects.PropertyAccessor;
import ie.gaus.rocksteady.internal.objects.PropertyAttributes;
import ie.gaus.rocksteady.internal.objects.PropertyDescriptors;
import ie.gaus.rocksteady.internal.objects.PropertySites;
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
import ie.gaus.rocksteady.internal.runtime.Functions.TargetConstructor;
import ie.gaus.rocksteady.internal.runtime.Values.SmallIntegers;
import java.math.BigInteger;
import java.nio.file.*;
import java.util.*;
import java.util.function.*;

/** A JavaScript global environment and job queue confined to the thread that created it. */
public final class RuntimeRealm {
  final ExecutionMode execution;
  public long cacheHits;
  // Reads of optimized code that the method of a property site gave to the general search. Tests
  // use it to see which receivers the site methods answer.
  public long siteSearches;
  // Assignments of optimized code that the method of a property site gave to the general search.
  public long writeSearches;
  // Calls that ran in a frame, newly built or reused. Tests use it to check that a call took a
  // path without one, whichever tier provided it.
  long framedCalls;
  long optimizedRuns, deoptimizations, exits, framelessCalls;

  // The test JVM counts the runs of optimized code and the frameless calls for diagnostics. Other
  // JVMs leave the counts out of the call paths.
  public static final boolean COUNTERS = Boolean.getBoolean("rocksteady.counters");
  // Framed calls that found no optimized code, so ran baseline from their first instruction.
  long baselineCalls;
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
    counters.put("propertySiteSearches", siteSearches);
    counters.put("propertyWriteSearches", writeSearches);
    counters.put("baselineCalls", baselineCalls);
    counters.put("bindingChanges", bindingEpoch);
    counters.put("skippedBodies", CompiledBody.skippedBodies.get());
    counters.put("tooLargeBodies", CompiledBody.tooLargeBodies.get());
    counters.put("tooLargeSpeculations", CompiledBody.tooLargeSpeculations.get());
    counters.put("optimizerBuilds", CompiledBody.optimizerBuilds.get());
    counters.put("optimizerNanos", CompiledBody.optimizerNanos.get());
    counters.put("baselineNanos", CompiledBody.baselineNanos.get());
    return Collections.unmodifiableMap(counters);
  }

  // Built-ins charge their work through tick and charge. Steps holds the rules of the budget.
  public void tick() {
    Steps.charge(this, 1);
  }

  public void charge(int count) {
    Steps.charge(this, count);
  }

  // The step counting level. EXACT charges each instruction and each return; COARSE charges
  // each loop iteration and each call of a closure. Built-in work charges at both levels. The
  // coarse steps look for a stop only when a slice becomes empty, so their fast path is a
  // subtraction and a test. In a realm with no budget and no host predicate, they count nothing
  // and only look for a stop.
  public final boolean exact;

  public BooleanSupplier interrupted;
  // The steps of the current slice and of the slices after it. Steps changes them.
  long remaining, laterSlices;
  // Whether the coarse steps of the current outer call count nothing. Steps sets it.
  boolean uncounted;
  // The stop that the realm unwinds, if any. Steps keeps it through cleanup.
  HostAbort aborting;

  // Shaped, so that a property site can prove with shapes alone that it lacks a key.
  public final JsObject objectPrototype = new JsObject(this, null, new ShapedMap());
  JsObject iteratorPrototype;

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

  public Object reason(GuestException error) {
    if (error.kind() == JsException.Kind.CANCELLED) throw error;
    if (error.thrown != error) return error.thrown;
    ErrorBuiltins.errors(this);
    JsObject proto = errorPrototypes.get(error.kind().jsName());
    if (proto == null) return error;
    ErrorValue value = new ErrorValue(this, proto, error.kind().jsName());
    value.detail("message", error.detail());
    if (trace != null) value.capture(error.frames().isEmpty() ? stackTrace() : error.frames());
    else value.headingOnly();
    return value;
  }

  public void reject(JsPromise pending, GuestException e) {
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
    if (fn instanceof HostFunction h) return Calls.invokeHost(this, h, args);
    return callbackBoundary(
        () -> {
          Frame called = Calls.frame(this, fn, args, Frame.DISCARD);
          if (!called.code.arrow()) called.receiver = receiver;
          // The built-in that calls back can test the result for String.
          return flat(Trampoline.start(this, called));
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
        || c.code.parameterBase() < 0) return null;
    // Sloppy code boxes a primitive receiver again for each call, so it cannot keep one.
    receiver = CallEntry.stableThis(this, c.code.boxesThis(), receiver);
    if (receiver == DECLINED) return null;
    Frame f = Calls.buildFrame(this, c, NO_ARGUMENTS, Frame.DISCARD);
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
              Steps.callStep(this);
              return Trampoline.execute(this, f);
            });
    int locals = base + arity;
    Arrays.fill(r, 0, locals, null);
    Arrays.fill(r, locals, r.length, EMPTY);
    f.pc = 0;
    f.result = UNDEFINED;
    f.env = f.callee.outer;
    return result;
  }

  public JsPromise resolved(Object value) {
    if (value instanceof JsPromise p && read(p, "constructor") == promiseConstructor) return p;
    JsPromise promise = new JsPromise(this);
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
      } else if (value instanceof JsPromise promise) {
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

  private Object constructWithTarget(Object fn, Object[] args, JsObject target) {
    if (!(fn instanceof Closure c)
        || c.method
        || c.code.async()
        || c.code.generator()
        || c.code.arrow()) throw new GuestException("TypeError", "Expected constructor");
    return callbackBoundary(
        () -> {
          Frame called = Calls.frame(this, fn, args, Frame.DISCARD);
          ObjectOps.prepareConstruction(this, called, args, target == null ? c : target);
          return Trampoline.execute(this, called);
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
    obj.ownPut(name, new Builtin(this, name, length, body));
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
        this,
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
    ctor.ownPut("prototype", proto);
    proto.ownPut("constructor", ctor);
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

  // The template objects of scripts, one for each tagged template site. See ObjectOps.opTEMPLATE.
  Map<Template, JsObject> templateSites;

  public Builtin intrinsicFunction, defaultHasInstance;
  // Set once by the host before any code runs, and inherited by related and shadow realms.
  public boolean forceStrict;

  // The records of the diagnostic mode, or null. Only slow paths read it, so that hot helpers
  // keep their size and a realm without the diagnostic mode does not pay for it.
  public RealmProbe probe;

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
              fn.ownPut("name", "anonymous");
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
    result.ownPut("length", (double) size);
    return result;
  }

  /// An array that takes the values as its elements. The array is not copied.
  public JsObject packed(Object[] values) {
    JsObject result = array(0);
    result.replaceProperties(new ArrayMap(values, values.length));
    return result;
  }

  public JsObject elements(Object[] args) {
    JsObject result = array(args.length);
    for (int i = 0; i < args.length; i++) result.ownPut(Values.integerString(i), args[i]);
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
            && o.storage() instanceof ArrayMap elements
            && o.flags == null
            && o.extensible
            && o.prototype == arrayPrototype
            && arrayPrototype.prototype == objectPrototype
            && objectPrototype.prototype == null
            && !((ArrayMap) arrayPrototype.properties()).indexed()
            && !((ShapedMap) objectPrototype.properties()).indexed()
        ? elements
        : null;
  }

  /** An own element that is plain data, or null if reading it needs the general path. */
  public static Object ownElement(JsObject o, long index) {
    return index < Integer.MAX_VALUE
            && o.getClass() == JsObject.class
            && o.storage() instanceof ArrayMap elements
            && elements.at((int) index) instanceof Object item
            && !(item instanceof PropertyAccessor || item instanceof BindingCell)
        ? item
        : null;
  }

  public void createIndex(JsObject out, long index, Object value) {
    if (out.getClass() == JsObject.class
        && out.storage() instanceof ArrayMap elements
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
    if (out.ownHas(key) ? !out.attributes(key).configurable() : !out.extensible)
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

  // The prototypes of the iterators that IntrinsicIterators makes, made at first use.
  public JsObject stringIteratorPrototype, regexpIteratorPrototype, arrayIteratorPrototype;
  public Object arrayIteratorNext;

  public boolean intrinsicArrayIteration(JsObject source, Object method) {
    return source.array
        && method == arrayValues
        && (arrayIteratorPrototype == null
            || arrayIteratorPrototype.ownGet("next") == arrayIteratorNext);
  }

  public JsObject arrayIterator(Object self, String kind) {
    return IntrinsicIterators.arrayIterator(this, self, kind);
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

  Builtin evalFunction;

  // Scripts that the realm compiles itself, such as a related realm's evalScript.
  public Code scriptCode(String source) {
    return new ScriptCompiler(source, false, !forceStrict).compile();
  }

  Object evaluate(Object source, Frame caller, boolean callerStrict) {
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
          return Trampoline.execute(this, frame);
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
  final long budget, cleanupSteps;
  public int nesting;
  // Those of the nested calls that guest code made through built-ins; the rest are the host's.
  int callbacks;
  boolean retired;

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
    globalObject.ownPut("eval", evalCell);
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
  public ModuleResolver scriptResolver;
  public JsObject shadowPrototype;
  Frame shadowCaller;

  // The realm of a new ShadowRealm. It has the limits of this realm, and it resolves modules as
  // the script that calls the constructor does.
  public RuntimeRealm shadowChild() {
    RuntimeRealm child =
        new RuntimeRealm(budget, cleanupSteps, execution, exact, configuredModules, false);
    child.interrupted = interrupted;
    child.forceStrict = forceStrict;
    child.symbolRegistry = symbolRegistry();
    var site = shadowCaller == null ? null : shadowCaller.env.find("@origin");
    var origin = site == null ? null : (Origin) site.value;
    child.scriptResolver = origin == null ? scriptResolver : origin.graph.resolver();
    child.scriptId = origin == null ? scriptId : origin.id;
    return child;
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

  Object callRelated(JsObject fn, Object receiver, Object[] args, boolean construct) {
    return callRelated(fn, receiver, args, construct ? fn : null);
  }

  Object callRelated(JsObject fn, Object receiver, Object[] args, JsObject newTarget) {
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
    Steps.inheritSteps(target, this);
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
      Steps.inheritSteps(this, target);
      target.nesting = suspended;
      target.callbacks = suspendedCallbacks;
    }
  }

  public Builtin sourceConstructor;
  public JsObject moduleSourcePrototype;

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
      proto.ownPut("constructor", sourceConstructor);
      proto.setAttributes("constructor", PropertyAttributes.METHOD);
      proto.ownPut(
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
      sourceConstructor.ownPut("prototype", proto);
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
    globalObject.ownPut(name, globals.cells.get(name));
  }

  void begin() {
    check();
    if (nesting == 0) Steps.start(this);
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
  void enterCallback() {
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

  void leaveCallback() {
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
    // the JVM can exhaust its stack in an initializer and break the class for all realms.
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

  HostAbort propagateAbort(HostAbort signal) {
    if (nesting == 1) retire();
    return Steps.unwindAbort(this, signal);
  }

  void retire() {
    retired = true;
    jobs.clear();
    jobQueue.unhandled = null;
  }

  public void cancel() {
    retire();
    throw new GuestException("Cancelled", "Execution limit exceeded");
  }

  public static final BindingCell AMBIGUOUS = new BindingCell(true, EMPTY);

  // One and two arguments go without a varargs array.
  // Numbers go to the typed entry. Everything else is in callOne and callTwo, so that what the
  // JIT inlines into the host's loop stays small.
  public Object call(Object fn, Object x) {
    OptimizedCode code = Tiers.hostTarget(this, fn);
    HostNumbers numbers;
    if (code != null && x instanceof Double left && (numbers = code.hostNumbers(1)) != null)
      return Handover.boxed(this, Tiers.hostTyped(this, numbers, (Closure) fn, left, 0));
    return Tiers.callOne(this, code, fn, x);
  }

  public Object call(Object fn, Object x, Object y) {
    OptimizedCode code = Tiers.hostTarget(this, fn);
    HostNumbers numbers;
    if (code != null
        && x instanceof Double left
        && y instanceof Double right
        && (numbers = code.hostNumbers(2)) != null)
      return Handover.boxed(this, Tiers.hostTyped(this, numbers, (Closure) fn, left, right));
    return Tiers.callTwo(this, code, fn, x, y);
  }

  /// The compiled code of a body for the step counting level of this realm.
  ///
  /// @param code the body
  /// @return the code that a call of the body in this realm runs
  public CompiledBody methods(Code code) {
    return CompiledBody.of(code).level(exact);
  }

  public Object call(Object function, Object... args) {
    return boundary(
        () -> {
          if (localClosure(function) instanceof Closure c) {
            OptimizedCode code =
                args.length <= TierPolicy.MAX_HOST_ARITY ? Tiers.hostTarget(this, c) : null;
            if (code == null
                && args.length <= TierPolicy.MAX_HOST_ARITY
                && execution == ExecutionMode.EAGER) code = Tiers.eagerTarget(this, c, args, 0);
            if (code != null)
              return Tiers.enterHost(
                  this,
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
            if (function instanceof HostFunction host)
              return Calls.invokeHost(this, host, converted);
            return invokeCallback(function, UNDEFINED, converted);
          }
          return Trampoline.start(this, Calls.frame(this, function, args, Frame.HOST_CALL));
        });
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

  // The value of a built-in in tail position. See Handover.hosted.
  Object hosted;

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

  // The value that waits for the caller of a typed entry. See Handover.pass.
  Object passed;

  // The frame a frameless callee left for the trampoline, until its caller adopts it.
  Frame handed;

  // The registers that a jump back takes to an earlier method of a frameless entry, and the pc
  // of its target. See Handover.carry.
  Object[] carriedObjects = new Object[0];
  double[] carriedNumbers = new double[0];
  int carriedTarget;

  // The object, function and depth of the construction that runs without a frame, or a null
  // object. A frame that the call builds is a construction of the object. See Construction.
  Object constructed;
  Closure constructedTarget;
  int constructedDepth;
  // The constructions that the current one interrupted: object and function in pairs, and the
  // depths.
  Object[] savedConstructions = NO_CONSTRUCTIONS;
  int[] savedDepths = new int[0];
  int constructions;
  private static final Object[] NO_CONSTRUCTIONS = new Object[0];

  /** A function of this realm that can be called without new, or null. */
  public Closure localClosure(Object fn) {
    return fn instanceof Closure c && c.owner == this && !c.classConstructor ? c : null;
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

  // The caller's pc for a frameless entry from the host, which has no caller.
  public static final int HOST_PC = -2;

  // The receiver as opTHIS gives it, unless that would box a primitive: the box must be the
  // same object for the whole call. The global object for a missing one is always the same.
  public Object framelessThis(Activation f, Object receiver, boolean boxes, int pc) {
    receiver = framelessThisCoarse(receiver, boxes);
    return receiver != DECLINED && Steps.payAt(this, f, pc) ? receiver : DECLINED;
  }

  // framelessThis at the coarse level, which takes no step for the receiver.
  public Object framelessThisCoarse(Object receiver, boolean boxes) {
    if (receiver instanceof DerivedThis || receiver == EMPTY) return DECLINED;
    return CallEntry.stableThis(this, boxes, receiver);
  }

  // The arguments object of a frameless call, as a call with a frame makes it. The values come
  // from guest code, so they need no import.
  public Object framelessArguments(Closure callee, Object[] args) {
    return ArgumentsObject.create(this, callee, args, false, null, 0, null);
  }

  /// Tells if a call of this function is apply of this realm, so that a frameless call can give
  /// apply its own arguments in place of an arguments object.
  ///
  /// @param fn the callee
  /// @return true for Function.prototype.apply of this realm
  public boolean appliesThrough(Object fn) {
    return CallGuards.callsThrough(Builtin.APPLY, fn, this, null, 0, 0, 0);
  }

  public Instruction next(Frame f) {
    Steps.instructionStep(this);
    return f.code.instructions().get(f.pc++);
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

  // Bumped whenever an environment that code may already have searched gains or loses a
  // binding. See Scopes.
  long bindingEpoch;

  // The super calls of class constructors that run now, to stop deep recursion. See ObjectOps.
  int superDepth;

  public Object primitiveRead(Object property, Object receiver) {
    if (property instanceof PropertyAccessor ac)
      return ac.read() == null ? UNDEFINED : invokeCallback(ac.read(), receiver);
    return property;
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
      if (p == null || PropertySites.shapeOf(p) != shape) return false;
      if (p.storage() instanceof ArrayMap elements && elements.indexed()) return false;
      p = p.prototype;
    }
    return p == null;
  }

  // The shapes of a chain whose ordinary objects have no index key and only string keys with
  // attributes that are not enumerable, or null.
  private static Shape[] quietShapes(JsObject first) {
    List<Shape> shapes = new ArrayList<>();
    for (JsObject p = first; p != null; p = p.prototype) {
      if (p.getClass() != JsObject.class || !(PropertySites.shapeOf(p) instanceof Shape shape))
        return null;
      if (p.storage() instanceof ArrayMap elements && elements.indexed()) return null;
      for (String key : shape.keys())
        if (p.flags == null
            || !(p.flags.get(key) instanceof PropertyAttributes a)
            || a.enumerable()) return null;
      shapes.add(shape);
    }
    return shapes.toArray(Shape[]::new);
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

  public List<JsFrame> errorStack(Object value) {
    return value instanceof ErrorValue error ? error.frames : List.of();
  }
}
