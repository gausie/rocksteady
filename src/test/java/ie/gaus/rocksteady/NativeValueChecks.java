package ie.gaus.rocksteady;

import static ie.gaus.rocksteady.Checks.eq;
import static ie.gaus.rocksteady.Checks.fails;

import ie.gaus.rocksteady.nativeapi.NativeContext;
import ie.gaus.rocksteady.nativeapi.NativeModule;
import ie.gaus.rocksteady.nativeapi.NativeType;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Exercise only the public embedding API, including callbacks into the same realm. */
final class NativeValueChecks {
  static void run() {
    copyToGuest();
    var realm = new Realm();
    var ctx = realm.nativeContext();
    var count = new AtomicInteger();
    var initial = new AtomicInteger(42);
    var type =
        NativeType.<AtomicInteger>builder("Counter")
            .sealed()
            .staticProperty("defaultValue", (c, t) -> c.wrap(t, initial))
            .property("count", (v, c, a) -> v.get())
            .method("toJSON", (v, c, a) -> v.get() + a.size())
            .staticFunction("countArgs", (c, a) -> a.size())
            .build();
    var module =
        NativeModule.builder()
            .type(type)
            .value(
                "classes",
                c -> {
                  if (count.get() == 0) eq(ctx, c);
                  count.incrementAndGet();
                  return c.array(List.of(c.constructor(type)));
                })
            .function(
                "record",
                (c, a) -> {
                  var copy = a.toArray();
                  copy[0] = null;
                  return c.object(Map.of("__proto__", a.get(0), "item", a.get(1)));
                })
            .function("visit", 2, (c, a) -> c.call(a.get(0), a.get(1)))
            .function(
                "reject",
                (c, a) -> {
                  throw c.error("visible message");
                })
            .build();
    realm.nativeGlobals(module).nativeGlobal("api", module);
    eq(1, count.get());
    eq(
        true,
        realm
            .runModule(
                "main",
                ModuleResolver.builder()
                    .nativeModule("host", module)
                    .resolver(
                        id ->
                            """
        import * as host from 'host';
        const obj = record(33, Counter.defaultValue);
        export const ok = host.record === record && host.Counter === Counter &&
          classes[0] === Counter && classes === api.classes &&
          obj.item === host.Counter.defaultValue && obj.item.count === 42 &&
          obj.__proto__ === 33 && Object.getPrototypeOf(obj) === Object.prototype;
        """)
                    .build())
            .get("ok"));
    eq("visible message", realm.run(Engine.compile("try {reject()} catch(e) {e.message}")));
    eq(
        true,
        realm.run(
            Engine.compile(
                """
        visit(new Proxy(v => visit(x => x, v), {}), Counter.defaultValue)
            === Counter.defaultValue;
        """)));
    eq(
        true,
        realm.run(
            Engine.compile(
                """
        try {visit(v => {throw v;}, Counter.defaultValue)} catch(e) {e === Counter.defaultValue}
        """)));
    fails("TypeError", () -> realm.run(Engine.compile("classes = null")));
    fails("TypeError", () -> realm.run(Engine.compileStrict("Counter.defaultValue = 1")));
    fails("TypeError", () -> realm.run(Engine.compileStrict("Counter.defaultValue.extra = 1")));
    eq(
        true,
        realm.run(
            Engine.compile(
                "let v = Counter.defaultValue; Counter.defaultValue = 1; v.extra = 1;"
                    + " Counter.defaultValue === v && !('extra' in v)")));
    eq(true, realm.run(Engine.compile("Object.isSealed(Counter.defaultValue)")));
    var body = ctx.wrap(type, initial);
    realm.function("twice", (c, args) -> 2 * args.getDouble(0));
    realm.numericFunction("half", x -> x / 2);
    realm.nativeGlobal(
        "ops", NativeModule.builder().function("more", (c, args) -> 1 + args.getDouble(0)).build());
    Object twice = realm.run(Engine.compile("twice"));
    eq(true, ctx.isCallable(twice));
    eq(
        "twice,0,true,half,1,true,42",
        realm.run(
            Engine.compile(
                """
                [twice.name, twice.length, twice instanceof Function,
                 half.name, half.length, half instanceof Function, half.call(null, '84')].join()
                """)));
    eq(42d, realm.run(Engine.compile("visit(twice, 21)")));
    eq(42d, realm.run(Engine.compile("visit(half, 84)")));
    eq(42d, realm.run(Engine.compile("visit(ops.more, 41)")));
    eq("bad", realm.run(Engine.compile("visit(TypeError, 'bad').message")));
    eq(42d, ctx.call(twice, 21));
    fails("TypeError", () -> new Realm().call(twice, 21));
    ie.gaus.rocksteady.internal.runtime.HostFunction hidden = args -> 100d;
    fails("TypeError", () -> ctx.call(hidden));
    try {
      ctx.array(List.of(hidden));
      throw new AssertionError("Unexpected implicit callback export");
    } catch (IllegalArgumentException expected) {
    }
    eq(body, ctx.get(ctx.constructor(type), "defaultValue"));
    eq(true, ctx.isInstance(type, body));
    eq(initial, ctx.unwrap(type, body));
    eq(
        true,
        realm.run(
            Engine.compile(
                """
        Counter.countArgs.length === 0 && Counter.countArgs() === 0 &&
          Counter.countArgs(1,2,3) === 3 && Counter.defaultValue.toJSON() === 42 &&
          Counter.defaultValue.toJSON(1,2) === 44 &&
          JSON.stringify([Counter.defaultValue]) === '[43]';
        """)));
    fails("TypeError", () -> realm.run(Engine.compile("Counter.prototype.toJSON.call({})")));
    var secondType = NativeType.<AtomicInteger>builder("Another").build();
    var accepted = Set.of(type, secondType);
    var another = NativeType.<AtomicInteger>builder("Counter").build();
    eq(initial, ctx.unwrapOrNull(accepted, body));
    eq(initial, ctx.unwrapOrNull(accepted, ctx.wrap(secondType, initial)));
    eq(null, ctx.unwrapOrNull(accepted, ctx.wrap(another, initial)));
    eq(
        null,
        ctx.unwrapOrNull(accepted, realm.run(Engine.compile("Object.create(Counter.prototype)"))));
    eq(null, ctx.unwrapOrNull(accepted, null));
    var equalByComparator = new TreeSet<NativeType<AtomicInteger>>((a, b) -> 0);
    equalByComparator.add(another);
    eq(null, ctx.unwrapOrNull(equalByComparator, body));
    NativeType.Method<Object> fn = (v, c, a) -> 0;
    for (Runnable invalid :
        List.<Runnable>of(
            () -> NativeType.builder("Test").method("f", fn).method("f", 0, fn),
            () -> NativeType.builder("Test").method("f", 1, fn).method("f", fn),
            () -> NativeType.builder("Test").method("f", fn).property("f", fn),
            () -> NativeType.builder("Test").method("constructor", fn),
            () ->
                NativeType.builder("Test")
                    .staticFunction("f", (c, a) -> 0)
                    .staticFunction("f", 0, (c, a) -> 1))) {
      try {
        invalid.run();
        throw new AssertionError("Accepted incompatible overloads");
      } catch (IllegalArgumentException expected) {
      }
    }
    eq(false, ctx.isInstance(another, body));
    fails("TypeError", () -> ctx.unwrap(another, body));
    var guest =
        realm.run(
            Engine.compile(
                """
        var hits=0;
        const x = Object.create({ inherited: 2 });
        Object.defineProperty(x,'hidden',{value: 1});
        Object.defineProperty(x,'visible',{get() { ++hits; return this; },enumerable:true});
        x[Symbol()] = 0;
        x[3] = null;
        x;
        """));
    eq(true, ctx.isObject(guest));
    eq(false, ctx.isObject(null));
    var fields = ctx.properties(guest);
    eq(List.of("3", "visible"), List.copyOf(fields.keySet()));
    eq(guest, fields.get("visible"));
    eq(1d, realm.run(Engine.compile("hits")));
    eq(2d, ctx.get(guest, "inherited"));
    eq(Engine.UNDEFINED, ctx.get(guest, "missing"));
    eq(true, ctx.isCallable(ctx.get(guest, "toString")));
    eq(false, ctx.isCallable(guest));
    var array = ctx.array(Arrays.asList(guest, 42, null, Engine.UNDEFINED));
    eq(Arrays.asList(guest, 42d, null, Engine.UNDEFINED), ctx.elements(array));
    eq("a,b", ctx.string(ctx.array(List.of("a", "b"))));
    var proxy = realm.run(Engine.compile("new Proxy([,2],{get(t,k){return k==='1'?3:t[k]}})"));
    eq(true, ctx.isArray(proxy));
    eq(List.of(Engine.UNDEFINED, 3d), ctx.elements(proxy));
    var thrown = realm.run(Engine.compile("({ get x(){ throw new RangeError('bad'); } })"));
    fails("RangeError", () -> ctx.properties(thrown));
    fails("TypeError", () -> ctx.elements(guest));
    try {
      realm.nativeGlobals(
          NativeModule.builder().constant("other", 3).constant("Object", 5).build());
      throw new AssertionError("Expected a global name collision");
    } catch (IllegalArgumentException expected) {
      eq("undefined", realm.run(Engine.compile("typeof other")));
    }
    var other = new Realm().nativeGlobals(module).nativeContext();
    eq(2, count.get());
    eq(false, other.isInstance(type, body));
    eq(null, other.unwrapOrNull(accepted, body));
    fails("TypeError", () -> other.unwrap(type, body));
    for (Runnable action :
        List.<Runnable>of(
            () -> other.array(List.of(guest)),
            () -> other.get(guest, "hidden"),
            () -> other.object(Map.of("o", array)),
            () -> ctx.object(Map.of("x", new Object())))) {
      try {
        action.run();
        throw new AssertionError("Expected rejection of a foreign value");
      } catch (IllegalArgumentException expected) {
      }
    }
    try {
      CompletableFuture.runAsync(() -> ctx.elements(array)).join();
      throw new AssertionError("Expected wrong thread");
    } catch (CompletionException e) {
      if (!(e.getCause() instanceof IllegalStateException)) throw e;
    }
    var key = new NativeContext.Key<AtomicInteger>();
    var shared =
        NativeModule.builder().function("bump", (c, a) -> c.get(key).incrementAndGet()).build();
    var second = new Realm();
    ctx.bind(key, new AtomicInteger());
    second.nativeContext().bind(key, new AtomicInteger(10));
    realm.nativeGlobals(shared);
    second.nativeGlobals(shared);
    var bump = Engine.compile("bump()");
    eq(1d, realm.run(bump));
    eq(11d, second.run(bump));
    eq(2d, realm.run(bump));
    for (Runnable action :
        List.<Runnable>of(() -> ctx.bind(key, new AtomicInteger()), () -> other.get(key))) {
      try {
        action.run();
        throw new AssertionError("Expected binding failure");
      } catch (IllegalStateException expected) {
      }
    }
    try {
      CompletableFuture.runAsync(() -> ctx.get(key)).join();
      throw new AssertionError("Expected wrong thread");
    } catch (CompletionException e) {
      if (!(e.getCause() instanceof IllegalStateException)) throw e;
    }
    var small = Realm.builder().budget(100).build();
    int[] reads = {0};
    small.function("read", (context, args) -> ++reads[0]);
    var sparse =
        small.run(
            Engine.compile(
                """
        const huge = new Array(900000000);
        Object.defineProperty(huge, "0", {get: () => read()});
        huge;
        """));
    fails("Cancelled", () -> small.nativeContext().elements(sparse));
    eq(0, reads[0]);

    // A host stop can arrive while copying a plain array with no guest accessors.
    var polls = new AtomicInteger();
    var stopping = Realm.builder().interruptWhen(() -> polls.incrementAndGet() == 2).build();
    Object large = stopping.nativeContext().array(Collections.nCopies(20000, 1));
    try {
      stopping.nativeContext().elements(large);
      throw new AssertionError("Missed interrupt while copying an array");
    } catch (JsException e) {
      eq("Aborted", e.kind().jsName());
    }
    eq(2, polls.get());
    fails("Cancelled", () -> stopping.runCommand("0", "retired"));
  }

