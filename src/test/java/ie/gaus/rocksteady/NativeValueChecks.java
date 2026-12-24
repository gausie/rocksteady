package ie.gaus.rocksteady;

import static ie.gaus.rocksteady.Checks.fails;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ie.gaus.rocksteady.nativeapi.NativeContext;
import ie.gaus.rocksteady.nativeapi.NativeModule;
import ie.gaus.rocksteady.nativeapi.NativeType;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** Exercise only the public embedding API, including callbacks into the same realm. */
final class NativeValueChecks {
  @Test
  void embeddingApi() {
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
                  if (count.get() == 0) assertThat(c).isEqualTo(ctx);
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
    assertThat(count.get()).isEqualTo(1);
    assertThat(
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
                .get("ok"))
        .isEqualTo(true);
    assertThat(realm.run(Engine.compile("try {reject()} catch(e) {e.message}")))
        .isEqualTo("visible message");
    assertThat(
            realm.run(
                Engine.compile(
                    """
        visit(new Proxy(v => visit(x => x, v), {}), Counter.defaultValue)
            === Counter.defaultValue;
        """)))
        .isEqualTo(true);
    assertThat(
            realm.run(
                Engine.compile(
                    """
        try {visit(v => {throw v;}, Counter.defaultValue)} catch(e) {e === Counter.defaultValue}
        """)))
        .isEqualTo(true);
    fails("TypeError", () -> realm.run(Engine.compile("classes = null")));
    fails("TypeError", () -> realm.run(Engine.compileStrict("Counter.defaultValue = 1")));
    fails("TypeError", () -> realm.run(Engine.compileStrict("Counter.defaultValue.extra = 1")));
    assertThat(
            realm.run(
                Engine.compile(
                    "let v = Counter.defaultValue; Counter.defaultValue = 1; v.extra = 1;"
                        + " Counter.defaultValue === v && !('extra' in v)")))
        .isEqualTo(true);
    assertThat(realm.run(Engine.compile("Object.isSealed(Counter.defaultValue)"))).isEqualTo(true);
    var body = ctx.wrap(type, initial);
    realm.function("twice", (c, args) -> 2 * args.getDouble(0));
    realm.numericFunction("half", x -> x / 2);
    realm.nativeGlobal(
        "ops", NativeModule.builder().function("more", (c, args) -> 1 + args.getDouble(0)).build());
    Object twice = realm.run(Engine.compile("twice"));
    assertThat(ctx.isCallable(twice)).isTrue();
    assertThat(
            realm.run(
                Engine.compile(
                    """
                [twice.name, twice.length, twice instanceof Function,
                 half.name, half.length, half instanceof Function, half.call(null, '84')].join()
                """)))
        .isEqualTo("twice,0,true,half,1,true,42");
    assertThat(realm.run(Engine.compile("visit(twice, 21)"))).isEqualTo(42d);
    assertThat(realm.run(Engine.compile("visit(half, 84)"))).isEqualTo(42d);
    assertThat(realm.run(Engine.compile("visit(ops.more, 41)"))).isEqualTo(42d);
    assertThat(realm.run(Engine.compile("visit(TypeError, 'bad').message"))).isEqualTo("bad");
    assertThat(ctx.call(twice, 21)).isEqualTo(42d);
    fails("TypeError", () -> new Realm().call(twice, 21));
    ie.gaus.rocksteady.internal.runtime.HostFunction hidden = args -> 100d;
    fails("TypeError", () -> ctx.call(hidden));
    assertThatThrownBy(() -> ctx.array(List.of(hidden)))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(ctx.get(ctx.constructor(type), "defaultValue")).isEqualTo(body);
    assertThat(ctx.isInstance(type, body)).isTrue();
    assertThat(ctx.unwrap(type, body)).isEqualTo(initial);
    assertThat(
            realm.run(
                Engine.compile(
                    """
        Counter.countArgs.length === 0 && Counter.countArgs() === 0 &&
          Counter.countArgs(1,2,3) === 3 && Counter.defaultValue.toJSON() === 42 &&
          Counter.defaultValue.toJSON(1,2) === 44 &&
          JSON.stringify([Counter.defaultValue]) === '[43]';
        """)))
        .isEqualTo(true);
    fails("TypeError", () -> realm.run(Engine.compile("Counter.prototype.toJSON.call({})")));
    var secondType = NativeType.<AtomicInteger>builder("Another").build();
    var accepted = Set.of(type, secondType);
    var another = NativeType.<AtomicInteger>builder("Counter").build();
    assertThat(ctx.unwrapOrNull(accepted, body)).isEqualTo(initial);
    assertThat(ctx.unwrapOrNull(accepted, ctx.wrap(secondType, initial))).isEqualTo(initial);
    assertThat(ctx.unwrapOrNull(accepted, ctx.wrap(another, initial))).isNull();
    assertThat(
            ctx.unwrapOrNull(
                accepted, realm.run(Engine.compile("Object.create(Counter.prototype)"))))
        .isNull();
    assertThat(ctx.unwrapOrNull(accepted, null)).isNull();
    var equalByComparator = new TreeSet<NativeType<AtomicInteger>>((a, b) -> 0);
    equalByComparator.add(another);
    assertThat(ctx.unwrapOrNull(equalByComparator, body)).isNull();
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
      assertThatThrownBy(() -> invalid.run()).isInstanceOf(IllegalArgumentException.class);
    }
    assertThat(ctx.isInstance(another, body)).isFalse();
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
    assertThat(ctx.isObject(guest)).isTrue();
    assertThat(ctx.isObject(null)).isFalse();
    var fields = ctx.properties(guest);
    assertThat(List.copyOf(fields.keySet())).isEqualTo(List.of("3", "visible"));
    assertThat(fields.get("visible")).isEqualTo(guest);
    assertThat(realm.run(Engine.compile("hits"))).isEqualTo(1d);
    assertThat(ctx.get(guest, "inherited")).isEqualTo(2d);
    assertThat(ctx.get(guest, "missing")).isEqualTo(Engine.UNDEFINED);
    assertThat(ctx.isCallable(ctx.get(guest, "toString"))).isTrue();
    assertThat(ctx.isCallable(guest)).isFalse();
    var array = ctx.array(Arrays.asList(guest, 42, null, Engine.UNDEFINED));
    assertThat(ctx.elements(array)).isEqualTo(Arrays.asList(guest, 42d, null, Engine.UNDEFINED));
    assertThat(ctx.string(ctx.array(List.of("a", "b")))).isEqualTo("a,b");
    var proxy = realm.run(Engine.compile("new Proxy([,2],{get(t,k){return k==='1'?3:t[k]}})"));
    assertThat(ctx.isArray(proxy)).isTrue();
    assertThat(ctx.elements(proxy)).isEqualTo(List.of(Engine.UNDEFINED, 3d));
    var thrown = realm.run(Engine.compile("({ get x(){ throw new RangeError('bad'); } })"));
    fails("RangeError", () -> ctx.properties(thrown));
    fails("TypeError", () -> ctx.elements(guest));
    assertThatThrownBy(
            () ->
                realm.nativeGlobals(
                    NativeModule.builder().constant("other", 3).constant("Object", 5).build()))
        .isInstanceOfSatisfying(
            IllegalArgumentException.class,
            expected ->
                assertThat(realm.run(Engine.compile("typeof other"))).isEqualTo("undefined"));
    var other = new Realm().nativeGlobals(module).nativeContext();
    assertThat(count.get()).isEqualTo(2);
    assertThat(other.isInstance(type, body)).isFalse();
    assertThat(other.unwrapOrNull(accepted, body)).isNull();
    fails("TypeError", () -> other.unwrap(type, body));
    for (Runnable action :
        List.<Runnable>of(
            () -> other.array(List.of(guest)),
            () -> other.get(guest, "hidden"),
            () -> other.object(Map.of("o", array)),
            () -> ctx.object(Map.of("x", new Object())))) {
      assertThatThrownBy(() -> action.run()).isInstanceOf(IllegalArgumentException.class);
    }
    assertThatThrownBy(() -> CompletableFuture.runAsync(() -> ctx.elements(array)).join())
        .isInstanceOfSatisfying(
            CompletionException.class,
            e -> {
              if (!(e.getCause() instanceof IllegalStateException)) throw e;
            });
    var key = new NativeContext.Key<AtomicInteger>();
    var shared =
        NativeModule.builder().function("bump", (c, a) -> c.get(key).incrementAndGet()).build();
    var second = new Realm();
    ctx.bind(key, new AtomicInteger());
    second.nativeContext().bind(key, new AtomicInteger(10));
    realm.nativeGlobals(shared);
    second.nativeGlobals(shared);
    var bump = Engine.compile("bump()");
    assertThat(realm.run(bump)).isEqualTo(1d);
    assertThat(second.run(bump)).isEqualTo(11d);
    assertThat(realm.run(bump)).isEqualTo(2d);
    for (Runnable action :
        List.<Runnable>of(() -> ctx.bind(key, new AtomicInteger()), () -> other.get(key))) {
      assertThatThrownBy(() -> action.run()).isInstanceOf(IllegalStateException.class);
    }
    assertThatThrownBy(() -> CompletableFuture.runAsync(() -> ctx.get(key)).join())
        .isInstanceOfSatisfying(
            CompletionException.class,
            e -> {
              if (!(e.getCause() instanceof IllegalStateException)) throw e;
            });
    var small = Realm.builder().stepCounting(StepCounting.EXACT).budget(100).build();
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
    assertThat(reads[0]).isEqualTo(0);

