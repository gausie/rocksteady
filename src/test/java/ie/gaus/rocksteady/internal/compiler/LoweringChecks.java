package ie.gaus.rocksteady.internal.compiler;

import static org.assertj.core.api.Assertions.assertThat;

import ie.gaus.rocksteady.Engine;
import ie.gaus.rocksteady.ExecutionMode;
import ie.gaus.rocksteady.Realm;
import ie.gaus.rocksteady.internal.ir.Instructions.Binding;
import ie.gaus.rocksteady.internal.ir.Instructions.Code;
import ie.gaus.rocksteady.internal.ir.Instructions.Instruction;
import ie.gaus.rocksteady.internal.ir.Instructions.Op;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** The register lowering of a function waits until the engine first reads its body. */
public final class LoweringChecks {
  @Test
  void lowersAtFirstRead() {
    Code f = function("function f(a) { var b = a + 1; return b; }", "f");
    assertThat(f.pending()).isNotNull();
    assertThat(f.instructions().getFirst().op()).isEqualTo(Op.LOCALS);
    // One register each for a and b, after the registers of the expressions.
    assertThat(f.registers()).isEqualTo(f.instructions().getFirst().right());
    assertThat(f.instructions()).noneMatch(i -> i.op() == Op.GET || i.op() == Op.SET);
  }

  // An outer function asks a pending inner function if it reads the parameters of the outer one.
  // The answer must be the same as after the lowering of the inner function.
  @Test
  void innerFunctions() {
    Code leaf = function("function f(a) { return function (b) { return b; }; }", "f");
    assertThat(leaf.instructions().getFirst().op()).isEqualTo(Op.LOCALS);
    Code reads = function("function f(a) { return function (b) { return a + b; }; }", "f");
    assertThat(reads.instructions().getFirst().op()).isEqualTo(Op.ENTER);
    Code shadows = function("function f(a) { return function (a) { a = 2; return a; }; }", "f");
    assertThat(shadows.instructions().getFirst().op()).isEqualTo(Op.ENTER);
    // The inner function gets its own lowering when the engine reads it.
    assertThat(inner(leaf).instructions().getFirst().op()).isEqualTo(Op.LOCALS);
  }

  // Realms on other threads can run the same code. Each thread gets the same body.
  @Test
  void threads() throws Exception {
    var source = new StringBuilder();
    for (int i = 0; i < 200; i++)
      source.append("function f").append(i).append("(a) { return a; }\n");
    var code = new ScriptCompiler(source.toString(), false, true).compile();
    var functions = bindings(code).values().stream().map(Binding::function).toList();
    var pool = Executors.newFixedThreadPool(4);
    try {
      var start = new CountDownLatch(1);
      var reads = new ArrayList<Future<List<List<Instruction>>>>();
      for (int t = 0; t < 4; t++)
        reads.add(
            pool.submit(
                () -> {
                  start.await();
                  var bodies = new ArrayList<List<Instruction>>();
                  for (var f : functions) bodies.add(f.instructions());
                  return bodies;
                }));
      start.countDown();
      var first = reads.getFirst().get();
      for (var read : reads)
        for (int i = 0; i < functions.size(); i++)
          assertThat(read.get().get(i)).isSameAs(first.get(i));
    } finally {
      pool.shutdown();
    }
  }

  // One compiled script runs in realms on other threads at the same time. All realms call each
  // function for the first time together, so that the threads race for its lowering.
  @ParameterizedTest
  @EnumSource(ExecutionMode.class)
  void runsOnThreads(ExecutionMode mode) throws Exception {
    var source = new StringBuilder("var total = 0;\n");
    for (int i = 0; i < 100; i++)
      source
          .append("function f")
          .append(i)
          .append("(a) { var b = a + ")
          .append(i)
          .append("; let c = b * 2; return c - a; }\n");
    source.append("for (var i = 0; i < 100; i++) total += this['f' + i](i);\ntotal;\n");
    var script = Engine.compile(source.toString());
    var pool = Executors.newFixedThreadPool(4);
    try {
      var start = new CountDownLatch(1);
      var results = new ArrayList<Future<Object>>();
      for (int t = 0; t < 4; t++)
        results.add(
            pool.submit(
                () -> {
                  var realm = Realm.builder().execution(mode).build();
                  start.await();
                  return realm.run(script);
                }));
      start.countDown();
      // Each call gives a + 2 * i, which is 3 * i for argument i.
      for (var result : results) assertThat(((Number) result.get()).intValue()).isEqualTo(14850);
    } finally {
      pool.shutdown();
    }
  }

  // The reason that a function keeps its bindings is null exactly when the lowering gives it
  // register locals, for each case that keeps them.
  @Test
  void keptReasonFollowsTheLowering() {
    String[] sources = {
      "function f(a) { var b = a + 1; return b; }",
      "function f(a) { let b = a; { let c = b; b = c + 1; } return b; }",
      "function f(a = 1) { return a; }",
      "function f({ a }) { return a; }",
      "function f() { return () => arguments[0]; }",
      "function f() { function g() {} return g; }",
      "function f(a) { return function () { return a; }; }",
      "function f(a) { var t = a; return function (b) { return b; }; }",
      "function f(a) { return function (b) { return b; }; }",
      "function f(a) { let t = a; { let u = t; } return function (b) { return b; }; }",
      "function f() { { function g() {} } return 1; }",
      "function f(s) { return eval(s); }",
      "function f() { class A {} return A; }",
      "function f(o) { var [a, b] = o; return a + b; }",
      "function f(o) { for (var k in o) { let v = k; if (v) break; } return 1; }",
      "function f() { x = 1; return delete x; }",
      "function f(o) { return delete o.p; }",
      "function f(a) { try { return a.b; } catch (e) { return e; } }",
      "function f(a) { with (a) { return b; } }",
    };
    for (String source : sources) {
      var codes = new ArrayList<Code>();
      collect(new ScriptCompiler(source, false, true).compile(), codes);
      for (Code code : codes) {
        boolean lowered = code.instructions().getFirst().op() == Op.LOCALS;
        assertThat(LocalLowering.keptReason(code) == null).as(source).isEqualTo(lowered);
      }
    }
    // The cases above include both outcomes.
    assertThat(LocalLowering.keptReason(function(sources[0], "f"))).isNull();
    assertThat(LocalLowering.keptReason(function(sources[2], "f")).reason())
        .isEqualTo("the parameters have default values or destructuring patterns");
  }

  // The code and each function in it, at any depth.
  private static void collect(Code code, List<Code> codes) {
    codes.add(code);
    for (var instruction : code.instructions()) {
      if (instruction.data() instanceof Code inner) collect(inner, codes);
      if (instruction.data() instanceof Map<?, ?> map)
        for (Object value : map.values())
          if (value instanceof Binding binding && binding.function() != null)
            collect(binding.function(), codes);
    }
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Binding> bindings(Code code) {
    return (Map<String, Binding>) code.instructions().getFirst().data();
  }

  private static Code function(String source, String name) {
    return bindings(new ScriptCompiler(source, false, true).compile()).get(name).function();
  }

  private static Code inner(Code outer) {
    for (var instruction : outer.instructions())
      if (instruction.data() instanceof Code code) return code;
    throw new AssertionError("no inner function");
  }
}
