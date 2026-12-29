package ie.gaus.rocksteady.internal.bytecode;

import static ie.gaus.rocksteady.internal.bytecode.Body.*;

import ie.gaus.rocksteady.internal.ir.Instructions.Op;
import java.util.*;

/**
 * The layout of the framed entry: where it can resume, the blocks it charges at once, and where
 * each register lives. A register whose values are all numbers or booleans gets an unboxed JVM
 * local. Every other register stays in the frame.
 */
final class StoragePlan {
  private final Body body;
  private final TypeFlow flow;
  // Entries: the start, after each call that may push a frame, each loop header and each place
  // where a frameless entry hands over.
  final BitSet entries = new BitSet();
  // Blocks: straight runs of native instructions charged at once.
  final BitSet starts = new BitSet();
  final byte[] storage; // 0 frame, D, B or LOCAL
  final int[] slot;
  final int tempD, tempO, tempF, tempC, tempL, tempX;
  // Whether generic code counts loop iterations to ask for specialized code.
  final boolean counting;
  // The step counting level. The exact level charges each block, and the coarse level charges
  // the jumps back to loopHeads.
  final boolean exact;
  final BitSet loopHeads;
  // The cache slot of each name read, write and reference.
  final int[] nameSites;
  final int names;

  /// @param cuts the starts of the parts of a split framed entry, and the targets of jumps from one
  ///   part to another, or null if the framed entry is one method
  StoragePlan(Body body, TypeFlow flow, FramelessPlan frameless, BitSet cuts, boolean exact) {
    this.body = body;
    this.flow = flow;
    this.exact = exact;
    loopHeads = CompiledBody.of(body.code).loopHeads(body.code);
    int n = body.n, width = flow.width;
    entries.set(0);
    for (int pc = 0; pc < n; pc++) {
      if (!flow.reached(pc)) continue;
      var i = body.ops.get(pc);
      var handling = flow.handling(pc);
      if (handling == Handling.HELPER
          && (CHILD.contains(i.op()) || i.op() == Op.YIELD)
          && flow.reached(pc + 1)) entries.set(pc + 1);
      // Handlers and completions leave this method and return through the frame.
      if (flow.guards(pc) != null)
        for (int to : flow.guards(pc)) if (flow.reached(to)) entries.set(to);
      if (handling == Handling.HELPER && flow.regions.dynamic(pc))
        for (int to : flow.transfers(pc)) if (to < n && flow.reached(to)) entries.set(to);
      if (handling == Handling.NATIVE
          && switch (i.op()) {
            case JUMP, TRUE, FALSE, OPTIONAL, PRESENT, EXIT_LOOP -> true;
            default -> false;
          }
          && target(i) <= pc
          && flow.reached(target(i))) entries.set(target(i));
    }
    entries.clear(n);
    if (frameless.handovers != null) entries.or(frameless.handovers);
    if (cuts != null) entries.or(cuts);

    starts.set(0);
    starts.or(entries);
    for (int pc = 0; pc < n; pc++) {
      if (!flow.reached(pc)) continue;
      var i = body.ops.get(pc);
      switch (flow.handling(pc)) {
        case HELPER, EXIT -> {
          starts.set(pc);
          starts.set(pc + 1);
        }
        case NATIVE -> {
          switch (i.op()) {
            case JUMP, TRUE, FALSE, OPTIONAL, PRESENT, EXIT_LOOP -> {
              starts.set(target(i));
              starts.set(pc + 1);
            }
            case RETURN -> starts.set(pc + 1);
            default -> {
              if (flow.impure(pc)) starts.set(pc + 1);
            }
          }
        }
      }
    }

    // Storage: a register is unboxed if every value that it holds is a number (or boolean) or a
    // constant that the code can rematerialize. Also, the state must be exact wherever the frame
    // needs it.
    int[] union = new int[width];
    for (int pc = 0; pc <= n; pc++)
      if (flow.reached(pc)) {
        int[] st = flow.state(pc);
        for (int r = 0; r < width; r++) union[r] |= st[r];
      }
    storage = new byte[width];
    for (int r = 0; r < width; r++) {
      if ((union[r] & ~(INIT | D | E | U)) == 0 && (union[r] & D) != 0) storage[r] = D;
      else if ((union[r] & ~(INIT | B | E | U)) == 0 && (union[r] & B) != 0) storage[r] = B;
    }
    visitFrameUses(
        (r, s) -> {
          if (storage[r] != 0 && Integer.bitCount(s) > 1) storage[r] = 0;
        });
    for (int r = body.registers; r < width; r++) if (storage[r] == 0) storage[r] = LOCAL;
    slot = new int[width];
    int next = 3;
    for (int r = 0; r < width; r++) {
      if (storage[r] == 0) continue;
      slot[r] = next;
      next += storage[r] == D ? 2 : 1;
    }
    tempD = next;
    tempO = next + 2;
    tempF = next + 3;
    tempC = next + 4;
    tempL = next + 5;
    tempX = next + 6;
    counting =
        body.params == 0
            && body.spec.isEmpty()
            && !OptimizingCompiler.numericUses(body.code).isEmpty();
    nameSites = new int[n];
    int count = 0;
    for (int pc = 0; pc < n; pc++) {
      var op = body.ops.get(pc).op();
      if (op == Op.GET || op == Op.SET || op == Op.RESOLVE) nameSites[pc] = count++;
    }
    names = count;
  }

