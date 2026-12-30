package ie.gaus.rocksteady.internal.bytecode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import ie.gaus.rocksteady.Engine;
import ie.gaus.rocksteady.ExecutionMode;
import ie.gaus.rocksteady.Realm;
import ie.gaus.rocksteady.StepCounting;
import ie.gaus.rocksteady.internal.runtime.Functions.Closure;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/// The optimizer must accept large bodies with many temporaries, as in the hot loops of Box2D, and
/// must refuse or compile each body in a bounded time.
final class LargeBodyChecks {
  // The analysis kept all registers at all instructions, and refused a body above this cost.
  private static final long EARLIER_LIMIT = 1_000_000;

  // A numeric loop with a new temporary for each operation, as in compiled Box2D code.
  static String arithmetic(int statements) {
    var source = new StringBuilder("function big(o, n) {\n  var a = o.a, b = o.b, s = 0;\n");
    source.append("  for (var i = 0; i < n; i++) {\n");
    for (int k = 0; k < statements; k++)
      source
          .append("    s = s + (a * ")
          .append(k)
          .append(" + b) * (i - ")
          .append(k)
          .append(") / (a + ")
          .append(k + 1)
          .append(");\n");
    return source.append("  }\n  return s;\n}\nbig\n").toString();
  }

  // Many variables that each branch of a long chain reads and writes in a loop. Each variable is
  // live across all the blocks, which is the worst case for the stored states.
  static String branches(int variables) {
    var source = new StringBuilder("function big(o, n) {\n  var s = 0;\n");
    for (int k = 0; k < variables; k++)
      source.append("  var v").append(k).append(" = o.a").append(k % 7).append(";\n");
    source.append("  for (var i = 0; i < n; i++) {\n");
    for (int k = 0; k < variables; k++)
      source
          .append("    if (v")
          .append(k)
          .append(" > i) s += v")
          .append(k)
          .append(" * o.b; else v")
          .append(k * 7 % variables)
          .append(" = s;\n");
    return source.append("  }\n  return s;\n}\nbig\n").toString();
  }

  private record Run(Object result, CompiledBody.Decisions decisions) {}

  private static Run run(String source, ExecutionMode mode, StepCounting level, int calls) {
    var realm = Realm.builder().execution(mode).stepCounting(level).build();
    Object big = realm.run(Engine.compile(source));
    Object argument =
        realm.run(
            Engine.compile(
                "({a: 1.5, b: 2, a0: 1, a1: 2, a2: 3, a3: 4, a4: 5, a5: 6, a6: 7, n: 3})"));
    Object result = null;
    for (int k = 0; k < calls; k++) result = realm.call(big, argument, 3.0);
    var code = ((Closure) big).code;
    var body = CompiledBody.of(code).level(level == StepCounting.EXACT);
    return new Run(result, body.decisions(code));
  }

  private static String arithmeticBody() {
    // Box2D's SolveVelocityConstraints has 1,002 registers and 1,160 instructions.
    return arithmetic(70);
  }

  // Such a body gets generic code and specialized code after more calls than a small one.
  @ParameterizedTest
  @EnumSource(StepCounting.class)
  void bodyOverTheEarlierLimitIsOptimized(StepCounting level) {
    String source = arithmeticBody();
    var baseline = run(source, ExecutionMode.BASELINE, level, 1);
    var cold = run(source, ExecutionMode.TIERED, level, TierPolicy.LARGE_BODY_WARM - 1);
    assertThat(cold.decisions().generic()).isFalse();
    assertThat(cold.decisions().specialized()).isFalse();
    assertThat(cold.result()).isEqualTo(baseline.result());
    var warm = run(source, ExecutionMode.TIERED, level, TierPolicy.LARGE_BODY_WARM + 8);
    assertThat(warm.decisions().generic()).isTrue();
    assertThat(warm.decisions().specialized()).isFalse();
    assertThat(warm.result()).isEqualTo(baseline.result());
    var tiered = run(source, ExecutionMode.TIERED, level, TierPolicy.LARGE_BODY_CALLS + 8);
    assertThat(tiered.decisions().analysisCost())
        .isGreaterThan(EARLIER_LIMIT)
        .isLessThanOrEqualTo(TierPolicy.MAX_ANALYSIS_COST);
    assertThat(tiered.decisions().refused()).isFalse();
    assertThat(tiered.decisions().generic() || tiered.decisions().specialized()).isTrue();
    assertThat(tiered.result()).isEqualTo(baseline.result());
    assertThat(run(source, ExecutionMode.EAGER, level, 2).result()).isEqualTo(baseline.result());
  }

  // A body above the limit stays in baseline at once, without the analysis.
  @Test
  void hugeBodyIsRefused() {
    String source = arithmetic(1500);
    assertTimeoutPreemptively(
        Duration.ofSeconds(60),
        () -> {
          var baseline = run(source, ExecutionMode.BASELINE, StepCounting.COARSE, 1);
          var tiered =
              run(
                  source,
                  ExecutionMode.TIERED,
                  StepCounting.COARSE,
                  TierPolicy.LARGE_BODY_WARM + 2);
          assertThat(tiered.decisions().analysisCost()).isGreaterThan(TierPolicy.MAX_ANALYSIS_COST);
          assertThat(tiered.decisions().refused()).isTrue();
          assertThat(tiered.result()).isEqualTo(baseline.result());
        });
  }

  // The worst shape just under the limit compiles in a bounded time and memory, and gives the
  // same result as baseline. Many numbers are live across many calls, so the layout builds the
  // class many times before it fits.
  @Test
  void worstBodyUnderTheLimitCompiles() {
    // Each doubling of the variables makes the cost about four times larger.
    int variables = 1;
    while (cost(branches(variables * 2)) <= TierPolicy.MAX_ANALYSIS_COST) variables *= 2;
    String source = branches(variables);
    assertTimeoutPreemptively(
        Duration.ofSeconds(60),
        () -> {
          var baseline = run(source, ExecutionMode.BASELINE, StepCounting.COARSE, 1);
          var eager = run(source, ExecutionMode.EAGER, StepCounting.COARSE, 2);
          assertThat(eager.decisions().analysisCost())
              .isGreaterThan(TierPolicy.MAX_ANALYSIS_COST / 4);
          assertThat(eager.decisions().refused()).isFalse();
          assertThat(eager.result()).isEqualTo(baseline.result());
        });
  }

  private static long cost(String source) {
    var realm = Realm.builder().execution(ExecutionMode.BASELINE).build();
    var code = ((Closure) realm.run(Engine.compile(source))).code;
    return (long) code.registers() * code.instructions().size();
  }
}
