package ie.gaus.rocksteady.internal.bytecode;

import static ie.gaus.rocksteady.internal.bytecode.SiteHandles.BUILTIN;

import ie.gaus.rocksteady.internal.runtime.Activation;
import ie.gaus.rocksteady.internal.runtime.Calls;
import ie.gaus.rocksteady.internal.runtime.Functions.Builtin;
import ie.gaus.rocksteady.internal.runtime.Handover;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import ie.gaus.rocksteady.internal.runtime.Steps;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.util.function.DoubleUnaryOperator;

/// The built-ins that a frameless call site calls itself. Each adapter takes the prefix of the
/// site, then the arguments, and answers DECLINED before it does anything for a callee that the
/// caller must call the usual way.
final class BuiltinTargets {
  private BuiltinTargets() {}

  static boolean builtin(Object fn) {
    return fn instanceof Builtin;
  }

  // The call of a built-in that the site makes itself, behind a test. Any other callee declines
  // before the site collects the arguments.
  static MethodHandle builtinsOnly(MethodHandle host) {
    return MethodHandles.guardWithTest(
        BUILTIN,
        host,
        MethodHandles.dropArguments(
            MethodHandles.constant(Object.class, RuntimeRealm.DECLINED),
            0,
            host.type().parameterList()));
  }

  static double charCodeAt(
      Object fn,
      RuntimeRealm realm,
      Activation caller,
      int pc,
      int depth,
      int nesting,
      Object receiver,
      double x) {
    return Calls.charCodeAt(realm, caller, fn, receiver, x, pc);
  }

  static double charCodeAt(
      Object fn,
      RuntimeRealm realm,
      Activation caller,
      int pc,
      int depth,
      int nesting,
      Object receiver,
      Object arg) {
    return Calls.charCodeAt(realm, caller, fn, receiver, arg, pc);
  }

  // slice, substring or substr with the numbers that the site passes unboxed.
  static Object text(
      byte kind,
      Object fn,
      RuntimeRealm realm,
      Activation caller,
      int pc,
      int depth,
      int nesting,
      Object receiver,
      double x,
      double y) {
    return Calls.text(realm, caller, fn, kind, receiver, x, y, pc);
  }

  static Object text(
      byte kind,
      Object fn,
      RuntimeRealm realm,
      Activation caller,
      int pc,
      int depth,
      int nesting,
      Object receiver,
      double x,
      Object y) {
    return Calls.text(realm, caller, fn, kind, receiver, x, y, pc);
  }

  static Object text(
      byte kind,
      Object fn,
      RuntimeRealm realm,
      Activation caller,
      int pc,
      int depth,
      int nesting,
      Object receiver,
      Object x,
      double y) {
    return Calls.text(realm, caller, fn, kind, receiver, x, y, pc);
  }

  static Object fromCharCode(
      Object fn,
      RuntimeRealm realm,
      Activation caller,
      int pc,
      int depth,
      int nesting,
      Object receiver,
      double x) {
    return Calls.fromCharCode(realm, caller, x, pc);
  }

  static double push(
      Object fn,
      RuntimeRealm realm,
      Activation caller,
      int pc,
      int depth,
      int nesting,
      Object receiver,
      Object arg) {
    return Calls.push(realm, caller, fn, receiver, arg, pc);
  }

  static Object pop(
      Object fn,
      RuntimeRealm realm,
      Activation caller,
      int pc,
      int depth,
      int nesting,
      Object receiver) {
    return Calls.pop(realm, caller, fn, receiver, pc);
  }

  // f.apply(self, list) as a call of f through a site that takes the arguments in an array. The
  // steps that apply takes for the list come first, and the realm refunds them if f declines.
  static Object applyThrough(
      MethodHandle site,
      Object fn,
      RuntimeRealm realm,
      Activation caller,
      int pc,
      int depth,
      int nesting,
      Object receiver,
      Object self,
      Object list)
      throws Throwable {
    Object[] args = Steps.appliedQuickly(realm, list);
    if (args == null) return RuntimeRealm.DECLINED;
    Object value =
        (Object) site.invokeExact(receiver, realm, caller, pc, depth, nesting, self, args);
    if (value == RuntimeRealm.DECLINED) Steps.refund(realm, args.length);
    return value;
  }

  // applyThrough with the arguments of the caller in place of its arguments object, which the
  // caller did not make. The steps are those that apply takes for that object.
  static Object applyArguments(
      MethodHandle site,
      Object fn,
      RuntimeRealm realm,
      Activation caller,
      int pc,
      int depth,
      int nesting,
      Object receiver,
      Object self,
      Object[] list)
      throws Throwable {
    Object[] args = Steps.appliedArguments(realm, list);
    if (args == null) return RuntimeRealm.DECLINED;
    Object value =
        (Object) site.invokeExact(receiver, realm, caller, pc, depth, nesting, self, args);
    if (value == RuntimeRealm.DECLINED) Steps.refund(realm, args.length);
    return value;
  }

  // A built-in that takes one argument, called as the caller would call it with a frame.
  static Object host(
      Object fn,
      RuntimeRealm realm,
      Activation caller,
      int pc,
      int depth,
      int nesting,
      Object receiver,
      Object arg) {
    return Calls.hostCall(realm, caller, fn, receiver, arg, pc);
  }

  // A built-in of one number, called with one.
  static double unary(
      DoubleUnaryOperator operation,
      Object fn,
      RuntimeRealm realm,
      Activation caller,
      int pc,
      int depth,
      int nesting,
      Object receiver,
      double x) {
    return Calls.callUnary(realm, operation, caller, pc, x);
  }

  // The same with the argument boxed, which is usually a number.
  static double unary(
      DoubleUnaryOperator operation,
      Object fn,
      RuntimeRealm realm,
      Activation caller,
      int pc,
      int depth,
      int nesting,
      Object receiver,
      Object arg) {
    return arg instanceof Double x
        ? Calls.callUnary(realm, operation, caller, pc, x)
        : Handover.pass(realm, Calls.hostCall(realm, caller, fn, receiver, arg, pc));
  }

  // The same in tail position. A built-in has no frame to take the caller's place, so the caller
  // continues to its return with the value.
  static Object tailHost(
      Object fn,
      RuntimeRealm realm,
      Activation caller,
      int pc,
      int depth,
      int nesting,
      Object receiver,
      Object arg) {
    return Calls.tailHostCall(realm, caller, fn, receiver, arg, pc);
  }

  // A built-in with a different number of arguments, which the site collects into an array.
  static Object hosts(
      Object fn,
      RuntimeRealm realm,
      Activation caller,
      int pc,
      int depth,
      int nesting,
      Object receiver,
      Object[] args) {
    return Calls.hostCall(realm, caller, fn, receiver, args, pc);
  }

  static Object hostConstruct(
      Object fn,
      RuntimeRealm realm,
      Activation caller,
      int pc,
      int depth,
      int nesting,
      Object receiver,
      Object[] args) {
    return Calls.hostConstruct(realm, caller, fn, args, pc);
  }

  static Object tailHosts(
      Object fn,
      RuntimeRealm realm,
      Activation caller,
      int pc,
      int depth,
      int nesting,
      Object receiver,
      Object[] args) {
    return Calls.tailHostCall(realm, caller, fn, receiver, args, pc);
  }
}
