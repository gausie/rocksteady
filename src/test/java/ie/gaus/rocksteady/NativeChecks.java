package ie.gaus.rocksteady;

import static ie.gaus.rocksteady.Checks.fails;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ie.gaus.rocksteady.nativeapi.NativeArguments;
import ie.gaus.rocksteady.nativeapi.NativeModule;
import ie.gaus.rocksteady.nativeapi.NativeObject;
import ie.gaus.rocksteady.nativeapi.NativeType;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

final class NativeChecks {
  private static final class Counter {
    int n;

    Counter(int start) {
      n = start;
    }

    public String secret() {
      return "hidden";
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof Counter;
    }

    @Override
    public int hashCode() {
      return 0;
    }
  }

  @Test
  void wrapperIdentity() {
    identity(() -> new Counter(1));
    identity(Linked::new);
  }

  @Test
  void intrinsicIdentity() {
    var json = Engine.compile("JSON.parse;");
    var first = new Realm();
    assertThat(first.run(json)).isNotSameAs(new Realm().run(json));
    assertThat(first.run(json)).isSameAs(first.run(json));
    assertThat(
            first.run(
                Engine.compile(
                    "JSON.parse.length===2&&JSON.stringify.length===3&&!Object.keys(JSON).length;")))
        .isEqualTo(true);
    var mathRealm = new Realm();
    assertThat(
            mathRealm.run(
                Engine.compile("Math.sqrt===Math.sqrt && Math.sqrt(16)===4 && Math.PI>3")))
        .isEqualTo(true);
    var math = Engine.compile("Math.sqrt;");
    assertThat(mathRealm.run(math)).isNotSameAs(new Realm().run(math));
  }

