package ie.gaus.rocksteady.internal.bytecode;

import static org.assertj.core.api.Assertions.assertThat;

import ie.gaus.rocksteady.internal.ir.Instructions.Op;
import ie.gaus.rocksteady.internal.ir.Operator;
import java.lang.classfile.Opcode;
import java.lang.invoke.MethodHandles;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Resolve every target even if no example happens to emit its instruction. */
public final class BytecodeLinkageChecks {
  @Test
  void everyTargetResolves() throws ReflectiveOperationException {
    var lookup = MethodHandles.lookup();
    // Baseline code calls each helper with invokestatic, the realm and the frame.
    for (Op op : Op.values()) {
      var target = BytecodeLinkage.operation(op);
      assertThat(target.opcode()).as(op.name()).isEqualTo(Opcode.INVOKESTATIC);
      assertThat(target.type()).as(op.name()).isEqualTo(BytecodeLinkage.OP);
      resolve(lookup, target);
    }
    BytecodeLinkage.LINK.resolveConstantDesc(lookup);
    for (var child : List.of(BytecodeLinkage.HAS_CHILD, BytecodeLinkage.LOOP))
      resolve(lookup, child);
    var operators = new java.util.ArrayList<>(Body.ARITHMETIC);
    operators.addAll(Body.COMPARISON);
    operators.addAll(List.of(Operator.IN, Operator.INSTANCEOF));
    for (Operator op : operators) {
      var target = BytecodeLinkage.Optimized.operator(op);
      lookup.findStatic(
          target.owner().resolveConstantDesc(lookup),
          target.name(),
          target.type().resolveConstantDesc(lookup));
    }
    for (var field : BytecodeLinkage.Optimized.class.getDeclaredFields()) {
      if (field.getType() != BytecodeLinkage.Target.class) continue;
      resolve(lookup, (BytecodeLinkage.Target) field.get(null));
    }
  }

  private static void resolve(MethodHandles.Lookup lookup, BytecodeLinkage.Target target)
      throws ReflectiveOperationException {
    var type = target.type().resolveConstantDesc(lookup);
    var receiver = target.owner().resolveConstantDesc(lookup);
    switch (target.opcode()) {
      case INVOKEVIRTUAL -> lookup.findVirtual(receiver, target.name(), type);
      case INVOKESTATIC -> lookup.findStatic(receiver, target.name(), type);
      default -> throw new AssertionError(target);
    }
  }
}
