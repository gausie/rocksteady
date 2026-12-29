package ie.gaus.rocksteady.internal.runtime;

import ie.gaus.rocksteady.internal.bytecode.CompiledBody;
import ie.gaus.rocksteady.internal.bytecode.OptimizedCode;
import ie.gaus.rocksteady.internal.ir.Instructions.Code;
import ie.gaus.rocksteady.internal.runtime.Functions.Builtin;
import ie.gaus.rocksteady.internal.runtime.Functions.Closure;
import ie.gaus.rocksteady.internal.runtime.Functions.NumericUnary;
import java.util.function.DoubleUnaryOperator;

/// The tests that a call site without a frame makes in front of its callee. The sites find them by
/// name through method handles, and the dispatch classes call them by name.
public final class CallGuards {
  private CallGuards() {}

  // The deepest caller that may still call: its callee is the last frame allowed.
  private static final int CALLER_DEPTH = Limits.GUEST_DEPTH - 1;

  // Whether a caller this deep may call on the JVM stack rather than through the trampoline.
  static boolean nests(int depth, int nesting) {
    return nesting < Limits.JVM_NESTING && depth <= CALLER_DEPTH;
  }

  // The test in front of each frameless callee at a call site. The callee must be a plain closure
  // of the realm and still have the code that this site linked. The guest and JVM stacks must have
  // room.
  public static boolean frameless(
      OptimizedCode expected,
      Object fn,
      RuntimeRealm realm,
      Activation caller,
      int pc,
      int depth,
      int nesting) {
    return fn instanceof Closure c
        && CompiledBody.of(c.code).frameless() == expected
        && c.owner == realm.leanSelf
        && !c.classConstructor
        && nests(depth, nesting);
  }

  // The same at the exact level. Each level has its own test, so that each test is as small as
  // the JIT needs to inline it.
  public static boolean framelessExact(
      OptimizedCode expected,
      Object fn,
      RuntimeRealm realm,
      Activation caller,
      int pc,
      int depth,
      int nesting) {
    return fn instanceof Closure c
        && CompiledBody.of(c.code).exactFrameless() == expected
        && c.owner == realm.leanSelf
        && !c.classConstructor
        && nests(depth, nesting);
  }

  // The test in front of a linked frameless callee. The callee must be a closure of the linked
  // body, and a realm of the usual form must own it. The guest and JVM stacks must have room. The
  // site does not link a class constructor, an arrow function for new or a body that runs other
  // code (see CompiledBody.linked). Thus the test does not examine those.
  // The test does not read the caller or the pc, so it does not take them. This makes each
  // callee of a dispatch method 2 bytes smaller (see SiteDispatch).
  public static boolean lean(Code expected, Object fn, RuntimeRealm realm, int depth, int nesting) {
    return fn instanceof Closure c
        && c.code == expected
        && c.owner == realm.leanSelf
        && nests(depth, nesting);
  }

  // The same for new, which also needs a closure that new can take as a plain function.
  public static boolean leanConstructible(
      Code expected,
      Object fn,
      RuntimeRealm realm,
      Activation caller,
      int pc,
      int depth,
      int nesting) {
    return fn instanceof Closure c
        && c.code == expected
        && c.owner == realm.leanSelf
        && nests(depth, nesting)
        && !c.method
        && c.initializers == null;
  }

  // recorded for a site that links one code for many bodies.
  public static boolean recordedShared(
      OptimizedCode expected,
      boolean construct,
      Object fn,
      RuntimeRealm realm,
      Activation caller,
      int pc,
      int depth,
      int nesting) {
    return fn instanceof Closure c
        && realm.methods(c.code).frameless() == expected
        && c.owner == realm.recordedSelf
        && !c.classConstructor
        && nests(depth, nesting)
        && (!construct || !c.method && c.initializers == null && !c.code.arrow());
  }

  // The test for a call that records its callee, in a realm that records stacks.
  public static boolean recorded(
      Code expected,
      boolean construct,
      Object fn,
      RuntimeRealm realm,
      Activation caller,
      int pc,
      int depth,
      int nesting) {
    return fn instanceof Closure c
        && c.code == expected
        && c.owner == realm.recordedSelf
        && nests(depth, nesting)
        && (!construct || !c.method && c.initializers == null);
  }

  // frameless for a callee of `new`, which constructFrame accepts without the steps a class
  // constructor or an initializer adds.
  public static boolean constructible(
      OptimizedCode expected,
      Object fn,
      RuntimeRealm realm,
      Activation caller,
      int pc,
      int depth,
      int nesting) {
    return frameless(expected, fn, realm, caller, pc, depth, nesting)
        && fn instanceof Closure c
        && !c.method
        && c.initializers == null
        && !c.code.arrow();
  }

  // The same at the exact level.
  public static boolean constructibleExact(
      OptimizedCode expected,
      Object fn,
      RuntimeRealm realm,
      Activation caller,
      int pc,
      int depth,
      int nesting) {
    return framelessExact(expected, fn, realm, caller, pc, depth, nesting)
        && fn instanceof Closure c
        && !c.method
        && c.initializers == null
        && !c.code.arrow();
  }

  // The test in front of a built-in with a shortcut (Builtin.shortcut) at a frameless call site.
  public static boolean shortcut(byte kind, Object fn, RuntimeRealm realm) {
    return fn instanceof Builtin b
        && b.shortcut == kind
        && b.owner == realm
        && realm.shadowPrototype == null;
  }

  // The test in front of a callee that RuntimeRealm.unaryTarget gives, at a frameless call site.
  public static boolean unary(
      DoubleUnaryOperator expected,
      Object fn,
      RuntimeRealm realm,
      Activation caller,
      int pc,
      int depth,
      int nesting) {
    return fn instanceof Builtin b
        && b.body instanceof NumericUnary unary
        && unary.operation() == expected
        && b.owner == realm
        && realm.shadowPrototype == null;
  }

  // The test in front of a callee that RuntimeRealm.callsThrough gives, at a frameless call site.
  public static boolean callsThrough(
      byte kind, Object fn, RuntimeRealm realm, Activation caller, int pc, int depth, int nesting) {
    return fn instanceof Builtin b
        && b.callsThrough == kind
        && b.owner == realm
        && realm.shadowPrototype == null;
  }
}
