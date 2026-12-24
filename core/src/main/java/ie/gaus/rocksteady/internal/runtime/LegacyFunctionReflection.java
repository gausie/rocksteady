package ie.gaus.rocksteady.internal.runtime;

import static ie.gaus.rocksteady.Engine.UNDEFINED;

import ie.gaus.rocksteady.internal.compiler.Instructions.Instruction;
import ie.gaus.rocksteady.internal.compiler.Instructions.Op;
import ie.gaus.rocksteady.internal.objects.ArgumentsObject;
import ie.gaus.rocksteady.internal.runtime.Functions.Closure;

/**
 * The legacy fn.caller and fn.arguments of a sloppy function, as the legacy function reflection
 * proposal (github.com/claudepache/es-legacy-function-reflection) gives them. Function.prototype
 * keeps the %ThrowTypeError% accessors that the spec requires, so other functions throw as before;
 * a property read of a sloppy function gets the values here instead.
 *
 * <p>The values come from the guest stack. Eval frames are skipped. A caller that is not a sloppy
 * function, such as strict code, a generator or a built-in, gives null. Strict code has tail calls:
 * a function that strict code calls in tail position takes the place of that code on the stack, so
 * its caller is the caller of the strict code.
 */
final class LegacyFunctionReflection {
  private LegacyFunctionReflection() {}

  /** Whether fn has the legacy properties: a plain sloppy function. */
  static boolean applies(Closure fn) {
    return !fn.code.strict()
        && !fn.code.arrow()
        && !fn.method
        && !fn.classConstructor
        && !fn.code.generator()
        && !fn.code.async();
  }

  /** Whether a read of key from fn gets a legacy value: fn has no own property for it. */
  static boolean reads(Closure fn, Object key) {
    return ("caller".equals(key) || "arguments".equals(key))
        && applies(fn)
        && !fn.properties.containsKey(key);
  }

  static Object caller(Activation from, Closure fn) {
    Activation active = active(from, fn);
    if (active == null) return null;
    Activation caller = up(active);
    while (caller != null
        && caller.callee == null
        && caller instanceof Frame f
        && f.evalCaller != null) caller = up(caller);
    return caller != null && caller.callee != null && applies(caller.callee) ? caller.callee : null;
  }

  static Object arguments(RuntimeRealm realm, Activation from, Closure fn) {
    Activation active = active(from, fn);
    if (active == null) return null;
    return ArgumentsObject.copy(realm, fn, arguments(active));
  }

  // The topmost call of fn.
  private static Activation active(Activation from, Closure fn) {
    for (Activation a = from; a != null; a = up(a)) if (a.callee == fn) return a;
    return null;
  }

  // Eval code runs in a nested trampoline, so its frame links to its caller apart.
  private static Activation up(Activation a) {
    if (a.caller != null) return a.caller;
    return a instanceof Frame f ? f.evalCaller : null;
  }

  // A frame from an ordinary call keeps its arguments. A frame that the optimizer made later has
  // only its parameters in registers, and a frameless call has none.
  private static Object[] arguments(Activation active) {
    if (!(active instanceof Frame f)) return new Object[0];
    if (f.args != null) return f.args;
    Instruction first = f.code.instructions().getFirst();
    if (first.op() != Op.LOCALS) return new Object[0];
    Object[] values = new Object[f.code.params().size()];
    for (int i = 0; i < values.length; i++) {
      Object value = f.regs[first.left() + i];
      values[i] = value == null || value == Values.EMPTY ? UNDEFINED : value;
    }
    return values;
  }
}
