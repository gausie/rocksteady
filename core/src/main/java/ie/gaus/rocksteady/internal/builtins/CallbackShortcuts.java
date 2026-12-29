package ie.gaus.rocksteady.internal.builtins;

import static ie.gaus.rocksteady.internal.runtime.Values.EMPTY;

import ie.gaus.rocksteady.ExecutionMode;
import ie.gaus.rocksteady.internal.bytecode.CompiledBody;
import ie.gaus.rocksteady.internal.ir.Instructions.Code;
import ie.gaus.rocksteady.internal.ir.Instructions.Op;
import ie.gaus.rocksteady.internal.ir.Operator;
import ie.gaus.rocksteady.internal.runtime.Functions.Builtin;
import ie.gaus.rocksteady.internal.runtime.Functions.Closure;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import ie.gaus.rocksteady.internal.runtime.Steps;
import java.util.List;

/**
 * What {@link Callback} does instead of its general entry, where that entry measured slower. Each
 * shortcut gives the rows that keep it, from microBench with three forks: remove one when its rows
 * hold without it. A skipped call is charged the steps of the call it replaces, and only when the
 * slice covers them, so that budgets become empty at the same step either way.
 */
final class CallbackShortcuts {
  private CallbackShortcuts() {}

  /**
   * A callee that will keep needing a frame, such as one that assigns a captured variable, has no
   * frameless entry to take. From this call on it runs in one activation kept for the rest of the
   * built-in call, rather than a new one per call. Many predicates stop at the first element.
   * Without it, foreach (a callback adding to a captured total) went from 0.58 to 0.68 ms.
   */
  static final int REUSE_FROM_CALL = 2;

  /**
   * A comparator that only subtracts one parameter from the other, as in (a, b) => a - b, compares
   * two numbers without a call. Through the typed entry, sortdesc went from 0.66 to 0.83 ms, while
   * the sort row held. Returns 1 for a - b, -1 for b - a and 0 for anything else.
   */
  static int subtracting(RuntimeRealm realm, Closure c) {
    if (realm.execution() == ExecutionMode.BASELINE
        || c == null
        || c.code.async()
        || c.code.generator()
        || c.code.params().size() != 2) return 0;
    var code = c.code.instructions();
    if (code.size() != 5
        || code.get(0).op() != Op.LOCALS
        || code.get(1).op() != Op.MOVE
        || code.get(2).op() != Op.MOVE
        || code.get(3).op() != Op.BINARY
        || code.get(3).data() != Operator.SUBTRACT
        || code.get(4).op() != Op.RETURN) return 0;
    int base = code.get(0).left();
    var first = code.get(1);
    var second = code.get(2);
    var minus = code.get(3);
    if (minus.left() != first.dest()
        || minus.right() != second.dest()
        || first.dest() == second.dest()
        || code.get(4).left() != minus.dest()) return 0;
    if (first.left() == base && second.left() == base + 1) return 1;
    if (first.left() == base + 1 && second.left() == base) return -1;
    return 0;
  }

  /** The sign of x - y times the shape's, or Callback.DECLINED. */
  static int subtract(RuntimeRealm realm, Closure c, int shape, double x, double y) {
    return Steps.chargeCall(realm, c.code) ? (int) Math.signum(shape * (x - y)) : Callback.DECLINED;
  }

  /**
   * A callback of the shape x => x.method('literal'), for a string search method, answers for a
   * string without a call. The shape is judged once from this many calls with a string that
   * answered a boolean, and the judgement follows the body to every closure and realm. Without it,
   * strlit went from 0.67 to 2.04 ms: the general entry builds a frame for a method call on a
   * primitive. The same shape with a variable key was a net loss, so it takes the call.
   */
  static final int STRING_SAMPLES = 64;

  /** Whether calls of this closure can still take the string test or count towards one. */
  static boolean watchesStrings(RuntimeRealm realm, Closure c) {
    if (realm.execution() == ExecutionMode.BASELINE || c == null) return false;
    var body = CompiledBody.of(c.code);
    return body.stringTest() != null || body.stringSamples() < STRING_SAMPLES;
  }

  /** One call with a string that answered a boolean. */
  static void observe(Closure c) {
    Code code = c.code;
    CompiledBody body = CompiledBody.of(code);
    if (!body.sampleString(STRING_SAMPLES)) return;
    var ops = code.instructions();
    if (ops.size() != 6
        || code.params().size() != 1
        || code.usesArguments()
        || code.async()
        || code.generator()) return;
    var entry = ops.get(0);
    var receiver = ops.get(1);
    var property = ops.get(2);
    var arg = ops.get(3);
    var call = ops.get(4);
    var result = ops.get(5);
    if (entry.op() == Op.LOCALS
        && receiver.op() == Op.MOVE
        && receiver.left() == entry.left()
        && property.op() == Op.PROPERTY
        && property.data() instanceof String method
        && property.left() == receiver.dest()
        && property.right() == 0
        && arg.op() == Op.VALUE
        && arg.data() instanceof String key
        && call.op() == Op.CALL
        && call.left() == property.dest()
        && call.right() == receiver.dest()
        && call.data().equals(List.of(arg.dest()))
        && result.op() == Op.RETURN
        && result.left() == call.dest()) body.stringTest(new CompiledBody.StringTest(method, key));
  }

  /**
   * The answer for a string, or EMPTY having done nothing. The prototype's method is checked first,
   * so an accessor or a replaced method takes the call.
   */
  static Object stringTest(RuntimeRealm realm, Closure c, String value) {
    var test = CompiledBody.of(c.code).stringTest();
    if (test == null
        || !(realm.stringPrototype.properties.get(test.property()) instanceof Builtin method)
        || method.owner != realm
        || !test.property().equals(method.initialName)
        || !StringBuiltins.isSearch(method)
        || !Steps.chargeCall(realm, c.code)) return EMPTY;
    return realm.callbackBoundary(() -> method.body.apply(value, new Object[] {test.argument()}));
  }
}
