package ie.gaus.rocksteady.internal.compiler;

import ie.gaus.rocksteady.internal.ir.Instructions;
import ie.gaus.rocksteady.internal.ir.Instructions.Instruction;
import ie.gaus.rocksteady.internal.ir.Instructions.Op;
import java.util.*;

/**
 * Where the binding that a name resolves to can change while an expression runs. There the compiler
 * must resolve the name once and keep the reference, as the spec does.
 *
 * <p>Two things make a name dynamic. A with statement puts an object in the scope chain, and its
 * properties can appear or disappear at any time. The parser knows this when it parses the code. A
 * sloppy direct eval can add a var to its function's scope, or delete one that an eval added. The
 * parser knows this only when it gets to the eval. The compiler can compile an assignment, compound
 * assignment, update or destructuring target before then, in that function or in a function inside
 * it. Such a target uses the static form. The parser then compiles the source again with marks on
 * those functions from the start. This occurs only for code with a sloppy direct eval in a
 * function, so other code pays nothing.
 *
 * <p>A name that the function itself declares cannot change, except directly in a with body, for
 * the vars of eval code (an eval can delete them), and for parameters that a body var scope of
 * their own can shadow.
 */
final class DynamicNames {
  // Where the sloppy functions with a direct eval start, from the previous compilation.
  private final Set<Integer> evalFunctions;
  private final Set<Integer> found = new HashSet<>();

  DynamicNames(Set<Integer> evalFunctions) {
    this.evalFunctions = evalFunctions;
  }

  /** Marks a function that starts at {@code start} with what it inherits from its parent. */
  void nested(InstructionBuilder parent, InstructionBuilder child, int start) {
    child.start = start;
    child.parent = parent;
    child.inWith = parent.inWith || parent.withDepth > 0;
    child.evalNames = parent.evalNames || evalFunctions.contains(start);
  }

  /** Records a direct eval in sloppy code that can add vars to the function's own scope. */
  void directEval(InstructionBuilder builder, boolean strict) {
    if (strict) return;
    builder.directEval = true;
    builder.evalNames = true;
  }

  /** Whether {@code builder} declares {@code id} in a way that nothing can change. */
  static boolean stable(
      InstructionBuilder builder, Map<String, ?> scope, String id, boolean deletableVars) {
    if (builder.withDepth > 0) return false;
    return builder.vars.contains(id) && !deletableVars
        || builder.params.contains(id) && !builder.nonSimple
        || scope != null && scope.containsKey(id);
  }

  /**
   * Whether the compiler must resolve a reference to a name that {@code builder} does not declare
   * once. If not, the compiler uses the static form, and this records that a later eval would make
   * it wrong.
   */
  boolean dynamic(InstructionBuilder builder) {
    if (builder.withDepth > 0 || builder.inWith || builder.evalNames) return true;
    builder.staticReferences = true;
    return false;
  }

  /** Whether code in {@code builder} can find a name in the object of a with statement. */
  static boolean withObject(InstructionBuilder builder) {
    return builder.withDepth > 0 || builder.inWith;
  }

  /**
   * The compiler calls this when a function is complete. It marks a function with a sloppy direct
   * eval and a static reference in it for the next compilation. Other functions give their static
   * references to the enclosing function.
   */
  void finished(InstructionBuilder builder) {
    if (builder.directEval) {
      if (builder.staticReferences) found.add(builder.start);
    } else if (builder.parent != null && builder.staticReferences)
      builder.parent.staticReferences = true;
  }

  /**
   * The functions to mark in a new compilation, or null if this one is correct. A second
   * compilation marks them all, so it is always correct.
   */
  Set<Integer> recompile() {
    return found.isEmpty() || !evalFunctions.isEmpty() ? null : Set.copyOf(found);
  }

  /**
   * Makes the plain reads of strict code that can see a with object honour strictness. Such a read
   * throws if the property disappeared during the search. A sloppy read gives undefined, and that
   * is what GET does, so other code keeps GET.
   */
  static void strictReads(InstructionBuilder builder, BitSet strictPcs) {
    if (!builder.inWith && !builder.hasWith) return;
    var code = builder.instructions;
    for (int pc = 0; pc < code.size(); pc++) {
      if (!builder.strict && (strictPcs == null || !strictPcs.get(pc))) continue;
      var ins = code.get(pc);
      int mode;
      if (ins.op() == Op.GET) mode = Instructions.RESOLVED_VALUE;
      else if (ins.op() == Op.TYPE_NAME) mode = Instructions.RESOLVED_TYPE;
      else continue;
      code.set(
          pc, new Instruction(Op.GET_RESOLVED, ins.dest(), -1, mode, ins.data(), ins.offset()));
    }
  }
}
