package rocksteady;

import static rocksteady.Checks.eq;
import static rocksteady.Checks.fails;
import static rocksteady.nativeapi.NativeSignature.Primitive.BOOLEAN;
import static rocksteady.nativeapi.NativeSignature.Primitive.NUMBER;
import static rocksteady.nativeapi.NativeSignature.Primitive.STRING;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import rocksteady.nativeapi.NativeArguments;
import rocksteady.nativeapi.NativeContext;
import rocksteady.nativeapi.NativeModule;
import rocksteady.nativeapi.NativeSignature;
import rocksteady.nativeapi.NativeType;

/** A type annotation or a previous numeric call never changes the next JavaScript operation. */
final class SpecializationChecks {
  static void run() {
    for (var mode : ExecutionMode.values()) {
      nativePredicate(mode);
      for (boolean ts : new boolean[] {false, true}) {
        arguments(mode, ts);
        results(mode, ts);
        reassignment(mode, ts);
        for (boolean hints : new boolean[] {false, true}) {
          nativeResults(mode, ts, hints);
          nativeParameters(mode, ts, hints);
        }
      }
    }
    nativeBudget();
    nativeOverloads();
    nativeReentry();
  }

  private static void nativePredicate(ExecutionMode mode) {
    var score =
        NativeModule.builder()
            .function("score", 1, (ctx, args) -> args.get(0))
            .specialize("score", new NativeSignature(NUMBER, NUMBER))
            .build();
    var realm = new Realm(100_000, mode).nativeGlobal("api", score);
    eq(
        48d,
        realm.run(
            Engine.compile(
                """
        Array.from({length:96}, (_, i) => i).filter(x => api.score(x) >= 48).length;
        """)));
    eq(96L, realm.specializedNativeCalls());
    eq(
        switch (mode) {
          case BASELINE -> 0L;
          case TIERED -> 33L;
          case EAGER -> 96L;
        },
        realm.compiledCalls());
    eq(
        "0,1",
        realm.run(
            Engine.compile(
                """
        [NaN, -1, -0, 1, 'other'].filter(x => api.score(x) >= 0).join(',');
        """)));
  }

  private static void nativeOverloads() {
    var params = new ArrayList<NativeSignature.Type>(List.of(STRING));
    var signature = new NativeSignature(NUMBER, params);
    params.clear();
    var seen = new ArrayList<NativeArguments>();
    var builder =
        NativeModule.builder()
            .function(
                "read",
                (ctx, args) -> {
                  seen.add(args);
                  return args.size();
                });
    var original = builder.build();
    builder.specialize("read", signature).specialize("read", new NativeSignature(NUMBER));
    try {
      builder.specialize("read", new NativeSignature(BOOLEAN, STRING));
      throw new AssertionError("Return types must not distinguish overloads");
    } catch (IllegalArgumentException expected) {
    }
    try {
      NativeModule.builder().function("f", 2, (ctx, args) -> 1).specialize("f", signature);
      throw new AssertionError("An optimization needs an existing overload");
    } catch (IllegalArgumentException expected) {
    }
    var realm = new Realm().nativeGlobal("plain", original).nativeGlobal("api", builder.build());
    eq(
        8d,
        realm.run(
            Engine.compile(
                """
        function probe(read) { return read('a') + read(null) + read(...[]) + read(...['b',1]); }
        probe(plain.read) + probe(api.read);
        """)));
    eq(2L, realm.specializedNativeCalls());
    eq(8, seen.size());
    for (int index : new int[] {0, 4}) {
      var one = seen.get(index);
      one.toArray()[0] = "changed";
      eq("a", one.getString(0));
      eq(Engine.UNDEFINED, one.get(1));
      eq(null, seen.get(index + 1).get(0));
      eq(Engine.UNDEFINED, seen.get(index + 2).get(0));
      eq("b", seen.get(index + 3).get(0));
      eq(1d, seen.get(index + 3).get(1));
    }
  }

