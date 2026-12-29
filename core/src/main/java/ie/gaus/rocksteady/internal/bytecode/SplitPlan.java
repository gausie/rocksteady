package ie.gaus.rocksteady.internal.bytecode;

import static ie.gaus.rocksteady.internal.bytecode.Body.*;

import java.util.*;

/**
 * The parts of a framed entry that is too large for the JIT. Each part is a range of instructions
 * that starts at a block, so no charge of the step budget covers two parts. A part keeps a loop
 * whole if the loop fits, because each jump to another part uses the frame.
 */
final class SplitPlan {
  // The first instruction of each part, then the number of instructions.
  final int[] bounds;
  // The instructions where a part can start: the start of each part after the first, and each
  // target of a jump from one part to another.
  final BitSet cuts = new BitSet();

  private SplitPlan(int[] bounds) {
    this.bounds = bounds;
  }

  int parts() {
    return bounds.length - 1;
  }

  /// The instructions that the framed code for the instruction at pc jumps to in the same method.
  /// It can include some that the code does not jump to.
  static int[] jumps(Body body, TypeFlow flow, int pc) {
    var i = body.ops.get(pc);
    int to =
        switch (i.op()) {
          case JUMP, TRUE, FALSE, OPTIONAL, PRESENT, EXIT_LOOP, NEXT -> target(i);
          default ->
              flow.handling(pc) == Handling.HELPER && flow.regions.dynamic(pc)
                  ? flow.regions.expected(pc)
                  : -1;
        };
    return to < 0 ? new int[] {pc + 1} : new int[] {pc + 1, to};
  }

  /// Parts of at most budget bytes, or null if a block alone is larger.
  ///
  /// @param plan the storage plan of the framed entry as one method
  /// @param bytes the bytes of code for each instruction
  /// @param fixed the bytes that each part needs before its first instruction
  static SplitPlan of(
      Body body, TypeFlow flow, StoragePlan plan, int[] bytes, int fixed, int budget) {
    int n = body.n;
    // Loops: count the backward jumps over each point between two instructions.
    int[] depth = new int[n + 2];
    for (int pc = 0; pc < n; pc++)
      if (flow.reached(pc))
        for (int to : jumps(body, flow, pc))
          if (to <= pc) {
            depth[to + 1]++;
            depth[pc + 1]--;
          }
    for (int pc = 1; pc <= n; pc++) depth[pc] += depth[pc - 1];
    List<Integer> bounds = new ArrayList<>();
    bounds.add(0);
    int start = 0;
    while (true) {
      long size = fixed + cost(body, flow, plan, start);
      int best = -1, bestDepth = Integer.MAX_VALUE, fallback = -1, fallbackDepth = bestDepth;
      boolean last = false;
      for (int pc = start; ; pc++) {
        size += bytes[pc] + entryCost(plan, pc);
        int c = pc + 1;
        if (c == n) {
          last = size <= budget;
          break;
        }
        if (size + cost(body, flow, plan, c) > budget) break;
        if (!cut(body, flow, plan, c)) continue;
        // A part far below the budget makes more jumps between parts than it saves.
        if (size >= budget / 4) {
          if (depth[c] <= bestDepth) {
            best = c;
            bestDepth = depth[c];
          }
        } else if (depth[c] <= fallbackDepth) {
          fallback = c;
          fallbackDepth = depth[c];
        }
      }
      if (last) break;
      if (best < 0) best = fallback;
      if (best < 0) return null;
      bounds.add(best);
      start = best;
    }
    bounds.add(n);
    var split = new SplitPlan(bounds.stream().mapToInt(Integer::intValue).toArray());
    for (int k = 1; k < split.parts(); k++) split.cuts.set(split.bounds[k]);
    for (int pc = 0; pc < n; pc++)
      if (flow.reached(pc))
        for (int to : jumps(body, flow, pc))
          if (to < n && flow.reached(to) && split.part(to) != split.part(pc)) split.cuts.set(to);
    return split;
  }

  int part(int pc) {
    int k = Arrays.binarySearch(bounds, pc);
    return k >= 0 ? k : -k - 2;
  }

  // A part can start where a block starts, where no object kept in locals is live.
  private static boolean cut(Body body, TypeFlow flow, StoragePlan plan, int pc) {
    return plan.starts.get(pc) && flow.reached(pc) && flow.live(pc).nextSetBit(body.registers) < 0;
  }

  // The bytes of a case in each of a part's two switches on the pc.
  private static int entryCost(StoragePlan plan, int pc) {
    return plan.entries.get(pc) ? 16 : 0;
  }

  // An estimate of the code at a cut. The jump from the part before puts the unboxed registers
  // in the frame, and the part after loads them from the frame again.
  private static int cost(Body body, TypeFlow flow, StoragePlan plan, int pc) {
    if (pc == 0) return 0;
    int unboxed = 0;
    BitSet live = flow.live(pc);
    for (int r = live.nextSetBit(0); r >= 0 && r < body.registers; r = live.nextSetBit(r + 1))
      if (plan.storage[r] != 0) unboxed++;
    return 40 + 30 * unboxed;
  }
}
