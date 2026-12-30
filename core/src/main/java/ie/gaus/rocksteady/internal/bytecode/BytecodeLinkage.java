package ie.gaus.rocksteady.internal.bytecode;

import static java.lang.constant.ConstantDescs.*;

import ie.gaus.rocksteady.internal.ir.Instructions.Op;
import ie.gaus.rocksteady.internal.ir.Operator;
import ie.gaus.rocksteady.internal.objects.PropertySites;
import ie.gaus.rocksteady.internal.runtime.Activation;
import ie.gaus.rocksteady.internal.runtime.BindingCell;
import ie.gaus.rocksteady.internal.runtime.ControlOps;
import ie.gaus.rocksteady.internal.runtime.Environment;
import ie.gaus.rocksteady.internal.runtime.Frame;
import ie.gaus.rocksteady.internal.runtime.Functions;
import ie.gaus.rocksteady.internal.runtime.Handover;
import ie.gaus.rocksteady.internal.runtime.IterationOps;
import ie.gaus.rocksteady.internal.runtime.LazyBinding;
import ie.gaus.rocksteady.internal.runtime.NameHit;
import ie.gaus.rocksteady.internal.runtime.ObjectOps;
import ie.gaus.rocksteady.internal.runtime.Operators;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import ie.gaus.rocksteady.internal.runtime.Scopes;
import ie.gaus.rocksteady.internal.runtime.Steps;
import ie.gaus.rocksteady.internal.runtime.TierSupport;
import ie.gaus.rocksteady.internal.runtime.Tiers;
import ie.gaus.rocksteady.internal.runtime.Trampoline;
import ie.gaus.rocksteady.internal.runtime.ValueOps;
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
  static final MethodTypeDesc OP = MethodTypeDesc.of(CD_void, REALM, FRAME);
  static final ClassDesc OBJECT_OPS = descriptor(ObjectOps.class);
  static final ClassDesc ITERATION_OPS = descriptor(IterationOps.class);
  static final ClassDesc CONTROL_OPS = descriptor(ControlOps.class);
  static final ClassDesc VALUE_OPS = descriptor(ValueOps.class);
  static final ClassDesc SCOPES = descriptor(Scopes.class);
  static final Target HAS_CHILD =
      new Target(Opcode.INVOKEVIRTUAL, FRAME, "hasChild", MethodTypeDesc.of(CD_boolean));
  static final Target LOOP =
      new Target(
          Opcode.INVOKESTATIC,
          descriptor(Tiers.class),
          "loop",
          MethodTypeDesc.of(CD_boolean, REALM, FRAME));
  static final DirectMethodHandleDesc LINK =
      MethodHandleDesc.ofMethod(
          DirectMethodHandleDesc.Kind.STATIC,
          descriptor(PropertySites.class),
          "link",
          MethodTypeDesc.of(CD_CallSite, CD_MethodHandles_Lookup, CD_String, CD_MethodType));

  private static ClassDesc descriptor(Class<?> type) {
    return type.describeConstable().orElseThrow();
  }

  // defineHiddenClass requires the package of the defining lookup.
  private static ClassDesc generatedClass(String name) {
    return ClassDesc.of(BytecodeLinkage.class.getPackageName(), name);
  }

  // The helper of each instruction in baseline code. The switch has no default, so a new
  // instruction does not compile until it has an owner.
  static Target operation(Op op) {
    return switch (op) {
      case TEMPLATE,
          REGEXP,
          ARRAY,
          OBJECT,
          DEFINE,
          APPEND,
          GETTER,
          PUT,
          PROTO,
          PROPERTY_KEY,
          PROPERTY,
          DELETE,
          COERCE,
          COPY,
          FUNCTION,
          NAME,
          CLASS,
          THIS,
          NEW_TARGET,
          SUPER,
          PRIVATE_IN ->
          op(OBJECT_OPS, op);
      case SETTER -> op(OBJECT_OPS, Op.GETTER);
      case ITER, PULL, SPREAD, STEP, REST, ITER_READY, CLOSE, KEYS, NEXT, YIELD ->
          op(ITERATION_OPS, op);
      case JUMP,
          TRUE,
          FALSE,
          OPTIONAL,
          PRESENT,
          EXIT_LOOP,
          TRY,
          THROW,
          RESOURCE,
          DISPOSE,
          COMPLETE,
          RESUME,
          RESULT,
          RETURN,
          EVAL,
          IMPORT,
          ENTER,
          LEAVE,
          REBIND,
          HOIST,
          INIT,
          SAVE_ENV ->
          op(CONTROL_OPS, op);
      case CALL, CONSTRUCT -> op(CONTROL_OPS, Op.EVAL);
      case VALUE,
          MOVE,
          LOCALS,
          RESET_LOCALS,
          READ_LOCAL,
          WRITE_LOCAL,
          TYPE_NAME,
          ADD,
          LESS,
          BINARY,
          UPDATE,
          UNARY ->
          op(VALUE_OPS, op);
      case GET -> helper(SCOPES, "get");
      case RESOLVE -> helper(SCOPES, "resolve");
      case GET_RESOLVED -> helper(SCOPES, "getResolved");
      case SET -> helper(SCOPES, "set");
    };
  }

  private static Target op(ClassDesc owner, Op op) {
    return helper(owner, "op" + op.name());
  }

  private static Target helper(ClassDesc owner, String name) {
    return new Target(Opcode.INVOKESTATIC, owner, name, OP);
  }

  record Target(Opcode opcode, ClassDesc owner, String name, MethodTypeDesc type) {
    CodeBuilder emit(CodeBuilder code) {
      return code.invoke(opcode, owner, name, type, false);
    }
  }

  // Contracts of the optimizing tier, kept off the baseline startup path.
  static final class Optimized {
    static final ClassDesc OPTIMIZED = generatedClass("Optimized");
    static final ClassDesc SUPPORT = descriptor(TierSupport.class);
    static final MethodTypeDesc ENTRY = MethodTypeDesc.of(CD_boolean, REALM, FRAME);
    static final ClassDesc ACTIVATION = descriptor(Activation.class);
    static final ClassDesc CLOSURE = descriptor(Functions.Closure.class);
    static final ClassDesc STEPS = descriptor(Steps.class);
    static final ClassDesc HANDOVER = descriptor(Handover.class);
    static final Target CHARGE_BLOCK = steps("chargeBlock", CD_void, ACTIVATION, CD_int, CD_int);
    static final Target PASS = handover("pass", CD_double, CD_Object);
    static final Target TAKEN = handover("taken", CD_Object);
    static final Target HOSTED = handover("hosted", CD_Object);
    static final Target NUMBER = support("number", CD_double, CD_double);
    static final Target PAY_BLOCK =
        steps("payBlock", ACTIVATION, ACTIVATION, CLOSURE, ACTIVATION, CD_int, CD_int);
    static final Target PAY_RETURN =
        steps("payReturn", CD_void, ACTIVATION, CLOSURE, ACTIVATION, CD_int, CD_int);
    static final Target PAY_AT = steps("payAt", CD_boolean, ACTIVATION, CD_int);
    static final Target POLL_STOP = steps("pollStop", CD_void);
    static final Target LOOP_STEP = steps("loopStep", CD_void, ACTIVATION, CD_int);
    static final Target FRAMELESS_LOOP_STEP =
        steps("loopStep", ACTIVATION, ACTIVATION, CLOSURE, ACTIVATION, CD_int);
    static final Target CHARGE_WHOLE = steps("chargeWhole", CD_boolean, CD_int);
    static final Target LOOP_HOT = tiers("loopHot", CD_boolean, FRAME);
    static final ClassDesc JS_EXCEPTION = descriptor(ie.gaus.rocksteady.JsException.class);
    static final Target CAUGHT =
        withRealm(descriptor(Trampoline.class), "caught", CD_void, FRAME, JS_EXCEPTION);
    static final Target CACHED_GET = scopes("cachedGet", CD_void, FRAME, CD_int, CD_int);
    static final Target FRAMED_GET = scopes("framedGet", CD_Object, FRAME, CD_int, CD_int);
    static final ClassDesc CODE = descriptor(OptimizedCode.class);
    static final Target LEAVE_FRAMELESS =
        steps("leaveFrameless", CD_void, ACTIVATION, CLOSURE, ACTIVATION, CD_int);
    static final Target ACTIVATION_OF =
        new Target(
            Opcode.INVOKESTATIC,
            STEPS,
            "activation",
            MethodTypeDesc.of(ACTIVATION, ACTIVATION, CLOSURE, ACTIVATION));
    static final Target FRAMELESS_GET =
        scopes("framelessGet", CD_Object, ACTIVATION, CLOSURE, CD_int, CD_int, CD_int);
    static final Target FRAMELESS_RESOLVE =
        scopes("framelessResolve", CD_Object, ACTIVATION, CLOSURE, CD_int, CD_int, CD_int);
    static final Target FRAMELESS_RESOLVE_COARSE =
        scopes("framelessResolveCoarse", CD_Object, CLOSURE, CD_int, CD_int, CD_int);
    static final Target FRAMELESS_SET_COARSE =
        scopes(
            "framelessSetCoarse",
            CD_boolean,
            CLOSURE,
            CD_Object,
            CD_Object,
            CD_int,
            CD_int,
            CD_int);
    static final Target FRAMELESS_SET =
        scopes(
            "framelessSet",
            CD_boolean,
            ACTIVATION,
            CLOSURE,
            CD_Object,
            CD_Object,
            CD_int,
            CD_int,
            CD_int);
    static final Target FRAMELESS_GET_COARSE =
        scopes("framelessGetCoarse", CD_Object, CLOSURE, CD_int, CD_int, CD_int);
    // The name read of a frameless entry at the coarse level. Each class has its own copy.
    static final MethodTypeDesc NAME_GET =
        MethodTypeDesc.of(CD_Object, REALM, CLOSURE, CD_int, CD_int, CD_int);
    static final ClassDesc NAME_HIT = descriptor(NameHit.class);
    static final ClassDesc ENVIRONMENT_CLASS = descriptor(Environment.class);
    static final ClassDesc BINDING_CELL = descriptor(BindingCell.class);
    static final ClassDesc LAZY_BINDING = descriptor(LazyBinding.class);
    static final Target BINDING_EPOCH = scopes("bindingEpoch", CD_long);
    static final Target FRAMELESS_THIS =
        realm("framelessThis", CD_Object, ACTIVATION, CD_Object, CD_boolean, CD_int);
    static final Target FRAMELESS_THIS_COARSE =
        realm("framelessThisCoarse", CD_Object, CD_Object, CD_boolean);
    static final Target FRAMELESS_LITERAL =
        withRealm(OBJECT_OPS, "framelessLiteral", CD_Object, ACTIVATION, CD_int);
    static final Target FRAMELESS_DEFINE =
        withRealm(
            OBJECT_OPS,
            "framelessDefine",
            CD_void,
            ACTIVATION,
            CD_Object,
            CD_Object,
            CD_Object,
            CD_int);
    static final Target FRAMELESS_APPEND =
        withRealm(OBJECT_OPS, "framelessAppend", CD_void, ACTIVATION, CD_Object, CD_Object, CD_int);
    static final Target ARGUMENTS_OBJECT =
        realm("framelessArguments", CD_Object, CLOSURE, CD_Object.arrayType());
    static final Target APPLIES_THROUGH = realm("appliesThrough", CD_boolean, CD_Object);
    static final Target ARGUMENT = support("argument", CD_Object, CD_Object.arrayType(), CD_int);
    static final Target MATERIALIZE =
        handover("materialize", FRAME, CODE, ACTIVATION, CD_Object, CD_int, CD_int, CD_int);
    static final Target FINISH_FRAMELESS =
        handover("finishFrameless", CD_Object, FRAME, CD_boolean);
    static final Target FINISH_FRAMELESS_EXACT =
        handover("finishFramelessExact", CD_Object, FRAME, CD_boolean);
    static final Target SUSPEND = handover("suspend", CD_Object, FRAME);
    static final Target CARRY = handover("carry", CD_Object.arrayType(), CD_int, CD_int, CD_int);
    static final Target CARRIED_OBJECTS = handover("carriedObjects", CD_Object.arrayType());
    static final Target CARRIED_NUMBERS = handover("carriedNumbers", CD_double.arrayType());
    static final Target CARRIED_TARGET = handover("carriedTarget", CD_int);
    static final Target ADOPT = handover("adopt", CD_void, FRAME, CD_int);
    static final Target ADOPT_FRAMELESS = handover("adoptFrameless", CD_Object, FRAME, CD_int);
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
    static final Target TAIL_REPLACES = support("tailReplaces", CD_boolean, FRAME);
    static final Target TAIL_RETURNED = support("tailReturned", CD_void, REALM, FRAME, CD_Object);
    static final Target ENVIRONMENT = support("environment", CD_Object, FRAME);
    static final Target LEAVE_SCOPE = support("leave", CD_void, FRAME);
    static final Target EXIT_SCOPE = support("exitLoop", CD_void, FRAME, CD_Object);
    static final Target BOX = support("box", CD_Double, CD_double);
    static final Target UNINITIALIZED = support("uninitialized", CD_void, CD_String);
    static final Target CONSTANT = support("constant", CD_void, CD_String);
    static final Target TRUTH = support("truth", CD_boolean, CD_Object);
    static final Target TYPE_OF = support("typeOf", CD_String, CD_Object);
    static final Target TRUTH_NUMBER = support("truth", CD_boolean, CD_double);
    static final Target STRICT_EQUALS = support("strictEquals", CD_boolean, CD_Object, CD_Object);
    static final Target LOOSE_EQUALITY = support("looseEquality", CD_int, CD_Object, CD_Object);
    static final Target LOOSE_EQUALS = support("looseEquals", CD_boolean, CD_Object, CD_Object);
    static final Target NULLISH = support("nullish", CD_boolean, CD_Object);
    static final ClassDesc OPERATORS = descriptor(Operators.class);
    static final Target POW = support("pow", CD_double, CD_double, CD_double);
    static final Target REMAINDER = support("remainder", CD_double, CD_double, CD_double);
    static final Target AND = support("and", CD_double, CD_double, CD_double);
    static final Target OR = support("or", CD_double, CD_double, CD_double);
    static final Target XOR = support("xor", CD_double, CD_double, CD_double);
    static final Target SHL = support("shl", CD_double, CD_double, CD_double);
    static final Target SAR = support("sar", CD_double, CD_double, CD_double);
    static final Target SHR = support("shr", CD_double, CD_double, CD_double);

    // The method of a binary operator on any values.
    static Target operator(Operator op) {
      String name =
          switch (op) {
            case ADD -> "add";
            case SUBTRACT -> "subtract";
            case MULTIPLY -> "multiply";
            case DIVIDE -> "divide";
            case REMAINDER -> "remainder";
            case POWER -> "power";
            case AND -> "and";
            case OR -> "or";
            case XOR -> "xor";
            case SHIFT_LEFT -> "shiftLeft";
            case SHIFT_RIGHT -> "shiftRight";
            case SHIFT_RIGHT_UNSIGNED -> "shiftRightUnsigned";
            case LESS -> "less";
            case LESS_EQUAL -> "lessEqual";
            case GREATER -> "greater";
            case GREATER_EQUAL -> "greaterEqual";
            case LOOSE_EQUALS -> "looseEquals";
            case LOOSE_NOT_EQUALS -> "looseNotEquals";
            case STRICT_EQUALS -> "strictEquals";
            case STRICT_NOT_EQUALS -> "strictNotEquals";
            case IN -> "in";
            case INSTANCEOF -> "instanceOf";
            default -> throw new AssertionError(op);
          };
      return new Target(
          Opcode.INVOKESTATIC, OPERATORS, name, MethodTypeDesc.of(CD_Object, CD_Object, CD_Object));
    }

    private static Target realm(String name, ClassDesc result, ClassDesc... params) {
      return new Target(Opcode.INVOKEVIRTUAL, REALM, name, MethodTypeDesc.of(result, params));
    }

    private static Target steps(String name, ClassDesc result, ClassDesc... params) {
      return withRealm(STEPS, name, result, params);
    }

    private static Target handover(String name, ClassDesc result, ClassDesc... params) {
      return withRealm(HANDOVER, name, result, params);
    }

    private static Target tiers(String name, ClassDesc result, ClassDesc... params) {
      return withRealm(descriptor(Tiers.class), name, result, params);
    }

    private static Target scopes(String name, ClassDesc result, ClassDesc... params) {
      return withRealm(SCOPES, name, result, params);
    }

    // A static method that takes the realm first, as a realm method takes it as receiver.
    private static Target withRealm(
        ClassDesc owner, String name, ClassDesc result, ClassDesc... params) {
      var types = new ClassDesc[params.length + 1];
      types[0] = REALM;
      System.arraycopy(params, 0, types, 1, params.length);
      return new Target(Opcode.INVOKESTATIC, owner, name, MethodTypeDesc.of(result, types));
    }

    private static Target support(String name, ClassDesc result, ClassDesc... params) {
      return new Target(Opcode.INVOKESTATIC, SUPPORT, name, MethodTypeDesc.of(result, params));
    }
  }
}