  private static void nativeReentry() {
    var realm = Engine.realm().execution(ExecutionMode.EAGER).captureStack().build();
    int[] effects = {0};
    var module =
        NativeModule.builder()
            .function(
                "invoke",
                1,
                (ctx, args) -> {
                  effects[0]++;
                  var input = args.get(0);
                  if (input instanceof Double d && d < 0) throw ctx.abort("stop");
                  if (ctx.isCallable(input)) return ctx.call(input);
                  return input;
                })
            .specialize("invoke", new NativeSignature(NUMBER, NUMBER))
            .build();
    realm.nativeGlobals(module);
    var script = Engine.compile("function f(x){return invoke(x)+1;} f;");
    var f = realm.run(script);
    eq(4d, realm.call(f, 3));
    eq(4d, realm.run(Engine.compile("f(()=>f(2));")));
    eq(3, effects[0]);
    fails("Aborted", () -> realm.run(Engine.compile("try { f(()=>f(-1)); } catch(e) { 0; }")));
    eq(5, effects[0]);
    fails("Cancelled", () -> realm.call(f, 6));
    var fresh = new Realm(100_000, ExecutionMode.EAGER).nativeGlobals(module);
    eq(7d, fresh.call(fresh.run(script), 6));
    eq(6, effects[0]);
  }

  private static final class State {
    Object result = 3d;
    int effects;
  }

  private static void nativeResults(ExecutionMode mode, boolean ts, boolean hints) {
    var key = new NativeContext.Key<State>();
    var builder =
        NativeModule.builder()
            .function(
                "quote",
                0,
                (ctx, args) -> {
                  var state = ctx.get(key);
                  state.effects++;
                  if (state.result == null) throw ctx.error("no quote");
                  return state.result;
                });
    if (hints) builder.specialize("quote", new NativeSignature(NUMBER));
    var library = builder.build();
    var script =
        compile(
            ts,
            "let target=quote; (function(x){return target()+x*2;});",
            "let target=quote; (function(x: string): boolean {return target()+x*2;});");
    var realm = new Realm(100_000, mode).nativeGlobals(library);
    var state = new State();
    realm.nativeContext().bind(key, state);
    var fn = realm.run(script);
    for (int i = 0; i < 96; i++) eq(11d, realm.call(fn, 4));
    long before = realm.compiledCalls();
    eq(hints && mode != ExecutionMode.BASELINE, before > 0);
    eq(hints ? 96L : 0L, realm.specializedNativeCalls());
    state.result = "3";
    eq("38", realm.call(fn, 4));
    state.result = BigInteger.ONE;
    fails("TypeError", () -> realm.call(fn, 4));
    state.result = null;
    fails("Error", () -> realm.call(fn, 4));
    state.result = 5d;
    eq(13d, realm.call(fn, "4"));
    eq(100, state.effects);
    eq(before, realm.compiledCalls());
    realm.run(Engine.compile("target = () => 'new';"));
    eq("new8", realm.call(fn, 4));
    eq(100, state.effects);
    realm.run(Engine.compile("target = quote;"));
    eq(13d, realm.call(fn, 4));
    eq(101, state.effects);
    eq(before + (before > 0 ? 1 : 0), realm.compiledCalls());
    state.result =
        realm.run(Engine.compile("let reads = 0; ({valueOf() { ++reads; return 6; }});"));
    eq(14d, realm.call(fn, 4));
    eq(1d, realm.run(Engine.compile("reads;")));
    eq(102, state.effects);
    state.result = 5d;
    var other = new Realm(100_000, mode).nativeGlobals(library);
    var separate = new State();
    separate.result = 7d;
    other.nativeContext().bind(key, separate);
    var copy = other.run(script);
    for (int i = 0; i < 96; i++) eq(15d, other.call(copy, 4));
    eq(96, separate.effects);
    eq(102, state.effects);
    eq(13d, realm.call(fn, 4));
  }

