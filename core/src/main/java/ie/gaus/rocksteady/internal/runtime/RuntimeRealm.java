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
import ie.gaus.rocksteady.internal.ir.ClassBody;
import ie.gaus.rocksteady.internal.ir.Instructions.Code;
import ie.gaus.rocksteady.internal.ir.Instructions.Handler;
import ie.gaus.rocksteady.internal.ir.Instructions.Instruction;
import ie.gaus.rocksteady.internal.ir.Instructions.Op;
import ie.gaus.rocksteady.internal.ir.NamedFunction;
import ie.gaus.rocksteady.internal.ir.PrivateName;
import ie.gaus.rocksteady.internal.ir.Template;
import ie.gaus.rocksteady.internal.modules.DynamicImport;
import ie.gaus.rocksteady.internal.modules.ModuleNamespace;
import ie.gaus.rocksteady.internal.modules.ModuleSourceObject;
import ie.gaus.rocksteady.internal.modules.Origin;
import ie.gaus.rocksteady.internal.objects.ArgumentsObject;
import ie.gaus.rocksteady.internal.objects.ArrayMap;
import ie.gaus.rocksteady.internal.objects.CachePolicy;
import ie.gaus.rocksteady.internal.objects.ElementSites;
import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.objects.ObjectLiterals.Elements;
import ie.gaus.rocksteady.internal.objects.ObjectLiterals.Layout;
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
    counters.put("baselineCalls", baselineCalls);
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
  // coarse steps look for a stop only when a slice runs out, so their fast path is a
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
          prepareConstruction(called, args, target == null ? c : target);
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

  // The prototypes of the iterators that IntrinsicIterators makes, made at first use.
  public JsObject stringIteratorPrototype, regexpIteratorPrototype, arrayIteratorPrototype;
  public Object arrayIteratorNext;

  public boolean intrinsicArrayIteration(JsObject source, Object method) {
    return source.array
        && method == arrayValues
        && (arrayIteratorPrototype == null
            || arrayIteratorPrototype.properties.get("next") == arrayIteratorNext);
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
    Scopes.bindingsChanged(this);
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
  public ModuleResolver scriptResolver;
  public JsObject shadowPrototype;
  private Frame shadowCaller;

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
    Scopes.bindingsChanged(this);
    globalObject.properties.put(name, globals.cells.get(name));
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

  public void opHOIST(Frame f) {
    BlockFunctionVars.copy(this, f, (String) next(f).data());
  }

  public static final BindingCell AMBIGUOUS = new BindingCell(true, EMPTY);

  public void opIMPORT(Frame f) {
    var i = next(f);
    BindingCell cell = f.env.find("@origin");
    DynamicImport.evaluate(this, f.regs, i, cell == null ? null : (Origin) cell.value);
  }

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
    receiver = Construction.receiver(receiver);
    if (receiver instanceof DerivedThis || receiver == EMPTY) return DECLINED;
    return CallEntry.stableThis(this, boxes, receiver);
  }

  // Instructions that take nothing from a frame but their operands and their position.
  private Instruction step(Activation f, int pc) {
    f.pc = pc;
    if (exact) Steps.payStep(this, f);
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

  public Instruction next(Frame f) {
    Steps.instructionStep(this);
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

  public void opITER(Frame f) {
    var i = next(f);
    f.regs[i.dest()] = new Cursor(this, f.regs[i.left()], i.right() != 0);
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
        JsPromise input = resolved(it.input), completion = new JsPromise(this);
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
      JsPromise value, wrapped = new JsPromise(this);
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

  record Spread(List<Object> values) {}

  public void opSPREAD(Frame f) {
    var i = next(f);
    var it = new Cursor(this, f.regs[i.left()], false);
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
        Cursor it = new Cursor(this, value, false);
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
    Trampoline.unwind(this, f, EMPTY, null);
  }

  public void opRESUME(Frame f) {
    next(f);

    var t = f.active;
    f.active = t.parent;
    f.result = t.completion;
    f.env = t.outer;
    if (t.pendingError != null) throw t.pendingError;
    if (t.pendingJump != null) exitLoop(f, t.pendingJump, t.remainingHandlers);
    else if (t.pendingReturn != EMPTY) Trampoline.unwind(this, f, t.pendingReturn, null);
  }

  public void opENTER(Frame f) {
    Instruction i = next(f);
    if (i.left() < 0) {
      f.env = new Environment(f.env, new WithScope(this, box(f.regs[i.right()])));
    } else Scopes.enter(this, f, i);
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
      Steps.jumpStep(this, f, (Integer) data);
      f.pc = (Integer) data;
    }
  }

  public void opPRESENT(Frame f) {
    var i = next(f);
    var a = i.left();
    var data = i.data();
    var r = f.regs;

    if (r[a] != null && r[a] != UNDEFINED) {
      Steps.jumpStep(this, f, (Integer) data);
      f.pc = (Integer) data;
    }
  }

  public void opTRUE(Frame f) {
    var i = next(f);
    var a = i.left();
    var data = i.data();
    var r = f.regs;

    if (truth(r[a])) {
      Steps.jumpStep(this, f, (Integer) data);
      f.pc = (Integer) data;
    }
  }

  public void opGET(Frame f) {
    Scopes.get(this, f);
  }

  // Bumped whenever an environment that code may already have searched gains or loses a
  // binding. See Scopes.
  long bindingEpoch;

  public void opRESOLVE(Frame f) {
    Scopes.resolve(this, f);
  }

  public void opGET_RESOLVED(Frame f) {
    Scopes.getResolved(this, f);
  }

  public void opSET(Frame f) {
    Scopes.set(this, f);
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

  void prepareConstruction(Frame f, Object[] args, JsObject target) {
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
        Frame call = Calls.frame(this, c, args, Frame.DISCARD);
        prepareConstruction(call, args, target);
        value = Trampoline.execute(this, call);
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
      Frame setter = Calls.frame(this, acc.write(), new Object[] {r[b]}, Frame.DISCARD);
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
    // A number stays a number, so the read and the write that follow use the elements. Its
    // conversion to a key has no effects, so they can do it.
    Object key = f.regs[i.left()];
    f.regs[i.dest()] = key instanceof Double ? key : propertyKey(key);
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
        if (value == LegacyFunctionReflection.PARTIAL) Handover.rerun(this, f);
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
          Frame getter = Calls.frame(this, acc.read(), new Object[0], d);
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
      Calls.invoke(this, f);
      return;
    }
    // An exported function can construct a ShadowRealm long after linking.
    // Its resolver and canonical importer still come from that function's module.
    Frame previous = shadowCaller;
    shadowCaller = f;
    try {
      Calls.invoke(this, f);
    } finally {
      shadowCaller = previous;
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

    Trampoline.unwind(this, f, r[a], null);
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
    Steps.jumpStep(this, f, (Integer) jump.data());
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
      if (p == null || PropertySites.shapeOf(p) != shape) return false;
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
      if (p.getClass() != JsObject.class || !(PropertySites.shapeOf(p) instanceof Shape shape))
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
        Steps.jumpStep(this, f, (int) i.data());
        f.pc = (int) i.data();
      }
    } else {
      Iterator<?> keys = (Iterator<?>) source;
      if (keys.hasNext()) f.regs[i.dest()] = keys.next();
      else {
        Steps.jumpStep(this, f, (int) i.data());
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
      r[d] = Scopes.delete(this, f.env, (String) data);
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
      Scopes.bindingsChanged(this);
    }
    target.remove(key);
    return true;
  }

  public void opJUMP(Frame f) {
    var i = next(f);
    var data = i.data();
    Steps.jumpStep(this, f, (Integer) data);
    f.pc = (Integer) data;
  }

  public void opFALSE(Frame f) {
    var i = next(f);
    var a = i.left();
    var data = i.data();
    var r = f.regs;

    if (!truth(r[a])) {
      Steps.jumpStep(this, f, (Integer) data);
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