    // A host stop can arrive while copying a plain array with no guest accessors.
    var polls = new AtomicInteger();
    var stopping = Realm.builder().interruptWhen(() -> polls.incrementAndGet() == 2).build();
    Object large = stopping.nativeContext().array(Collections.nCopies(20000, 1));
    assertThatThrownBy(() -> stopping.nativeContext().elements(large))
        .isInstanceOfSatisfying(
            JsException.class, e -> assertThat(e.kind().jsName()).isEqualTo("Aborted"));
    assertThat(polls.get()).isEqualTo(2);
    fails("Cancelled", () -> stopping.runCommand("0", "retired"));
  }

  @Test
  void copyToGuest() {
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
    assertThat(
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
                handle))
        .isEqualTo(true);
    var record = Map.of("number", 1);
    Object first = context.copyToGuest(record);
    assertThat(first == context.copyToGuest(record)).isFalse();
    var foreign = new Realm().nativeContext().array(List.of());
    for (Object invalid : List.of(Map.of(1, true), List.of(foreign), new Object())) {
      assertThatThrownBy(() -> context.copyToGuest(Map.of("nested", List.of(invalid))))
          .isInstanceOf(IllegalArgumentException.class);
    }
    Object deep = 42;
    for (int i = 0; i < 5000; ++i) deep = List.of(deep);
    var unwrap = realm.run(Engine.compile("x => { while(Array.isArray(x)) x=x[0]; return x; }"));
    assertThat(realm.call(unwrap, context.copyToGuest(deep))).isEqualTo(42d);
    var polls = new AtomicInteger();
    var stopping = Realm.builder().interruptWhen(() -> polls.incrementAndGet() == 2).build();
    assertThatThrownBy(() -> stopping.nativeContext().copyToGuest(Collections.nCopies(20000, 1)))
        .isInstanceOfSatisfying(
            JsException.class, e -> assertThat(e.kind().jsName()).isEqualTo("Aborted"));
    assertThat(polls.get()).isEqualTo(2);
    fails("Cancelled", () -> stopping.runCommand("1", "retired"));
  }
}
