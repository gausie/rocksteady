package scriptajav;

import java.lang.invoke.MethodHandles;
import scriptajav.Instructions.Op;

/** Resolve every target even if no example happens to emit its instruction. */
final class BytecodeLinkageChecks {
  static void run() throws ReflectiveOperationException {
    var lookup = MethodHandles.lookup();
    var owner = BytecodeLinkage.REALM.resolveConstantDesc(lookup);
    var signature = BytecodeLinkage.OP.resolveConstantDesc(lookup);
    for (Op op : Op.values()) {
      lookup.findVirtual(owner, BytecodeLinkage.operation(op), signature);
    }
    BytecodeLinkage.LINK.resolveConstantDesc(lookup);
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
    Checks.eq(Intl.Factory.class.getName(), OptionalLibraries.INTL_FACTORY);
    Checks.eq(Temporal.Factory.class.getName(), OptionalLibraries.TEMPORAL_FACTORY);
    Checks.eq(TemporalFields.class.getName(), OptionalLibraries.TIME_INTERFACE);
  }
}