  private interface Use {
    void at(int register, int state);
  }

  // Every point where a register's value must be in the frame or loaded in boxed form.
  private void visitFrameUses(Use use) {
    for (int pc = 0; pc < body.n; pc++) {
      int[] st = flow.state(pc);
      if (st == null) continue;
      var i = body.ops.get(pc);
      int a = i.left(), d = i.dest();
      BitSet live = flow.live(pc);
      if (throwsToHandler(pc)) flow.reach(flow.guards(pc)).stream().forEach(r -> use.at(r, st[r]));
      if (handsOverBlock(pc)) live.stream().forEach(r -> use.at(r, st[r]));
      switch (flow.handling(pc)) {
        case EXIT -> live.stream().forEach(r -> use.at(r, st[r]));
        case HELPER -> {
          body.reads(pc).stream().forEach(r -> use.at(r, st[r]));
          if (flow.regions.dynamic(pc))
            flow.reach(flow.transfers(pc)).stream().forEach(r -> use.at(r, st[r]));
          int[] out = flow.after(pc, st);
          if (out == null) break;
          if (CHILD.contains(i.op()) || i.op() == Op.YIELD)
            flow.suspended(pc).stream().forEach(r -> use.at(r, out[r]));
          if (flow.speculated(pc, st))
            minus(flow.live(pc + 1), d).stream().forEach(r -> use.at(r, out[r]));
        }
        case NATIVE -> {
          int kind = flow.virtual(pc);
          if (kind != 0) {
            if (kind == Virtualization.V_FIELD_DEFINE) {
              use.at(i.right(), st[i.right()]);
              use.at(flow.field(pc), copy(st[i.right()]));
            } else if (kind == Virtualization.V_FIELD_READ) {
              use.at(flow.field(pc), st[flow.field(pc)]);
              use.at(d, copy(st[flow.field(pc)]));
            }
            continue;
          }
          switch (i.op()) {
            case MOVE, READ_LOCAL, WRITE_LOCAL -> {
              use.at(a, st[a]);
              if (i.op() == Op.WRITE_LOCAL && maybeEmpty(st[d])) use.at(d, st[d]);
              int written = copy(i.op() == Op.READ_LOCAL ? st[a] & ~E : st[a]);
              use.at(d, written);
            }
            case ADD, LESS, BINARY -> {
              if (flow.nativeBinary(pc, st)) break;
              use.at(a, st[a]);
              use.at(i.right(), st[i.right()]);
              if (flow.speculated(pc, st)) {
                int[] out = flow.after(pc, st);
                minus(flow.live(pc + 1), d).stream().forEach(r -> use.at(r, out[r]));
              }
            }
            case UNARY, TRUE, FALSE -> {
              if (st[a] != D && st[a] != B) use.at(a, st[a]);
            }
            case OPTIONAL, PRESENT, RETURN, EXIT_LOOP -> use.at(a, st[a]);
            default -> {}
          }
        }
      }
    }
    entries.stream().forEach(p -> flow.live(p).stream().forEach(r -> use.at(r, flow.state(p)[r])));
  }

  int blockLength(int pc) {
    int end = starts.nextSetBit(pc + 1);
    return (end < 0 || end > body.n ? body.n : end) - pc;
  }

  // A catch or finally block in this activation can see the effects of the instructions before
  // the one where the step budget becomes empty. Thus a block in a try that the slice cannot
  // cover whole runs in baseline, one instruction at a time.
  boolean handsOverBlock(int pc) {
    return exact
        && flow.guards(pc) != null
        && flow.reached(pc)
        && flow.handling(pc) == Handling.NATIVE
        && starts.get(pc)
        && blockLength(pc) > 1;
  }

  // Instructions inside a try that can throw, so their registers must reach the frame first.
  boolean throwsToHandler(int pc) {
    return flow.guards(pc) != null
        && flow.reached(pc)
        && switch (flow.handling(pc)) {
          case HELPER -> true;
          case NATIVE -> (exact ? starts.get(pc) : loopsBack(pc)) || flow.impure(pc);
          case EXIT -> false;
        };
  }

  // A native jump to its own pc or before, where the coarse level charges a loop iteration.
  boolean loopsBack(int pc) {
    var i = body.ops.get(pc);
    return switch (i.op()) {
          case JUMP, TRUE, FALSE, OPTIONAL, PRESENT, EXIT_LOOP -> true;
          default -> false;
        }
        && flow.handling(pc) == Handling.NATIVE
        && target(i) <= pc
        && loopHeads.get(target(i));
  }
}