  private static void nativeParameters(ExecutionMode mode, boolean ts, boolean hints) {
    var type = NativeType.<State>builder("Item").build();
    var lookalike = NativeType.<State>builder("Item").build();
    var state = new State();
    int[] calls = {0, 0};
    var builder =
        NativeModule.builder()
            .function(
                "check",
                1,
                (ctx, args) -> {
                  calls[0]++;
                  return ctx.isInstance(type, args.get(0)) ? state.result : false;
                })
            .function("check", 2, (ctx, args) -> args.get(1));
    if (hints)
      builder
          .specialize(
              "check",
              new NativeSignature(BOOLEAN, type),
              (ctx, args) -> {
                calls[1]++;
                return args.get(0, type).result;
              })
          .specialize("check", new NativeSignature(NUMBER, STRING, NUMBER));
    var realm = new Realm(100_000, mode).nativeGlobals(builder.build());
    var item = realm.nativeContext().wrap(type, state);
    var fake = realm.nativeContext().wrap(lookalike, state);
    var fn =
        realm.run(
            compile(
                ts,
                "(function(item,x){return check(item)?x+1:x-1;});",
                "(function(item: string,x: number): number {return check(item)?x+1:x-1;});"));
    for (int i = 0; i < 96; i++) {
      state.result = i % 2 == 0;
      eq(i % 2 == 0 ? 6d : 4d, realm.call(fn, item, 5));
    }
    eq(hints && mode != ExecutionMode.BASELINE, realm.compiledCalls() > 0);
    long before = realm.compiledCalls();
    state.result = "";
    eq(4d, realm.call(fn, item, 5));
    state.result = "false";
    eq(6d, realm.call(fn, item, 5));
    eq(4d, realm.call(fn, fake, 5));
    eq(4d, realm.call(fn, "other", 5));
    eq(before, realm.compiledCalls());
    eq(hints ? 98 : 0, calls[1]);
    eq(100, calls[0] + calls[1]);
    eq(1d, realm.run(Engine.compile("check.length;")));
    eq(9d, realm.run(Engine.compile("check(...['s',9]);")));
    eq("text", realm.run(Engine.compile("check('s','text');")));
    eq(hints ? 99L : 0L, realm.specializedNativeCalls());
    fails("TypeError", () -> realm.run(Engine.compile("check();")));
  }

  private static void nativeBudget() {
    var expr = Engine.compile("(function(x){return price()*x+1;});");
    for (int steps = 6; steps <= 16; steps++) {
      Object expected = null;
      int[] calls = new int[2];
      for (int pass = 0; pass < 2; pass++) {
        int index = pass;
        var module =
            NativeModule.builder()
                .function(
                    "price",
                    0,
                    (ctx, args) -> {
                      calls[index]++;
                      return 5;
                    });
        if (pass == 1) module.specialize("price", new NativeSignature(NUMBER));
        var realm = new Realm(steps, ExecutionMode.EAGER).nativeGlobals(module.build());
        var fn = realm.run(expr);
        Object result;
        try {
          result = realm.call(fn, 3);
        } catch (JsException e) {
          eq("Cancelled", e.kind);
          result = e.kind;
        }
        if (pass == 0) expected = result;
        else eq(expected, result);
      }
      eq(1, calls[0]);
      eq(calls[0], calls[1]);
    }
  }

  private static CompiledScript compile(boolean ts, String js, String typescript) {
    return ts ? Engine.compileTypeScript(typescript) : Engine.compile(js);
  }

