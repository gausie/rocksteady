package ie.gaus.rocksteady.internal.bytecode;

import ie.gaus.rocksteady.internal.compiler.Instructions.Op;
import java.lang.invoke.MethodHandles;
import java.util.List;

/** Resolve every target even if no example happens to emit its instruction. */
public final class BytecodeLinkageChecks {
  public static void run() throws ReflectiveOperationException {
    var lookup = MethodHandles.lookup();
    var owner = BytecodeLinkage.REALM.resolveConstantDesc(lookup);
    var signature = BytecodeLinkage.OP.resolveConstantDesc(lookup);
    for (Op op : Op.values()) {
      lookup.findVirtual(owner, BytecodeLinkage.operation(op), signature);
    }
    BytecodeLinkage.LINK.resolveConstantDesc(lookup);
    var child = BytecodeLinkage.HAS_CHILD;
    lookup.findVirtual(
        child.owner().resolveConstantDesc(lookup),
        child.name(),
        child.type().resolveConstantDesc(lookup));
    var fields =
        new java.util.ArrayList<>(List.of(BytecodeLinkage.Numeric.class.getDeclaredFields()));
    fields.addAll(List.of(BytecodeLinkage.Optimized.class.getDeclaredFields()));
    for (var field : fields) {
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
