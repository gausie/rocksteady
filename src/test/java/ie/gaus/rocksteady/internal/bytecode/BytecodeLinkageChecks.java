package ie.gaus.rocksteady.internal.bytecode;

import ie.gaus.rocksteady.internal.compiler.Instructions.Op;
import java.lang.invoke.MethodHandles;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Resolve every target even if no example happens to emit its instruction. */
public final class BytecodeLinkageChecks {
  @Test
  void everyTargetResolves() throws ReflectiveOperationException {
    var lookup = MethodHandles.lookup();
    var owner = BytecodeLinkage.REALM.resolveConstantDesc(lookup);
    var signature = BytecodeLinkage.OP.resolveConstantDesc(lookup);
    for (Op op : Op.values()) {
      lookup.findVirtual(owner, BytecodeLinkage.operation(op), signature);
    }
    BytecodeLinkage.LINK.resolveConstantDesc(lookup);
    for (var child : List.of(BytecodeLinkage.HAS_CHILD, BytecodeLinkage.LOOP)) {
      lookup.findVirtual(
          child.owner().resolveConstantDesc(lookup),
          child.name(),
          child.type().resolveConstantDesc(lookup));
    }
    var operators = new java.util.ArrayList<>(Body.ARITHMETIC);
    operators.addAll(Body.COMPARISON);
    operators.addAll(List.of("in", "instanceof"));
    for (String op : operators) {
      var target = BytecodeLinkage.Optimized.operator(op);
      lookup.findStatic(
          target.owner().resolveConstantDesc(lookup),
          target.name(),
          target.type().resolveConstantDesc(lookup));
    }
    for (var field : BytecodeLinkage.Optimized.class.getDeclaredFields()) {
      if (field.getType() != BytecodeLinkage.Target.class) continue;
      var target = (BytecodeLinkage.Target) field.get(null);
      var type = target.type().resolveConstantDesc(lookup);
      var receiver = target.owner().resolveConstantDesc(lookup);
      switch (target.opcode()) {
        case INVOKEVIRTUAL -> lookup.findVirtual(receiver, target.name(), type);
        case INVOKESTATIC -> lookup.findStatic(receiver, target.name(), type);
        default -> throw new AssertionError(target);
      }
    }
  }
}
