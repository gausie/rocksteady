package ie.gaus.rocksteady.internal.bytecode;

import ie.gaus.rocksteady.internal.compiler.Instructions.Code;
import ie.gaus.rocksteady.internal.compiler.Instructions.Instruction;
import ie.gaus.rocksteady.internal.compiler.Instructions.Op;
import java.util.BitSet;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/// The targets of jumps back where the coarse level charges a loop iteration. Baseline code and
/// optimized code charge at the same jumps, so each mode charges the same steps.
///
/// A jump back does not take a step if the code at its target goes without a branch to an
/// unconditional jump back, because that jump takes the step. Thus the step of a `for` loop is at
/// the jump to the test, and not also at the jump to the update. Each path that goes round a loop
/// takes at least one step.
final class LoopHeads {
  private LoopHeads() {}

  // The targets for a body. CompiledBody.loopHeads keeps them.
  static BitSet of(Code code) {
    var ops = code.instructions();
    BitSet heads = new BitSet();
    for (int pc = 0; pc < ops.size(); pc++) {
      var i = ops.get(pc);
      if (JUMPS.contains(i.op()) && (Integer) i.data() <= pc) heads.set((Integer) i.data());
    }
    for (int t = heads.nextSetBit(0); t >= 0; t = heads.nextSetBit(t + 1))
      if (!takesStep(ops, t)) heads.clear(t);
    return heads;
  }

  private static final Set<Op> JUMPS =
      EnumSet.of(Op.JUMP, Op.TRUE, Op.FALSE, Op.OPTIONAL, Op.PRESENT, Op.NEXT, Op.EXIT_LOOP);
  // Instructions after which the next instruction is possibly not the one that follows.
  private static final Set<Op> BRANCHES =
      EnumSet.of(
          Op.TRUE,
          Op.FALSE,
          Op.OPTIONAL,
          Op.PRESENT,
          Op.NEXT,
          Op.EXIT_LOOP,
          Op.RETURN,
          Op.THROW,
          Op.YIELD,
          Op.COMPLETE,
          Op.RESUME);

  // Whether a jump back to t takes a step. It does not if the path from t goes to a jump back
  // that takes one. A chain of such paths that comes back on itself is a loop with no other
  // step, so each jump in it takes one.
  private static boolean takesStep(List<Instruction> ops, int t) {
    BitSet seen = new BitSet();
    for (int at = t; ; ) {
      seen.set(at);
      int back = backAfter(ops, at);
      if (back < 0) return at == t;
      at = (Integer) ops.get(back).data();
      if (seen.get(at)) return true;
    }
  }

  // The unconditional jump back that the code at pc goes to without a branch, or -1.
  private static int backAfter(List<Instruction> ops, int pc) {
    while (pc < ops.size()) {
      var i = ops.get(pc);
      if (i.op() == Op.JUMP) {
        int target = (Integer) i.data();
        if (target <= pc) return pc;
        pc = target;
      } else if (BRANCHES.contains(i.op())) return -1;
      else pc++;
    }
    return -1;
  }
}
