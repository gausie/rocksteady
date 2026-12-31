package ie.gaus.rocksteady.internal.bytecode;

import ie.gaus.rocksteady.internal.ir.Instructions.Code;
import ie.gaus.rocksteady.internal.runtime.Activation;
import ie.gaus.rocksteady.internal.runtime.CallGuards;
import ie.gaus.rocksteady.internal.runtime.Calls;
import ie.gaus.rocksteady.internal.runtime.Construction;
import ie.gaus.rocksteady.internal.runtime.Handover;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import ie.gaus.rocksteady.internal.runtime.Steps;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.function.DoubleUnaryOperator;

/// The method handles from which FramelessSite builds its targets. The class finds each one once,
/// when the first site links.
final class SiteHandles {
  private SiteHandles() {}

  static final MethodHandle FRAMELESS,
      FRAMELESS_EXACT,
      CONSTRUCTIBLE_EXACT,
      MISS,
      LINKABLE,
      BUILTIN,
      SHORTCUT,
      CHAR_CODE,
      CHAR_CODE_BOXED,
      PUSH,
      POP,
      TEXT,
      TEXT_BOXED_END,
      TEXT_BOXED_START,
      FROM_CHAR_CODE,
      HOSTED_VALUE,
      HOST,
      UNARY,
      UNARY_CALL,
      UNARY_BOXED,
      TAIL_HOST,
      HOSTS,
      TAIL_HOSTS,
      HOST_CONSTRUCT,
      TAIL_CALLER,
      TAIL_CALLER_EXACT,
      CALL_STEP,
      CALL_STEP_EXACT,
      RECORDED_SHARED,
      LEAN,
      LEAN_CONSTRUCT,
      NEXT,
      BOXED,
      CONSTRUCTIBLE,
      BEGIN,
      FINISH,
      ABANDON,
      COUNT,
      THROUGH,
      APPLY_THROUGH,
      APPLY_ARGUMENTS,
      FIT,
      SELECT,
      RECORDED,
      ENTER_TAIL,
      TAIL_TAKEN,
      END_TAIL,
      END_TAIL_NUMBER,
      ENTER_RECORDED,
      END_RECORDED,
      END_RECORDED_NUMBER;

