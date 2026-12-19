package rocksteady.internal.bytecode;

import static java.lang.constant.ConstantDescs.*;

import java.lang.classfile.CodeBuilder;
import java.lang.classfile.Opcode;
import java.lang.constant.*;
import rocksteady.HostFunction;
import rocksteady.internal.compiler.Instructions.Op;
import rocksteady.internal.objects.PropertyCache;
import rocksteady.internal.runtime.Frame;
import rocksteady.internal.runtime.Functions;
import rocksteady.internal.runtime.RuntimeRealm;
import rocksteady.internal.runtime.Values;

/**
 * Runtime contracts used by generated classes. Keep this list in sync with BytecodeLinkageChecks.
 * Change the disk cache ABI when an existing call changes its meaning or signature.
 */
final class BytecodeLinkage {
  private BytecodeLinkage() {}

  static final ClassDesc REALM = descriptor(RuntimeRealm.class);
  static final ClassDesc FRAME = descriptor(Frame.class);
  static final String ENTRY_NAME = "run";
  static final ClassDesc BODY = generatedClass("Body");
  static final MethodTypeDesc OP = MethodTypeDesc.of(CD_void, FRAME);
  static final Target HAS_CHILD =
      new Target(Opcode.INVOKEVIRTUAL, FRAME, "hasChild", MethodTypeDesc.of(CD_boolean));
  static final Target LEAVE_AFTER_CALL =
      new Target(Opcode.INVOKEVIRTUAL, FRAME, "leaveAfterCall", MethodTypeDesc.of(CD_boolean));
  static final DirectMethodHandleDesc LINK =
      MethodHandleDesc.ofMethod(
          DirectMethodHandleDesc.Kind.STATIC,
          descriptor(PropertyCache.class),
          "linkRead",
          MethodTypeDesc.of(CD_CallSite, CD_MethodHandles_Lookup, CD_String, CD_MethodType));

  private static ClassDesc descriptor(Class<?> type) {
    return type.describeConstable().orElseThrow();
  }

  // defineHiddenClass requires the package of the defining lookup.
  private static ClassDesc generatedClass(String name) {
    return ClassDesc.of(BytecodeLinkage.class.getPackageName(), name);
  }

  static String operation(Op op) {
    return switch (op) {
      case SETTER -> "opGETTER";
      case CALL, CONSTRUCT -> "opEVAL";
      default -> "op" + op.name();
    };
  }

  record Target(Opcode opcode, ClassDesc owner, String name, MethodTypeDesc type) {
    CodeBuilder emit(CodeBuilder code) {
      return code.invoke(opcode, owner, name, type, false);
    }
  }

  // Keep specialization dependencies off the baseline startup path.
  static final class Numeric {
    static final ClassDesc LEAF = generatedClass("Leaf");
    static final ClassDesc HOST = descriptor(HostFunction.class);
    static final ClassDesc COMPILER = descriptor(NumericCompiler.class);
    static final ClassDesc NUMERIC_HOST = descriptor(Functions.NumericHost.class);
    static final Target CHARGE =
        new Target(Opcode.INVOKEVIRTUAL, REALM, "charge", MethodTypeDesc.of(CD_void, CD_int));
    static final Target DIRECT_CALL =
        new Target(
            Opcode.INVOKEVIRTUAL,
            COMPILER,
            "direct",
            MethodTypeDesc.of(CD_double, REALM, CD_double, CD_double));
    static final Target UNARY =
        new Target(
            Opcode.INVOKEVIRTUAL,
            REALM,
            "invokeUnary",
            MethodTypeDesc.of(CD_Object, HOST, CD_double));
    static final Target APPLY =
        new Target(
            Opcode.INVOKEVIRTUAL, NUMERIC_HOST, "apply", MethodTypeDesc.of(CD_double, CD_double));
    static final Target ARITHMETIC =
        new Target(
            Opcode.INVOKESTATIC,
            descriptor(Values.class),
            "hostArithmetic",
            MethodTypeDesc.of(CD_double, CD_Object, CD_double, CD_String));
  }
}