  private static void arguments(ExecutionMode mode, boolean ts) {
    var realm = new Realm(100_000, mode);
    Object plus =
        realm.run(
            compile(
                ts,
                "(function(x) { return x + 1; });",
                "(function(x: number): number { return x + 1; });"));
    Object sum =
        realm.run(
            compile(
                ts,
                "(function(x, y) { return x + y; });",
                "(function(x: number, y: number): number { return x + y; });"));
    for (int i = 0; i < 96; i++) {
      eq(5d, realm.call(plus, 4));
      eq(5d, realm.call(sum, 3, 2));
    }
    eq(mode != ExecutionMode.BASELINE, realm.compiledCalls() > 0);
    var unary = realm.bindUnary(plus);
    var binary = realm.bindBinary(sum);
    long before = realm.compiledCalls();
    eq(5d, unary.applyAsDouble(4));
    eq(5d, binary.applyAsDouble(3, 2));
    long step = mode == ExecutionMode.BASELINE ? 0 : 2;
    eq(before + step, realm.compiledCalls());
    eq("41", realm.call(plus, "4"));
    eq("32", realm.call(sum, 3, "2"));
    eq("32", realm.call(sum, "3", 2));
    fails("TypeError", () -> realm.call(plus, BigInteger.ONE));
    eq(before + step, realm.compiledCalls());
    eq(7d, unary.applyAsDouble(6));
    eq(7d, binary.applyAsDouble(4, 3));
    eq(before + 2 * step, realm.compiledCalls());
  }

  private static void results(ExecutionMode mode, boolean ts) {
    var realm = new Realm(100_000, mode);
    Object[] reply = {3d};
    int[] effects = {0};
    realm.export(
        "quote",
        args -> {
          effects[0]++;
          return reply[0];
        });
    Object total =
        realm.run(
            compile(
                ts,
                "(function(x, y) { return quote(x) * y; });",
                "(function(x: number, y: number): number { return quote(x) * y; });"));
    var multiply = realm.bindBinary(total);
    for (int i = 0; i < 96; i++) eq(6d, multiply.applyAsDouble(1, 2));
    reply[0] = "7";
    eq(14d, multiply.applyAsDouble(1, 2));
    eq(14d, realm.call(total, 1, 2));
    eq(14d, realm.call(total, "sku", 2));
    eq(99, effects[0]);
    reply[0] = BigInteger.TWO;
    fails("TypeError", () -> multiply.applyAsDouble(1, 2));
    reply[0] = 5d;
    eq(10d, multiply.applyAsDouble(1, 2));
    eq(mode == ExecutionMode.BASELINE ? 0L : 100L, realm.compiledCalls());
    eq(101, effects[0]);

    // A Java primitive binding converts the result. Ordinary JS receives the actual value.
    Object text =
        realm.run(
            compile(
                ts,
                "(function(x) { return quote(x); });",
                "(function(x: number): number { return quote(x); });"));
    reply[0] = "17";
    eq("17", realm.call(text, 0));
    eq(17d, realm.bindUnary(text).applyAsDouble(0));
    eq(103, effects[0]);
    Object read =
        realm.run(
            compile(
                ts,
                "(function(x) { return quote(x).price; });",
                "(function(x: number): number { return quote(x)!.price; });"));
    reply[0] = null;
    fails("TypeError", () -> realm.call(read, 0));
    eq(104, effects[0]);
  }

  private static void reassignment(ExecutionMode mode, boolean ts) {
    var realm = new Realm(100_000, mode);
    int[] effects = {0};
    realm.export(
        "replacement",
        args -> {
          effects[0]++;
          return "4";
        });
    Object fn =
        realm.run(
            compile(
                ts,
                "function original(x){return x*2;} let target=original; (function(x){return target(x)+1;});",
                "function original(x: number): number {return x*2;} let target=original; (function(x: number): number {return target(x)+1;});"));
    var call = realm.bindUnary(fn);
    for (int i = 0; i < 96; i++) eq(7d, call.applyAsDouble(3));
    var before = realm.compiledCalls();
    eq(mode == ExecutionMode.BASELINE ? 0L : 96L, before);
    realm.run(Engine.compile("target = replacement;"));
    eq("41", realm.call(fn, 3));
    eq(41d, call.applyAsDouble(3));
    eq(2, effects[0]);
    eq(before, realm.compiledCalls());
    realm.run(Engine.compile("target = original;"));
    eq(9d, call.applyAsDouble(4));
    eq(before + (mode == ExecutionMode.BASELINE ? 0 : 1), realm.compiledCalls());
    eq(2, effects[0]);
  }
}
