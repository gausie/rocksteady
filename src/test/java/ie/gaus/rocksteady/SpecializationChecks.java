package ie.gaus.rocksteady;

import static ie.gaus.rocksteady.Checks.fails;
import static ie.gaus.rocksteady.Checks.framed;
import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

/** A type annotation or a previous numeric call never changes the next JavaScript operation. */
final class SpecializationChecks {
  // Each check runs in every mode, once with JavaScript source and once with TypeScript source.
  static Stream<Arguments> modesAndLanguages() {
    return Arrays.stream(ExecutionMode.values())
        .flatMap(mode -> Stream.of(Arguments.of(mode, false), Arguments.of(mode, true)));
  }

  private static CompiledScript compile(boolean ts, String js, String typescript) {
    return ts ? Engine.compileTypeScript(typescript) : Engine.compile(js);
  }

  @ParameterizedTest(name = "{0}, TypeScript {1}")
  @MethodSource("modesAndLanguages")
  void stringTests(ExecutionMode mode, boolean ts) {
    var script =
        compile(
            ts,
            "(function(row, key) { return [row].map(x => x.includes(key))[0]; })",
            "(function(row: string, key: string): boolean { return [row].map(x => x.includes(key))[0]; })");
    var a =
        Realm.builder().stepCounting(StepCounting.EXACT).budget(100_000).execution(mode).build();
    var search = a.run(script);
    for (int i = 0; i < 96; i++) {
      assertThat(a.call(search, "abc", i % 2 == 0 ? "a" : "z")).isEqualTo(i % 2 == 0);
    }
    // The engine recognises only a literal key, so the callback runs for each call. In baseline
    // each call needs a frame for itself and one for the callback. The optimizer runs the callback
    // without a frame.
    long warm = framed(a);
    for (int i = 0; i < 10; i++) assertThat(a.call(search, "abc", "b")).isEqualTo(true);
    assertThat(framed(a) - warm).isEqualTo(mode == ExecutionMode.BASELINE ? 20L : 10L);
    long hits = framed(a);
    var custom = a.run(Engine.compile("({tag:'ok', includes(k){return this.tag+k;}})"));
    assertThat(a.call(search, custom, "!")).isEqualTo("ok!");
    int[] coercions = {0};
    a.function(
        "key",
        (context, args) -> {
          ++coercions[0];
          return "b";
        });
    assertThat(a.call(search, "abc", a.run(Engine.compile("({toString:key})")))).isEqualTo(true);
    assertThat(coercions[0]).isEqualTo(1);
    fails("TypeError", () -> a.call(search, "abc", a.run(Engine.compile("/a/"))));
    // None of these are strings, so the engine skipped no callback. In baseline each ran in a
    // frame. The optimizer runs some of these calls without a frame, and how many depends on the
    // tier.
    if (mode == ExecutionMode.BASELINE) assertThat(framed(a)).isEqualTo(hits + 7);

    // The same body can have unrelated methods and captured values in another realm.
    var b =
        Realm.builder().stepCounting(StepCounting.EXACT).budget(100_000).execution(mode).build();
    var second = b.run(script);
    b.run(
        Engine.compile(
            """
        let reads = 0;
        Object.defineProperty(String.prototype, "includes", {
          get() { ++reads; return function(k) { return this + ":" + k; }; }
        });
        """));
    assertThat(b.call(second, "abc", "z")).isEqualTo("abc:z");
    assertThat(b.run(Engine.compile("reads"))).isEqualTo(1d);
    assertThat(a.call(search, "abc", "z")).isEqualTo(false);
    a.run(Engine.compile("String.prototype.includes = () => { throw new RangeError('stop'); };"));
    fails("RangeError", () -> a.call(search, "abc", "a"));

    // A mixed array may change a method while a single walk is in progress.
    var c =
        Realm.builder().stepCounting(StepCounting.EXACT).budget(100_000).execution(mode).build();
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
    assertThat(c.run(compile(ts, walk, walk))).isEqualTo("true,true,a,false,true");
    // Past the samples it takes to recognise the shape, the callbacks run without frames.
    var reference =
        Realm.builder()
            .stepCounting(StepCounting.EXACT)
            .budget(100_000)
            .execution(ExecutionMode.BASELINE)
            .build();
    assertThat(reference.run(compile(ts, walk, walk))).isEqualTo("true,true,a,false,true");
    assertThat(framed(c) <= framed(reference) - 64).isEqualTo(mode != ExecutionMode.BASELINE);
  }

