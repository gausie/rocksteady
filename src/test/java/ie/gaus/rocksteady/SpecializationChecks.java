package ie.gaus.rocksteady;

import static ie.gaus.rocksteady.Checks.eq;
import static ie.gaus.rocksteady.Checks.fails;

import java.math.BigInteger;

/** A type annotation or a previous numeric call never changes the next JavaScript operation. */
final class SpecializationChecks {
  static void run() {
    for (var mode : ExecutionMode.values()) {
      for (boolean ts : new boolean[] {false, true}) {
        arguments(mode, ts);
        results(mode, ts);
        reassignment(mode, ts);
        stringTests(mode, ts);
      }
    }
  }

  private static CompiledScript compile(boolean ts, String js, String typescript) {
    return ts ? Engine.compileTypeScript(typescript) : Engine.compile(js);
  }

  private static void stringTests(ExecutionMode mode, boolean ts) {
    var script =
        compile(
            ts,
            "(function(row, key) { return [row].map(x => x.includes(key))[0]; })",
            "(function(row: string, key: string): boolean { return [row].map(x => x.includes(key))[0]; })");
    var a = Realm.builder().budget(100_000).execution(mode).build();
    var search = a.run(script);
    for (int i = 0; i < 96; i++) {
      eq(i % 2 == 0, a.call(search, "abc", i % 2 == 0 ? "a" : "z"));
    }
    eq(mode != ExecutionMode.BASELINE, a.diagnostics().get("compiledCalls") > 0);
    long hits = a.diagnostics().get("compiledCalls");
    var custom = a.run(Engine.compile("({tag:'ok', includes(k){return this.tag+k;}})"));
    eq("ok!", a.call(search, custom, "!"));
    int[] coercions = {0};
    a.function(
        "key",
        (context, args) -> {
          ++coercions[0];
          return "b";
        });
    eq(true, a.call(search, "abc", a.run(Engine.compile("({toString:key})"))));
    eq(1, coercions[0]);
    fails("TypeError", () -> a.call(search, "abc", a.run(Engine.compile("/a/"))));
    eq(hits, a.diagnostics().get("compiledCalls"));

    // The same body can have unrelated methods and captured values in another realm.
    var b = Realm.builder().budget(100_000).execution(mode).build();
    var second = b.run(script);
    b.run(
        Engine.compile(
            """
        let reads = 0;
        Object.defineProperty(String.prototype, "includes", {
          get() { ++reads; return function(k) { return this + ":" + k; }; }
        });
        """));
    eq("abc:z", b.call(second, "abc", "z"));
    eq(1d, b.run(Engine.compile("reads")));
    eq(false, a.call(search, "abc", "z"));
    a.run(Engine.compile("String.prototype.includes = () => { throw new RangeError('stop'); };"));
    fails("RangeError", () -> a.call(search, "abc", "a"));

    // A mixed array may change a method while a single walk is in progress.
    var c = Realm.builder().budget(100_000).execution(mode).build();
    var walk =
        """
        const words = Array(100).fill("abc");
        const values = words.concat({
          startsWith(x) {
            String.prototype.startsWith = String.prototype.endsWith;
            return x;
          }
        }, "abc", "ba");
        const last = values.map(x => x.startsWith("a")).slice(-4);
        [words.every(x => x.endsWith("c")), ...last].join();
        """;
    eq("true,true,a,false,true", c.run(compile(ts, walk, walk)));
    eq(mode != ExecutionMode.BASELINE, c.diagnostics().get("compiledCalls") >= 64);
  }

  private static void arguments(ExecutionMode mode, boolean ts) {
    var realm = Realm.builder().budget(100_000).execution(mode).build();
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
    eq(mode != ExecutionMode.BASELINE, realm.diagnostics().get("compiledCalls") > 0);
    var unary = realm.bindUnary(plus);
    var binary = realm.bindBinary(sum);
    long before = realm.diagnostics().get("compiledCalls");
    eq(5d, unary.applyAsDouble(4));
    eq(5d, binary.applyAsDouble(3, 2));
    long step = mode == ExecutionMode.BASELINE ? 0 : 2;
    eq(before + step, realm.diagnostics().get("compiledCalls"));
    eq("41", realm.call(plus, "4"));
    eq("32", realm.call(sum, 3, "2"));
    eq("32", realm.call(sum, "3", 2));
    fails("TypeError", () -> realm.call(plus, BigInteger.ONE));
    eq(before + step, realm.diagnostics().get("compiledCalls"));
    eq(7d, unary.applyAsDouble(6));
    eq(7d, binary.applyAsDouble(4, 3));
    eq(before + 2 * step, realm.diagnostics().get("compiledCalls"));
  }

  private static void results(ExecutionMode mode, boolean ts) {
    var realm = Realm.builder().budget(100_000).execution(mode).build();
    Object[] reply = {3d};
    int[] effects = {0};
    realm.function(
        "quote",
        (context, args) -> {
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
    eq(mode == ExecutionMode.BASELINE ? 0L : 100L, realm.diagnostics().get("compiledCalls"));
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
    var realm = Realm.builder().budget(100_000).execution(mode).build();
    int[] effects = {0};
    realm.function(
        "replacement",
        (context, args) -> {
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
    var before = realm.diagnostics().get("compiledCalls");
    eq(mode == ExecutionMode.BASELINE ? 0L : 96L, before);
    realm.run(Engine.compile("target = replacement;"));
    eq("41", realm.call(fn, 3));
    eq(41d, call.applyAsDouble(3));
    eq(2, effects[0]);
    eq(before, realm.diagnostics().get("compiledCalls"));
    realm.run(Engine.compile("target = original;"));
    eq(9d, call.applyAsDouble(4));
    eq(before + (mode == ExecutionMode.BASELINE ? 0 : 1), realm.diagnostics().get("compiledCalls"));
    eq(2, effects[0]);
  }
}
