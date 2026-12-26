package ie.gaus.rocksteady.internal.compiler;

import static org.assertj.core.api.Assertions.assertThat;

import ie.gaus.rocksteady.internal.compiler.Instructions.Code;
import ie.gaus.rocksteady.internal.compiler.Instructions.Instruction;
import ie.gaus.rocksteady.internal.compiler.Instructions.Op;
import ie.gaus.rocksteady.internal.objects.ObjectLiterals.Elements;
import ie.gaus.rocksteady.internal.objects.ObjectLiterals.Layout;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The instructions that the compiler makes for literals in function bodies. */
public final class LiteralFoldChecks {
  @Test
  void constantArraysFoldInFunctions() {
    var ops = function("(function () { return [0, 1, 2, 3, 4, 5, 6, 7, 8, 9]; })");
    assertThat(ops).anyMatch(i -> i.op() == Op.ARRAY && i.data() instanceof Elements);
    assertThat(ops).noneMatch(i -> i.op() == Op.DEFINE);
  }

  // An object in an array escapes into the array, so the optimizer cannot keep it in locals.
  @Test
  void objectsInConstantArraysFoldInFunctions() {
    var ops =
        function(
            "(function () { return [{a: 1, b: 2}, {a: 3, b: 4}, 1, 2, 3, 4, 5, {a: 5, b: 6}]; })");
    var array = ops.stream().filter(i -> i.op() == Op.ARRAY).findFirst().orElseThrow();
    assertThat(array.data()).isInstanceOf(Elements.class);
    assertThat(((Elements) array.data()).items()[0]).isInstanceOf(Layout.class);
  }

  // The optimizer keeps a local object literal in locals only if it sees each definition.
  @Test
  void objectsOutsideArraysKeepTheirDefinitions() {
    var ops = function("(function () { var p = {x: 1, y: 2}; return p.x + p.y; })");
    assertThat(ops).anyMatch(i -> i.op() == Op.OBJECT && i.data() == null);
    assertThat(ops).filteredOn(i -> i.op() == Op.DEFINE).hasSize(2);
  }

  @Test
  void arrayElementsHaveIndexKeys() {
    var ops = function("(function (a) { return [a, a, , a]; })");
    assertThat(ops.stream().filter(i -> i.op() == Op.DEFINE).map(Instruction::data))
        .containsExactly(0d, 1d, 3d);
  }

  private static List<Instruction> function(String source) {
    var code = new ScriptCompiler(source).compile();
    return code.instructions().stream()
        .filter(i -> i.op() == Op.FUNCTION && i.data() instanceof Code)
        .map(i -> ((Code) i.data()).instructions())
        .findFirst()
        .orElseThrow();
  }
}