  @ParameterizedTest(name = "{0}, TypeScript {1}")
  @MethodSource("modesAndLanguages")
  void arguments(ExecutionMode mode, boolean ts) {
    var realm =
        Realm.builder().stepCounting(StepCounting.EXACT).budget(100_000).execution(mode).build();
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
      assertThat(realm.call(plus, 4)).isEqualTo(5d);
      assertThat(realm.call(sum, 3, 2)).isEqualTo(5d);
    }
    assertThat(framed(realm) < 192).isEqualTo(mode != ExecutionMode.BASELINE);
    var unary = realm.bindUnary(plus);
    var binary = realm.bindBinary(sum);
    long before = framed(realm);
    assertThat(unary.applyAsDouble(4)).isEqualTo(5d);
    assertThat(binary.applyAsDouble(3, 2)).isEqualTo(5d);
    long step = mode == ExecutionMode.BASELINE ? 2 : 0;
    assertThat(framed(realm)).isEqualTo(before + step);
    // Anything but numbers fails a type guard, and at worst takes the ordinary call.
    assertThat(realm.call(plus, "4")).isEqualTo("41");
    assertThat(realm.call(sum, 3, "2")).isEqualTo("32");
    assertThat(realm.call(sum, "3", 2)).isEqualTo("32");
    fails("TypeError", () -> realm.call(plus, BigInteger.ONE));
    long typed = framed(realm);
    assertThat(typed <= before + step + 4).isTrue();
    assertThat(unary.applyAsDouble(6)).isEqualTo(7d);
    assertThat(binary.applyAsDouble(4, 3)).isEqualTo(7d);
    assertThat(framed(realm)).isEqualTo(typed + step);
  }

  @ParameterizedTest(name = "{0}, TypeScript {1}")
  @MethodSource("modesAndLanguages")
  void results(ExecutionMode mode, boolean ts) {
    var realm =
        Realm.builder().stepCounting(StepCounting.EXACT).budget(100_000).execution(mode).build();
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
    for (int i = 0; i < 96; i++) assertThat(multiply.applyAsDouble(1, 2)).isEqualTo(6d);
    assertThat(framed(realm)).isEqualTo(mode == ExecutionMode.BASELINE ? 96L : 0L);
    reply[0] = "7";
    assertThat(multiply.applyAsDouble(1, 2)).isEqualTo(14d);
    assertThat(realm.call(total, 1, 2)).isEqualTo(14d);
    assertThat(realm.call(total, "sku", 2)).isEqualTo(14d);
    assertThat(effects[0]).isEqualTo(99);
    reply[0] = BigInteger.TWO;
    fails("TypeError", () -> multiply.applyAsDouble(1, 2));
    reply[0] = 5d;
    assertThat(multiply.applyAsDouble(1, 2)).isEqualTo(10d);
    // Specialized code that sees a string gives way to general code with frames for a while.
    if (mode == ExecutionMode.BASELINE) assertThat(framed(realm)).isEqualTo(101L);
    assertThat(effects[0]).isEqualTo(101);

    // A Java primitive binding converts the result. Ordinary JS receives the actual value.
    Object text =
        realm.run(
            compile(
                ts,
                "(function(x) { return quote(x); });",
                "(function(x: number): number { return quote(x); });"));
    reply[0] = "17";
    assertThat(realm.call(text, 0)).isEqualTo("17");
    assertThat(realm.bindUnary(text).applyAsDouble(0)).isEqualTo(17d);
    assertThat(effects[0]).isEqualTo(103);
    Object read =
        realm.run(
            compile(
                ts,
                "(function(x) { return quote(x).price; });",
                "(function(x: number): number { return quote(x)!.price; });"));
    reply[0] = null;
    fails("TypeError", () -> realm.call(read, 0));
    assertThat(effects[0]).isEqualTo(104);
  }

  @ParameterizedTest(name = "{0}, TypeScript {1}")
  @MethodSource("modesAndLanguages")
  void reassignment(ExecutionMode mode, boolean ts) {
    var realm =
        Realm.builder().stepCounting(StepCounting.EXACT).budget(100_000).execution(mode).build();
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
    for (int i = 0; i < 96; i++) assertThat(call.applyAsDouble(3)).isEqualTo(7d);
    // Once both functions are warm, neither needs a frame.
    var before = framed(realm);
    assertThat(call.applyAsDouble(3)).isEqualTo(7d);
    assertThat(framed(realm)).isEqualTo(before + (mode == ExecutionMode.BASELINE ? 2 : 0));
    // A changed binding reaches both calls, and restoring it brings the original back.
    realm.run(Engine.compile("target = replacement;"));
    assertThat(realm.call(fn, 3)).isEqualTo("41");
    assertThat(call.applyAsDouble(3)).isEqualTo(41d);
    assertThat(effects[0]).isEqualTo(2);
    realm.run(Engine.compile("target = original;"));
    assertThat(call.applyAsDouble(4)).isEqualTo(9d);
    assertThat(effects[0]).isEqualTo(2);
  }

  // The remainder has a faster path for small integers. Each mode gives the result of the JVM
  // remainder for each pair, also a negative zero, once the code is warm.
  @ParameterizedTest
  @EnumSource(ExecutionMode.class)
  void remainder(ExecutionMode mode) {
    double[] values = {
      0,
      -0.0,
      1,
      -1,
      2,
      3,
      -3,
      7.5,
      -7.5,
      0.1,
      1e-300,
      1000003,
      2147483647,
      2147483648.0,
      -2147483648.0,
      4294967296.0,
      1e12 + 7,
      0x1p53,
      0x1p53 + 2,
      0x1p62,
      0x1p63,
      -0x1p63,
      0x1p64,
      1e300,
      -1e300,
      Double.MIN_VALUE,
      Double.MAX_VALUE,
      Double.POSITIVE_INFINITY,
      Double.NEGATIVE_INFINITY,
      Double.NaN
    };
    double[] divisors = {1000003, 3, -7, 0.5, 2147483648.0, 0};
    var realm = Realm.builder().execution(mode).build();
    Object rem = realm.run(Engine.compile("(function (a, b) { return a % b; })"));
    Object loop =
        realm.run(
            Engine.compile(
                "(function (a, b) { var r; for (var k = 0; k < 3; k++) r = a % b; return r; })"));
    var constants = new ArrayList<Object>();
    for (double d : divisors)
      constants.add(realm.run(Engine.compile("(function (a) { return a % (" + d + "); })")));
    for (int round = 0; round < 40; round++) {
      for (double x : values) {
        for (double y : values) {
          assertThat(realm.call(rem, x, y)).as("%s %% %s", x, y).isEqualTo(x % y);
          assertThat(realm.call(loop, x, y)).as("%s %% %s", x, y).isEqualTo(x % y);
        }
        for (int k = 0; k < divisors.length; k++)
          assertThat(realm.call(constants.get(k), x))
              .as("%s %% %s", x, divisors[k])
              .isEqualTo(x % divisors[k]);
      }
    }
    // Values that are not numbers convert first.
    assertThat(realm.call(rem, "17", 5.0)).isEqualTo(2.0);
    assertThat(realm.call(rem, true, 2.0)).isEqualTo(1.0);
    assertThat(realm.call(rem, -17.0, "5")).isEqualTo(-2.0);
    assertThat(realm.call(rem, "x", 5.0)).isEqualTo(Double.NaN);
  }
}
