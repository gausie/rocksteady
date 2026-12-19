package rocksteady.internal.bytecode;

import java.lang.invoke.MethodHandles;
import rocksteady.internal.compiler.Instructions.Op;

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
    for (var child : java.util.List.of(BytecodeLinkage.HAS_CHILD, BytecodeLinkage.LEAVE_AFTER_CALL))
      lookup.findVirtual(
          child.owner().resolveConstantDesc(lookup),
          child.name(),
          child.type().resolveConstantDesc(lookup));
    for (var field : BytecodeLinkage.Numeric.class.getDeclaredFields()) {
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
