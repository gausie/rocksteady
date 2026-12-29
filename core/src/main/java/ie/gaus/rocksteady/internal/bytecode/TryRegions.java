package ie.gaus.rocksteady.internal.bytecode;

import static ie.gaus.rocksteady.internal.bytecode.Body.target;

import ie.gaus.rocksteady.internal.ir.Instructions.Handler;
import ie.gaus.rocksteady.internal.ir.Instructions.Op;
import java.util.*;

/**
 * The try statements of a body. The type flow does not change them, so both of its passes share one
 * copy.
 */
final class TryRegions {
  private final Body body;
  // For each instruction inside a try statement: where a throw can land (catch and finally
  // blocks). Also each place where a completion that leaves a block can send control. Null
  // outside any try.
  // Instructions with the same targets share one array.
  final int[][] guards, transfers;
  // The innermost try around each instruction, by the pc of its TRY.
  private final int[] innermost;

  TryRegions(Body body) {
    this.body = body;
    var ops = body.ops;
    int n = body.n;
    guards = new int[n][];
    transfers = new int[n][];
    innermost = new int[n];
    BitSet exits = new BitSet();
    for (var i : ops) if (i.op() == Op.EXIT_LOOP && i.right() != 0) exits.set(target(i));
    exits.set(n);
    List<List<Integer>> around = new ArrayList<>();
    for (int pc = 0; pc < n; pc++) around.add(null);
    for (int t = 0; t < n; t++) {
      if (ops.get(t).op() != Op.TRY || !(ops.get(t).data() instanceof Handler h)) continue;
      for (int pc = t + 1; pc < h.end() && pc < n; pc++) {
        if (around.get(pc) == null) around.set(pc, new ArrayList<>());
        around.get(pc).add(t);
        innermost[pc] = t;
      }
    }
    Map<BitSet, int[]> shared = new HashMap<>();
    for (int pc = 0; pc < n; pc++) {
      if (around.get(pc) == null) continue;
      BitSet caught = new BitSet(), moved = (BitSet) exits.clone();
      for (int t : around.get(pc)) {
        var h = (Handler) ops.get(t).data();
        if (h.catcher() >= 0) caught.set(h.catcher());
        if (h.cleanup() >= 0) caught.set(h.cleanup());
        moved.set(h.end());
      }
      moved.or(caught);
      guards[pc] = shared.computeIfAbsent(caught, b -> b.stream().toArray());
      transfers[pc] = shared.computeIfAbsent(moved, b -> b.stream().toArray());
    }
  }

  // Completions that leave a try block go wherever the runtime sends them when it unwinds.
  boolean dynamic(int pc) {
    var i = body.ops.get(pc);
    return switch (i.op()) {
      case COMPLETE, RESUME -> true;
      case RETURN -> guards[pc] != null;
      case EXIT_LOOP -> i.right() != 0;
      default -> false;
    };
  }

  // Where a dynamic completion goes when it does not reach its usual target.
  int expected(int pc) {
    var i = body.ops.get(pc);
    return switch (i.op()) {
      case COMPLETE -> {
        var h = (Handler) body.ops.get(innermost[pc]).data();
        yield h.cleanup() >= 0 ? h.cleanup() : h.end();
      }
      case RESUME -> pc + 1;
      case RETURN -> body.n;
      default -> target(i);
    };
  }
}
