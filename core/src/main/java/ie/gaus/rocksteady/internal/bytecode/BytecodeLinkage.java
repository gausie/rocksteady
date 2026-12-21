package ie.gaus.rocksteady.internal.bytecode;

import static java.lang.constant.ConstantDescs.*;

import ie.gaus.rocksteady.internal.compiler.Instructions.Op;
import ie.gaus.rocksteady.internal.objects.PropertyCache;
import ie.gaus.rocksteady.internal.runtime.Activation;
import ie.gaus.rocksteady.internal.runtime.Frame;
import ie.gaus.rocksteady.internal.runtime.Functions;
import ie.gaus.rocksteady.internal.runtime.HostFunction;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import ie.gaus.rocksteady.internal.runtime.TierSupport;
import ie.gaus.rocksteady.internal.runtime.Values;
import java.lang.classfile.CodeBuilder;
import java.lang.classfile.Opcode;
import java.lang.constant.*;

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

  // Contracts of the optimizing tier. Its classes are never shared with the numeric tier.
  static final class Optimized {
    static final ClassDesc OPTIMIZED = generatedClass("Optimized");
    static final ClassDesc SUPPORT = descriptor(TierSupport.class);
    static final MethodTypeDesc ENTRY = MethodTypeDesc.of(CD_boolean, REALM, FRAME);
    static final ClassDesc ACTIVATION = descriptor(Activation.class);
    static final ClassDesc CLOSURE = descriptor(Functions.Closure.class);
    static final Target CHARGE_BLOCK =
        new Target(
            Opcode.INVOKEVIRTUAL,
            REALM,
            "chargeBlock",
            MethodTypeDesc.of(CD_void, ACTIVATION, CD_int, CD_int));
    static final Target PASS = realm("pass", CD_double, CD_Object);
    static final Target TAKEN = realm("taken", CD_Object);
    static final Target NUMBER = support("number", CD_double, CD_double);
    static final Target PAY_BLOCK =
        realm("payBlock", ACTIVATION, ACTIVATION, CLOSURE, ACTIVATION, CD_int, CD_int);
    static final Target PAY_RETURN =
        realm("payReturn", CD_void, ACTIVATION, CLOSURE, ACTIVATION, CD_int, CD_int);
    static final Target POLL_STOP = realm("pollStop", CD_void);
    static final Target CHARGE_WHOLE = realm("chargeWhole", CD_boolean, CD_int);
    static final Target CALL_OPTIMIZED =
        new Target(Opcode.INVOKEVIRTUAL, REALM, "callOptimized", OP);
    static final Target ENTER_CALL = realm("enterCall", FRAME, FRAME, CD_Object, CD_int, CD_int);
    static final Target LOOP_HOT = realm("loopHot", CD_boolean, FRAME);
    static final ClassDesc JS_EXCEPTION = descriptor(ie.gaus.rocksteady.JsException.class);
    static final Target CAUGHT = realm("caught", CD_void, FRAME, JS_EXCEPTION);
    static final Target CACHED_GET = realm("cachedGet", CD_void, FRAME, CD_int, CD_int);
    static final Target RECEIVER = realm("receiver", CD_void, FRAME, CD_Object);
    static final Target ARGUMENT = realm("argument", CD_void, FRAME, CD_int, CD_Object);
    static final Target NUMBER_ARGUMENT =
        realm("numberArgument", CD_void, FRAME, CD_int, CD_double);
    static final ClassDesc CODE = descriptor(OptimizedCode.class);
    static final Target BEGIN_CALL = realm("beginCall", CODE, FRAME, FRAME, CD_boolean);
    static final Target END_CALL = realm("endCall", CD_void, FRAME, FRAME, CD_boolean, CD_int);
    static final Target END_NUMBER =
        realm("endNumber", CD_double, FRAME, FRAME, CD_boolean, CD_int);
    static final DirectMethodHandleDesc LINK_CALL =
        MethodHandleDesc.ofMethod(
            DirectMethodHandleDesc.Kind.STATIC,
            CODE,
            "link",
            MethodTypeDesc.of(CD_CallSite, CD_MethodHandles_Lookup, CD_String, CD_MethodType));
    static final Target ENTER_FRAMELESS =
        realm("enterFrameless", ACTIVATION, CLOSURE, ACTIVATION, CD_int);
    static final Target LEAVE_FRAMELESS =
        realm("leaveFrameless", CD_void, ACTIVATION, CLOSURE, ACTIVATION, CD_int);
    static final Target ACTIVATION_OF =
        realm("activation", ACTIVATION, ACTIVATION, CLOSURE, ACTIVATION);
    static final Target FRAMELESS_GET =
        realm("framelessGet", CD_Object, ACTIVATION, CLOSURE, CD_int, CD_int);
    static final Target FRAMELESS_THIS =
        realm("framelessThis", CD_Object, ACTIVATION, CD_Object, CD_boolean, CD_int);
    static final Target FRAMELESS_LITERAL =
        realm("framelessLiteral", CD_Object, ACTIVATION, CD_int);
    static final Target FRAMELESS_DEFINE =
        realm("framelessDefine", CD_void, ACTIVATION, CD_Object, CD_Object, CD_Object, CD_int);
    static final Target FRAMELESS_APPEND =
        realm("framelessAppend", CD_void, ACTIVATION, CD_Object, CD_Object, CD_int);
    static final Target MATERIALIZE =
        realm("materialize", FRAME, CODE, ACTIVATION, CD_Object, CD_int, CD_int, CD_int);
    static final Target FINISH_FRAMELESS = realm("finishFrameless", CD_Object, FRAME, CD_boolean);
    static final Target SUSPEND = realm("suspend", CD_Object, FRAME);
    static final Target ADOPT = realm("adopt", CD_void, FRAME, CD_int);
    static final Target ADOPT_FRAMELESS = realm("adoptFrameless", CD_Object, FRAME, CD_int);
    static final ClassDesc MARKER = descriptor(RuntimeRealm.Marker.class);
    static final DirectMethodHandleDesc LINK_FRAMELESS =
        MethodHandleDesc.ofMethod(
            DirectMethodHandleDesc.Kind.STATIC,
            CODE,
            "linkFrameless",
            MethodTypeDesc.of(CD_CallSite, CD_MethodHandles_Lookup, CD_String, CD_MethodType));
    static final Target EXIT = support("exit", CD_void, REALM, FRAME, CD_int);
    static final Target FINISH = support("finish", CD_void, FRAME);
    static final Target DEOPTIMIZE = support("deoptimize", CD_void, REALM, FRAME, CD_int, CD_int);
    static final Target COMPLETE = support("complete", CD_void, FRAME, CD_Object);
    static final Target ENVIRONMENT = support("environment", CD_Object, FRAME);
    static final Target LEAVE_SCOPE = support("leave", CD_void, FRAME);
    static final Target EXIT_SCOPE = support("exitLoop", CD_void, FRAME, CD_Object);
    static final Target BOX = support("box", CD_Double, CD_double);
    static final Target UNINITIALIZED = support("uninitialized", CD_void, CD_String);
    static final Target CONSTANT = support("constant", CD_void, CD_String);
    static final Target TRUTH = support("truth", CD_boolean, CD_Object);
    static final Target TRUTH_NUMBER = support("truth", CD_boolean, CD_double);
    static final Target ADD_VALUES = support("add", CD_Object, CD_Object, CD_Object);
    static final Target STRICT_EQUALS = support("strictEquals", CD_boolean, CD_Object, CD_Object);
    static final Target LESS_VALUES = support("less", CD_Object, CD_Object, CD_Object);
    static final Target BINARY_VALUES =
        support("binary", CD_Object, CD_Object, CD_Object, CD_String);
    static final Target POW = support("pow", CD_double, CD_double, CD_double);
    static final Target AND = support("and", CD_double, CD_double, CD_double);
    static final Target OR = support("or", CD_double, CD_double, CD_double);
    static final Target XOR = support("xor", CD_double, CD_double, CD_double);
    static final Target SHL = support("shl", CD_double, CD_double, CD_double);
    static final Target SAR = support("sar", CD_double, CD_double, CD_double);
    static final Target SHR = support("shr", CD_double, CD_double, CD_double);

    private static Target realm(String name, ClassDesc result, ClassDesc... params) {
      return new Target(Opcode.INVOKEVIRTUAL, REALM, name, MethodTypeDesc.of(result, params));
    }

    private static Target support(String name, ClassDesc result, ClassDesc... params) {
      return new Target(Opcode.INVOKESTATIC, SUPPORT, name, MethodTypeDesc.of(result, params));
    }
  }
}
