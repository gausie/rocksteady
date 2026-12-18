package rocksteady;

import static rocksteady.Checks.eq;
import static rocksteady.Checks.fails;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import rocksteady.nativeapi.NativeContext;
import rocksteady.nativeapi.NativeModule;
import rocksteady.nativeapi.NativeType;

/** Exercise only the public embedding API, including callbacks into the same realm. */
final class NativeValueChecks {
  static void run() {
    var realm = new Realm();
    var ctx = realm.nativeContext();
    var count = new AtomicInteger();
    var initial = new AtomicInteger(42);
    var type =
        NativeType.<AtomicInteger>builder("Counter")
            .sealed()
            .staticProperty("defaultValue", (c, t) -> c.wrap(t, initial))
            .property("count", (v, c, a) -> v.get())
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
            .function(
                "reject",
                (c, a) -> {
                  throw c.error("visible message");
                })
            .build();
    realm.nativeModule("host", module).nativeGlobals(module).nativeGlobal("api", module);
    eq(1, count.get());
    eq(
        true,
        realm
            .runModule(
                "main",
                id ->
                    """
        import * as host from 'host';
        const obj = record(33, Counter.defaultValue);
        export const ok = host.record === record && host.Counter === Counter &&
          classes[0] === Counter && classes === api.classes &&
          obj.item === host.Counter.defaultValue && obj.item.count === 42 &&
          obj.__proto__ === 33 && Object.getPrototypeOf(obj) === Object.prototype;
        """)
            .get("ok"));
    eq("visible message", realm.run(Engine.compile("try {reject()} catch(e) {e.message}")));
    fails("TypeError", () -> realm.run(Engine.compile("classes = null")));
    fails("TypeError", () -> realm.run(Engine.compile("Counter.defaultValue = 1")));
    fails("TypeError", () -> realm.run(Engine.compile("Counter.defaultValue.extra = 1")));
    eq(true, realm.run(Engine.compile("Object.isSealed(Counter.defaultValue)")));
    var body = ctx.wrap(type, initial);
    eq(body, ctx.get(ctx.constructor(type), "defaultValue"));
    eq(true, ctx.isInstance(type, body));
    eq(initial, ctx.unwrap(type, body));
    var another = NativeType.<AtomicInteger>builder("Counter").build();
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
    var small = new Realm(100);
    int[] reads = {0};
    small.export("read", args -> ++reads[0]);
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
    var stopping = Engine.realm().interruptWhen(() -> polls.incrementAndGet() == 2).build();
    Object large = stopping.nativeContext().array(Collections.nCopies(20000, 1));
    try {
      stopping.nativeContext().elements(large);
      throw new AssertionError("Missed interrupt while copying an array");
    } catch (JsException e) {
      eq("Aborted", e.kind);
    }
    eq(2, polls.get());
    fails("Cancelled", () -> stopping.evaluate("0", "retired"));
  }
}
