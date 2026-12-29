package ie.gaus.rocksteady.internal.bytecode;

import static org.assertj.core.api.Assertions.assertThat;

import ie.gaus.rocksteady.internal.compiler.ScriptCompiler;
import ie.gaus.rocksteady.internal.ir.Instructions.Binding;
import ie.gaus.rocksteady.internal.ir.Instructions.Code;
import ie.gaus.rocksteady.internal.ir.Instructions.Op;
import ie.gaus.rocksteady.internal.ir.Operator;
import java.util.*;
import org.junit.jupiter.api.Test;

/// Loose equality with a literal null or undefined cannot run guest code or throw. Thus optimized
/// code does not record its position, and frameless code makes no Activation for it. The name
/// undefined is a global read, not a literal, so the general inline path takes it.
public final class LooseEqualityChecks {
  @Test
  void nullishLiteralsArePure() {
    for (String test : List.of("x == null", "x != null", "null == x", "x == void 0", "void 0 != x"))
      assertThat(impure(test)).as(test).containsOnly(false);
  }

  @Test
  void conversionsAreImpure() {
    for (String test : List.of("x == y", "x != y", "x == 'a'", "x == 1 + y"))
      assertThat(impure(test)).as(test).contains(true);
  }

  // A jump to the comparison can bring a value other than the literal.
  @Test
  void joinsAreImpure() {
    assertThat(impure("x == (y ? null : y)")).contains(true);
  }

  // Whether each loose equality in the body of f is impure.
  private static List<Boolean> impure(String test) {
    @SuppressWarnings("unchecked")
    var bindings =
        (Map<String, Binding>)
            new ScriptCompiler("function f(x, y) { return " + test + "; }", false, true)
                .compile()
                .instructions()
                .getFirst()
                .data();
    Code code = bindings.get("f").function();
    var body = new Body(code, 0, new BitSet());
    var flow = new TypeFlow(body, new TryRegions(body), null);
    var result = new ArrayList<Boolean>();
    for (int pc = 0; pc < body.n; pc++) {
      var i = body.ops.get(pc);
      if (i.op() == Op.BINARY
          && (i.data() == Operator.LOOSE_EQUALS || i.data() == Operator.LOOSE_NOT_EQUALS))
        result.add(flow.impure(pc));
    }
    assertThat(result).as(test).isNotEmpty();
    return result;
  }
}