  static {
    try {
      var lookup = MethodHandles.lookup();
      FRAMELESS =
          lookup.findStatic(
              CallGuards.class,
              "frameless",
              MethodType.methodType(
                  boolean.class,
                  OptimizedCode.class,
                  Object.class,
                  RuntimeRealm.class,
                  Activation.class,
                  int.class,
                  int.class,
                  int.class));
      MISS =
          lookup.findVirtual(
              FramelessSite.class, "miss", MethodType.methodType(boolean.class, Object[].class));
      LINKABLE =
          lookup.findStatic(
              FramelessSite.class,
              "linkable",
              MethodType.methodType(boolean.class, int.class, Object.class, RuntimeRealm.class));
      BUILTIN =
          lookup.findStatic(
              BuiltinTargets.class, "builtin", MethodType.methodType(boolean.class, Object.class));
      SHORTCUT =
          lookup.findStatic(
              CallGuards.class,
              "shortcut",
              MethodType.methodType(boolean.class, byte.class, Object.class, RuntimeRealm.class));
      HOST =
          lookup.findStatic(
              BuiltinTargets.class,
              "host",
              MethodType.methodType(
                  Object.class,
                  Object.class,
                  RuntimeRealm.class,
                  Activation.class,
                  int.class,
                  int.class,
                  int.class,
                  Object.class,
                  Object.class));
      UNARY =
          lookup.findStatic(
              CallGuards.class,
              "unary",
              MethodType.methodType(
                  boolean.class,
                  DoubleUnaryOperator.class,
                  Object.class,
                  RuntimeRealm.class,
                  Activation.class,
                  int.class,
                  int.class,
                  int.class));
      UNARY_CALL =
          lookup.findStatic(
              BuiltinTargets.class,
              "unary",
              MethodType.methodType(
                  double.class,
                  DoubleUnaryOperator.class,
                  Object.class,
                  RuntimeRealm.class,
                  Activation.class,
                  int.class,
                  int.class,
                  int.class,
                  Object.class,
                  double.class));
      UNARY_BOXED =
          lookup.findStatic(
              BuiltinTargets.class,
              "unary",
              UNARY_CALL.type().changeParameterType(8, Object.class));
      TAIL_HOST = lookup.findStatic(BuiltinTargets.class, "tailHost", HOST.type());
      CHAR_CODE =
          lookup.findStatic(
              BuiltinTargets.class,
              "charCodeAt",
              HOST.type().changeReturnType(double.class).changeParameterType(7, double.class));
      CHAR_CODE_BOXED =
          lookup.findStatic(
              BuiltinTargets.class, "charCodeAt", HOST.type().changeReturnType(double.class));
      PUSH = lookup.findStatic(BuiltinTargets.class, "push", CHAR_CODE_BOXED.type());
      POP = lookup.findStatic(BuiltinTargets.class, "pop", HOST.type().dropParameterTypes(7, 8));
      MethodType text =
          HOST.type().appendParameterTypes(double.class).insertParameterTypes(0, byte.class);
      TEXT =
          lookup.findStatic(
              BuiltinTargets.class, "text", text.changeParameterType(8, double.class));
      TEXT_BOXED_END =
          lookup.findStatic(
              BuiltinTargets.class,
              "text",
              text.changeParameterType(8, double.class).changeParameterType(9, Object.class));
      TEXT_BOXED_START = lookup.findStatic(BuiltinTargets.class, "text", text);
      FROM_CHAR_CODE =
          lookup.findStatic(
              BuiltinTargets.class,
              "fromCharCode",
              HOST.type().changeParameterType(7, double.class));
      HOSTED_VALUE =
          lookup.findStatic(
              Calls.class,
              "hosted",
              MethodType.methodType(Object.class, Object.class, RuntimeRealm.class));
      HOSTS =
          lookup.findStatic(
              BuiltinTargets.class, "hosts", HOST.type().changeParameterType(7, Object[].class));
      TAIL_HOSTS = lookup.findStatic(BuiltinTargets.class, "tailHosts", HOSTS.type());
      HOST_CONSTRUCT = lookup.findStatic(BuiltinTargets.class, "hostConstruct", HOSTS.type());
      TAIL_CALLER =
          lookup.findStatic(
              Steps.class,
              "tailCaller",
              MethodType.methodType(
                  Activation.class, RuntimeRealm.class, Activation.class, int.class));
      NEXT =
          lookup.findStatic(
              FramelessSite.class, "next", MethodType.methodType(int.class, int.class));
      BOXED =
          lookup.findStatic(
              Handover.class,
              "boxed",
              MethodType.methodType(Object.class, RuntimeRealm.class, double.class));
      CONSTRUCTIBLE = lookup.findStatic(CallGuards.class, "constructible", FRAMELESS.type());
      FRAMELESS_EXACT = lookup.findStatic(CallGuards.class, "framelessExact", FRAMELESS.type());
      CONSTRUCTIBLE_EXACT =
          lookup.findStatic(CallGuards.class, "constructibleExact", FRAMELESS.type());
      BEGIN =
          lookup.findStatic(
              Construction.class,
              "begin",
              MethodType.methodType(Object.class, Object.class, RuntimeRealm.class, int.class));
      FINISH =
          lookup.findStatic(
              Construction.class,
              "finish",
              MethodType.methodType(
                  Object.class, Object.class, Object.class, Object.class, RuntimeRealm.class));
      ABANDON =
          lookup.findStatic(
              Construction.class,
              "abandon",
              MethodType.methodType(
                  Object.class, Throwable.class, Object.class, RuntimeRealm.class));
      COUNT =
          lookup.findStatic(
              FramelessSite.class,
              "count",
              MethodType.methodType(void.class, String.class, Object.class, RuntimeRealm.class));
      THROUGH =
          lookup.findStatic(
              CallGuards.class,
              "callsThrough",
              FRAMELESS.type().changeParameterType(0, byte.class));
      APPLY_THROUGH =
          lookup.findStatic(
              BuiltinTargets.class,
              "applyThrough",
              HOST.type()
                  .insertParameterTypes(0, MethodHandle.class)
                  .appendParameterTypes(Object.class));
      APPLY_ARGUMENTS =
          lookup.findStatic(
              BuiltinTargets.class,
              "applyArguments",
              APPLY_THROUGH.type().changeParameterType(9, Object[].class));
      FIT =
          lookup.findStatic(
              FramelessSite.class,
              "fit",
              MethodType.methodType(Object[].class, Object[].class, int.class));
      SELECT =
          lookup.findStatic(
              FramelessSite.class,
              "select",
              MethodType.methodType(
                      MethodHandle.class, MethodHandle.class, int.class, boolean.class)
                  .appendParameterTypes(FRAMELESS.type().dropParameterTypes(0, 1).parameterList()));
      RECORDED =
          lookup.findStatic(
              CallGuards.class,
              "recorded",
              FRAMELESS
                  .type()
                  .changeParameterType(0, Code.class)
                  .insertParameterTypes(1, boolean.class));
      TAIL_TAKEN = lookup.findStatic(Steps.class, "tailCallerTaken", TAIL_CALLER.type());
      RECORDED_SHARED =
          lookup.findStatic(
              CallGuards.class,
              "recordedShared",
              FRAMELESS.type().insertParameterTypes(1, boolean.class));
      CALL_STEP =
          lookup.findStatic(
              Steps.class,
              "callStep",
              MethodType.methodType(void.class, RuntimeRealm.class, Activation.class, int.class));
      CALL_STEP_EXACT = lookup.findStatic(Steps.class, "callStepExact", CALL_STEP.type());
      TAIL_CALLER_EXACT = lookup.findStatic(Steps.class, "tailCallerExact", TAIL_CALLER.type());
      // The test takes no caller and no pc, so the guard drops them.
      LEAN =
          MethodHandles.dropArguments(
              lookup.findStatic(
                  CallGuards.class,
                  "lean",
                  FRAMELESS
                      .type()
                      .changeParameterType(0, Code.class)
                      .dropParameterTypes(CallProtocol.F_CALLER + 1, CallProtocol.F_PC + 2)),
              CallProtocol.F_CALLER + 1,
              Activation.class,
              int.class);
      LEAN_CONSTRUCT =
          lookup.findStatic(
              CallGuards.class,
              "leanConstructible",
              FRAMELESS.type().changeParameterType(0, Code.class));
      ENTER_TAIL =
          lookup.findStatic(
              FramelessSite.class,
              "enterTail",
              MethodType.methodType(
                  int.class,
                  Object.class,
                  RuntimeRealm.class,
                  Activation.class,
                  int.class,
                  int.class));
      END_TAIL =
          lookup.findStatic(
              FramelessSite.class,
              "endTail",
              MethodType.methodType(
                  Object.class,
                  Throwable.class,
                  Object.class,
                  int.class,
                  Object.class,
                  RuntimeRealm.class,
                  Activation.class));
      END_TAIL_NUMBER =
          lookup.findStatic(
              FramelessSite.class,
              "endTail",
              MethodType.methodType(
                  double.class,
                  Throwable.class,
                  double.class,
                  int.class,
                  Object.class,
                  RuntimeRealm.class,
                  Activation.class));
      ENTER_RECORDED =
          lookup.findStatic(
              FramelessSite.class,
              "enterRecorded",
              MethodType.methodType(
                  int.class,
                  Object.class,
                  RuntimeRealm.class,
                  Activation.class,
                  int.class,
                  int.class));
      END_RECORDED =
          lookup.findStatic(
              FramelessSite.class,
              "endRecorded",
              MethodType.methodType(
                  Object.class,
                  Throwable.class,
                  Object.class,
                  int.class,
                  Object.class,
                  RuntimeRealm.class));
      END_RECORDED_NUMBER =
          lookup.findStatic(
              FramelessSite.class,
              "endRecorded",
              MethodType.methodType(
                  double.class,
                  Throwable.class,
                  double.class,
                  int.class,
                  Object.class,
                  RuntimeRealm.class));
    } catch (ReflectiveOperationException e) {
      throw new ExceptionInInitializerError(e);
    }
  }
}