  private static void copyToGuest() {
    var realm = new Realm();
    var context = realm.nativeContext();
    var shared = new LinkedHashMap<String, Object>();
    Object handle = context.object(Map.of("id", 42));
    shared.put("child", handle);
    shared.put("__proto__", "data");
    var rows = Arrays.asList(shared, shared, null, Engine.UNDEFINED);
    shared.put("rows", rows);
    Object copied = context.copyToGuest(rows);
    shared.clear();
    eq(
        true,
        realm.call(
            realm.run(
                Engine.compile(
                    """
        (rows, child) => Array.isArray(rows) && rows[0] === rows[1] &&
          rows[0].child === child && rows[0].rows === rows &&
          rows[2] === null && rows[3] === undefined &&
          rows[0].__proto__ === "data" && Object.getPrototypeOf(rows[0]) === Object.prototype
        """)),
            copied,
            handle));
    var record = Map.of("number", 1);
    Object first = context.copyToGuest(record);
    eq(false, first == context.copyToGuest(record));
    var foreign = new Realm().nativeContext().array(List.of());
    for (Object invalid : List.of(Map.of(1, true), List.of(foreign), new Object())) {
      try {
        context.copyToGuest(Map.of("nested", List.of(invalid)));
        throw new AssertionError("Unexpected host value");
      } catch (IllegalArgumentException expected) {
      }
    }
    Object deep = 42;
    for (int i = 0; i < 5000; ++i) deep = List.of(deep);
    var unwrap = realm.run(Engine.compile("x => { while(Array.isArray(x)) x=x[0]; return x; }"));
    eq(42d, realm.call(unwrap, context.copyToGuest(deep)));
    var polls = new AtomicInteger();
    var stopping = Realm.builder().interruptWhen(() -> polls.incrementAndGet() == 2).build();
    try {
      stopping.nativeContext().copyToGuest(Collections.nCopies(20000, 1));
      throw new AssertionError("Missed interrupt while copying host data");
    } catch (JsException e) {
      eq("Aborted", e.kind().jsName());
    }
    eq(2, polls.get());
    fails("Cancelled", () -> stopping.runCommand("1", "retired"));
  }
}