  @Test
  void nativeTypes() {
    Counter shared = new Counter(2);
    var type =
        NativeType.<Counter>builder("Counter")
            .constructor(1, (ctx, args) -> new Counter(args.getInt(0)))
            .constant("unit", "items")
            .staticFunction("zero", 0, (ctx, args) -> 0)
            .property("value", (c, ctx, args) -> c.n, (c, ctx, args) -> c.n = args.getInt(0))
            .property("doubleValue", (c, ctx, args) -> 2 * c.n)
            .method("add", 0, (c, ctx, args) -> ++c.n)
            .method("add", 1, (c, ctx, args) -> c.n += args.getInt(0))
            .build();
    var module =
        NativeModule.builder()
            .type(type)
            .constant("version", 1)
            .function("shared", 0, (ctx, args) -> ctx.wrap(type, shared))
            .function("same", 1, (ctx, args) -> args.get(0, type) == shared)
            .function("format", 1, (ctx, args) -> args.getString(0))
            .function("format", 2, (ctx, args) -> args.getBoolean(0) ? args.getDouble(1) : 0)
            .function(
                "broken",
                (ctx, args) -> {
                  throw new java.io.IOException("secret");
                })
            .function("leak", (ctx, args) -> shared)
            .build();
    var realm = new Realm().nativeGlobal("host", module);
    ModuleResolver sources =
        id -> {
          if (id.equals("counter")) throw new AssertionError("Native module requested as source");
          if (id.equals("bridge")) return "export * from 'counter';";
          return """
          import {Counter, shared, same, version, format} from 'bridge';
          import * as api from 'counter';
          const c = shared();
          c.value = 4;
          const other = new Counter(11);
          export const ok = c === host.shared() && c === api.shared() && same(c)
            && c !== other && !same(other) && c instanceof Counter
            && Object.getPrototypeOf(c) === Counter.prototype
            && c.add() === 5 && c.add(2) === 7 && c.doubleValue === 14
            && Counter.zero() === 0 && Counter.unit === 'items' && version === 1
            && format('x') === 'x' && format(true,1.25) === 1.25
            && c.getClass === undefined && c.class === undefined && c.secret === undefined
            && Object.getOwnPropertyDescriptor(Counter.prototype,'doubleValue').set === undefined
            && !Object.getOwnPropertyDescriptor(host,'version').writable;
          export {c};
          """;
        };
    var resolver =
        ModuleResolver.builder().nativeModule("counter", module).resolver(sources).build();
    var exports = realm.runModule("main", resolver);
    assertThat(exports.get("ok")).isEqualTo(true);
    var functions = realm.runModule("counter", resolver);
    assertThat(realm.call(functions.get("shared"))).isSameAs(exports.get("c"));
    assertThat(realm.call(functions.get("format"), "a")).isEqualTo("a");
    var calls = new ArrayList<Object[]>();
    realm.function("capture", (context, args) -> calls.add(args.toArray()));
    realm.run(Engine.compile("capture(); capture();"));
    assertThat(calls).hasSize(2);
    assertThat(calls.get(0)).isNotSameAs(calls.get(1));
    assertThat(
            realm.run(
                Engine.compile(
                    """
                const C = host.Counter;
                const Bound = C.bind(null);
                const Intercepted = new Proxy(C, {
                  construct(target, args) { return new target(args[0] + 1); }
                });
                const direct = new C(2);
                direct.add() === 3 && direct.add(4) === 7
                  && new C(...[11]).value === 11 && new Bound(12).value === 12
                  && new Intercepted(13).value === 14
                  && Reflect.construct(C, [15]).value === 15;
                """)))
        .isEqualTo(true);
    for (String script :
        List.of(
            "host.shared().doubleValue=1",
            "host.version=0",
            "host.Counter.unit=0",
            "host.Counter.prototype.add.call({})",
            "host.format(2)",
            "host.format()",
            "host.same({})",
            "new host.Counter(...[])",
            "new host.Counter(...[1, 2])",
            "Reflect.construct(host.Counter, [1], Array)",
            "new host.Counter(2.5)",
            "host.shared().add('1')")) {
      fails("TypeError", () -> realm.run(Engine.compileStrict(script)));
    }
    assertThat(realm.run(Engine.compile("try{host.broken()}catch(e){e.message}")))
        .isEqualTo("Native callback failed");
    fails("Error", () -> realm.run(Engine.compile("host.leak()")));
    var second = new Realm().nativeGlobal("host", module);
    assertThat(second.run(Engine.compile("host.shared()"))).isNotSameAs(exports.get("c"));
    assertThatThrownBy(() -> second.call(second.run(Engine.compile("host.same")), exports.get("c")))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> NativeModule.builder().constant("x", 1).function("x", (c, a) -> null))
        .isInstanceOf(IllegalArgumentException.class);
    var dynamic =
        realm.runModule(
            "importer",
            ModuleResolver.builder()
                .nativeModule("counter", module)
                .resolver(id -> "export const v=(await import('counter')).version;")
                .build());
    assertThat(dynamic.get("v")).isEqualTo(1d);
  }

  @Test
  void emptyArguments() {
    var seen = new ArrayList<NativeArguments>();
    var type =
        NativeType.<Counter>builder("Counter")
            .constructor(
                0,
                (ctx, args) -> {
                  seen.add(args);
                  return new Counter(0);
                })
            .method("record", (c, ctx, args) -> seen.add(args))
            .property("value", (c, ctx, args) -> seen.add(args))
            .build();
    var module = NativeModule.builder().type(type).build();
    var script = Engine.compile("const c = new Counter(); c.record(42); c.value; c.record();");
    NativeArguments previous = null;
    for (int i = 0; i < 2; i++) {
      new Realm().nativeGlobals(module).run(script);
      assertThat(seen.getFirst()).isNotSameAs(previous);
      previous = seen.getFirst();
      assertThat(seen.get(1).getInt(0)).isEqualTo(42);
      for (int index : List.of(0, 2, 3)) {
        var args = seen.get(index);
        assertThat(args.size()).isEqualTo(0);
        assertThat(args.get(0)).isEqualTo(Engine.UNDEFINED);
        assertThat(args.toArray()).isNotSameAs(args.toArray());
      }
      seen.clear();
    }
  }

  @Test
  void moduleArguments() {
    var seen = new ArrayList<NativeArguments>();
    var module = NativeModule.builder().function("record", (ctx, args) -> seen.add(args)).build();
    var script =
        Engine.compile(
            """
            record(); record(null); record(undefined); record("x");
            record(...[]); record(...["y", 1]);
            """);
    for (var mode : ExecutionMode.values()) {
      Realm.builder()
          .stepCounting(StepCounting.EXACT)
          .budget(100_000)
          .execution(mode)
          .build()
          .nativeGlobals(module)
          .run(script);
      assertThat(seen.size()).isEqualTo(6);
      assertThat(seen.getFirst().size()).isEqualTo(0);
      assertThat(seen.get(1).size()).isEqualTo(1);
      assertThat(seen.get(1).get(0)).isNull();
      assertThat(seen.get(2).size()).isEqualTo(1);
      assertThat(seen.get(2).get(0)).isEqualTo(Engine.UNDEFINED);
      var one = seen.get(3);
      one.toArray()[0] = "changed";
      assertThat(one.getString(0)).isEqualTo("x");
      assertThat(one.get(1)).isEqualTo(Engine.UNDEFINED);
      assertThat(seen.get(4).size()).isEqualTo(0);
      assertThat(seen.getLast().getString(0)).isEqualTo("y");
      assertThat(seen.getLast().getInt(1)).isEqualTo(1);
      seen.clear();
    }
  }

  @Test
  void properties() {
    var type =
        NativeType.<Counter>builder("Item")
            .constructor(0, (ctx, args) -> new Counter(1))
            .method("read", 0, (c, ctx, args) -> c.n)
            .build();
    var realm = new Realm().nativeGlobal("api", NativeModule.builder().type(type).build());
    assertThat(
            realm.run(
                Engine.compile(
                    """
                const Item = api.Item, empty = new Item(), first = new Item(), symbol = Symbol();
                const descriptor = Object.defineProperty(new Item(), "value", {get() { return 42; }});
                const key = new Item();
                key[symbol] = 123;
                first.label = "original";
                first.other = 2;
                delete first.label;
                first.label = "updated";
                class Base { constructor(o) { return o; } }
                class Public extends Base { x = 11; }
                class Private extends Base { #x = 22; static get(o) { return o.#x; } }
                class Method extends Base { #f() { return 33; } static call(o) { return o.#f(); } }
                Object.keys(first).join(",") === "other,label" && first.label === "updated"
                  && descriptor.value === 42 && !Object.keys(descriptor).length
                  && Reflect.ownKeys(key)[0] === symbol && key[symbol] === 123
                  && new Public(new Item()).x === 11 && Private.get(new Private(new Item())) === 22
                  && Method.call(new Method(new Item())) === 33
                  && delete empty.absent && Reflect.ownKeys(empty).length === 0
                  && Object.freeze(empty).read() === 1 && !Reflect.set(empty, "label", 0);
                """)))
        .isEqualTo(true);
  }

  private static <T> void identity(Supplier<T> create) {
    T shared = create.get();
    var a =
        NativeType.<T>builder("A")
            .constructor(0, (ctx, args) -> shared)
            .method("isShared", 0, (c, ctx, args) -> c == shared)
            .method("leak", 0, (c, ctx, args) -> c)
            .build();
    var b =
        NativeType.<T>builder("B")
            .constructor(
                0,
                (ctx, args) -> {
                  throw new java.io.IOException("secret");
                })
            .build();
    var api =
        NativeModule.builder()
            .type(a)
            .type(b)
            .function("shared", 0, (ctx, args) -> ctx.wrap(a, shared))
            .function("alias", 0, (ctx, args) -> ctx.wrap(b, shared))
            .function("other", 0, (ctx, args) -> ctx.wrap(a, create.get()))
            .function("again", 1, (ctx, args) -> ctx.wrap(a, args.get(0, a)))
            .build();
    var first = new Realm().nativeGlobal("api", api);
    for (String expression : List.of("api.shared().leak()", "new api.B()")) {
      assertThat(first.run(Engine.compile("try {" + expression + "} catch(e) {e.message}")))
          .isEqualTo("Native callback failed");
    }
    var exports =
        first.runModule(
            "entry",
            ModuleResolver.builder()
                .nativeModule("native", api)
                .resolver(
                    id ->
                        """
                import {A, B, shared, alias, other, again} from 'native';
                export const item = new A();
                item.note = "first";
                const equal = other();
                const table = new WeakMap([[item, 42]]);
                export const ok = item === new A() && item === shared() && item === api.shared()
                    && again(item).note === "first" && table.get(api.shared()) === 42
                    && equal !== item && again(equal) === equal && item.isShared() && !equal.isShared()
                    && alias() !== item && alias() instanceof B && !(alias() instanceof A);
                """)
                .build());
    assertThat(exports.get("ok")).isEqualTo(true);
    fails("TypeError", () -> first.run(Engine.compile("api.again(api.alias())")));
    fails(
        "TypeError", () -> first.run(Engine.compile("api.A.prototype.isShared.call(api.alias())")));
    var second = new Realm().nativeGlobal("api", api);
    assertThat(
            second.run(
                Engine.compile("api.shared().note === undefined && api.shared() === new api.A()")))
        .isEqualTo(true);
    assertThat(second.run(Engine.compile("api.shared()"))).isNotSameAs(exports.get("item"));
  }

  private static final class Linked extends NativeObject implements Cloneable {
    Linked copy() throws CloneNotSupportedException {
      return (Linked) super.clone();
    }
  }

  @Test
  void concurrentWrap() {
    var values = new Linked[32];
    Arrays.setAll(values, i -> new Linked());
    var type = NativeType.<Linked>builder("Value").build();
    var api =
        NativeModule.builder()
            .type(type)
            .function("get", 1, (ctx, args) -> ctx.wrap(type, values[args.getInt(0)]))
            .function("copy", 1, (ctx, args) -> ctx.wrap(type, args.get(0, type).copy()))
            .build();
    // Each realm has a single owner. A Java payload can be shared by both.
    var barrier = new CyclicBarrier(2);
    Callable<Object[]> load =
        () -> {
          var realm = new Realm().nativeGlobal("api", api);
          var get = realm.run(Engine.compile("api.get"));
          var wrappers = new Object[values.length];
          for (int i = 0; i < values.length; i++) {
            barrier.await(10, TimeUnit.SECONDS);
            wrappers[i] = realm.call(get, i);
          }
          barrier.await(10, TimeUnit.SECONDS);
          for (int i = 0; i < values.length; i++) {
            if (realm.call(get, i) != wrappers[i])
              throw new AssertionError("lost concurrent wrapper");
          }
          assertThat(realm.run(Engine.compile("api.copy(api.get(0)) !== api.get(0)")))
              .isEqualTo(true);
          return wrappers;
        };
    try (var executor = Executors.newFixedThreadPool(2)) {
      var one = executor.submit(load);
      var two = executor.submit(load);
      var left = one.get();
      var right = two.get();
      for (int i = 0; i < values.length; i++) {
        assertThat(left[i]).isNotSameAs(right[i]);
      }
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
      throw new AssertionError(ex);
    } catch (ExecutionException ex) {
      throw new AssertionError(ex.getCause());
    }
  }
}
