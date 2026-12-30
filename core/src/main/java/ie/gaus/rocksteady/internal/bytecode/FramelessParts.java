package ie.gaus.rocksteady.internal.bytecode;

import static ie.gaus.rocksteady.internal.bytecode.Body.*;

import java.lang.classfile.Attributes;
import java.lang.classfile.attribute.CodeAttribute;
import java.lang.classfile.attribute.LineNumberInfo;
import java.util.*;

/**
 * The methods of a frameless entry that is too large for the JIT to compile quickly. The JIT time
 * of a method grows faster than its size, so each part is a range of instructions of about {@link
 * TierPolicy#FRAMELESS_PART_BYTES}. A part continues in a later part with a call in tail position
 * that passes the live registers, so the entry stays without a frame. A cut goes into a loop only
 * if the loop is larger than the limit. A jump back to an earlier part returns to that part, which
 * takes the live registers from the realm and jumps (see Handover#carry).
 */
final class FramelessParts {
  // The first instruction of each part, then the number of instructions.
  final int[] bounds;
  // For each part, the instructions where an earlier part continues in it.
  final int[][] entries;
  // For each part, the registers live at one of its entries.
  final BitSet[] registers;
  // For each part, the instructions where a later part jumps back to it.
  final int[][] backs;

  private FramelessParts(int[] bounds, int[][] entries, BitSet[] registers, int[][] backs) {
    this.bounds = bounds;
    this.entries = entries;
    this.registers = registers;
    this.backs = backs;
  }

  int parts() {
    return bounds.length - 1;
  }

  int part(int pc) {
    int k = Arrays.binarySearch(bounds, pc);
    return k >= 0 ? Math.min(k, parts() - 1) : -k - 2;
  }

  // The position of an entry in the switch at the start of its part.
  int entry(int pc) {
    int[] all = entries[part(pc)];
    for (int k = 0; k < all.length; k++) if (all[k] == pc) return k;
    throw new AssertionError("No entry at " + pc);
  }

  /// The instructions that the frameless code of the instruction at pc can go to.
  static int[] targets(Body body, TypeFlow flow, int pc) {
    int[] next = flow.successors(pc);
    var i = body.ops.get(pc);
    int to =
        switch (i.op()) {
          case JUMP, TRUE, FALSE, OPTIONAL, PRESENT -> target(i);
          default -> -1;
        };
    if (to < 0) return next;
    for (int t : next) if (t == to) return next;
    int[] all = Arrays.copyOf(next, next.length + 1);
    all[next.length] = to;
    return all;
  }

  /// The parts of a frameless entry. Null if the entry stays one method.
  ///
  /// @param sizes the bytes of code of each instruction in the entry as one method, then those of
  ///   no instruction, from {@link #sizes}
  static FramelessParts of(
      Body body, TypeFlow flow, StoragePlan plan, FramelessPlan frameless, int[] sizes) {
    int n = body.n, budget = TierPolicy.FRAMELESS_PART_BYTES;
    BitSet own = frameless.frameless;
    if (own == null || own.isEmpty() || !FramelessLines.fits(n)) return null;
    long fixed = sizes[n], total = 0;
    for (int size : sizes) total += size;
    if (total <= budget) return null;
    // Loops: count the backward jumps over each point between two instructions.
    int[] depth = new int[n + 2];
    for (int pc = own.nextSetBit(0); pc >= 0; pc = own.nextSetBit(pc + 1))
      if (flow.reached(pc))
        for (int to : targets(body, flow, pc))
          if (to <= pc) {
            depth[to + 1]++;
            depth[pc + 1]--;
          }
    for (int pc = 1; pc <= n; pc++) depth[pc] += depth[pc - 1];
    long count = (total + budget - 1) / budget, target = total / count;
    List<Integer> bounds = new ArrayList<>();
    bounds.add(0);
    int start = 0;
    while (true) {
      long rest = start == 0 ? fixed : 0;
      for (int pc = start; pc < n; pc++) rest += sizes[pc];
      if (rest <= budget) break;
      // The cut under the budget nearest to the target. Each live register counts as a few bytes
      // that the call to the next part copies. A cut in a loop adds a call and a return to each
      // iteration, so it is the choice only if no cut outside a loop is under the budget. Else
      // the first cut.
      long size = start == 0 ? fixed : 0, bestCost = Long.MAX_VALUE, innerCost = Long.MAX_VALUE;
      int best = -1, inner = -1, over = -1;
      for (int c = start + 1; c < n; c++) {
        size += sizes[c - 1];
        if (!own.get(c) || !flow.reached(c) || !plan.starts.get(c)) continue;
        if (size > budget) {
          if (best < 0 && inner < 0) over = c;
          break;
        }
        long cost = Math.abs(size - target) + 4L * flow.live(c).cardinality();
        if (depth[c] == 0 && cost < bestCost) {
          best = c;
          bestCost = cost;
        } else if (depth[c] != 0 && cost < innerCost) {
          inner = c;
          innerCost = cost;
        }
      }
      int cut = best >= 0 ? best : inner >= 0 ? inner : over;
      if (cut < 0) break;
      bounds.add(cut);
      start = cut;
    }
    if (bounds.size() == 1) return null;
    bounds.add(n);
    int[] b = bounds.stream().mapToInt(Integer::intValue).toArray();
    int parts = b.length - 1;
    var split = new FramelessParts(b, new int[parts][], new BitSet[parts], new int[parts][]);
    List<SortedSet<Integer>> entries = new ArrayList<>(), backs = new ArrayList<>();
    for (int k = 0; k < parts; k++) {
      entries.add(new TreeSet<>());
      backs.add(new TreeSet<>());
    }
    entries.getFirst().add(0);
    for (int pc = own.nextSetBit(0); pc >= 0; pc = own.nextSetBit(pc + 1))
      if (flow.reached(pc))
        for (int to : targets(body, flow, pc))
          if (to < n && own.get(to) && split.part(to) > split.part(pc))
            entries.get(split.part(to)).add(to);
          else if (own.get(to) && split.part(to) < split.part(pc))
            backs.get(split.part(to)).add(to);
    for (int k = 0; k < parts; k++) {
      split.backs[k] = backs.get(k).stream().mapToInt(Integer::intValue).toArray();
      split.entries[k] = entries.get(k).stream().mapToInt(Integer::intValue).toArray();
      BitSet live = new BitSet();
      for (int pc : split.entries[k]) live.or(flow.live(pc));
      split.registers[k] = live;
      // A JVM method takes at most 255 slots of parameters. These are the fixed ones, two for
      // each parameter of the entry, those of the registers, the receiver and the entry.
      int slots = 8 + 2 * body.arity + 1 + 2;
      for (int r = live.nextSetBit(0); r >= 0; r = live.nextSetBit(r + 1))
        slots += plan.storage[r] == D ? 2 : 1;
      if (slots > 255) return null;
    }
    return split;
  }

  /// The bytes of code of each instruction in a frameless entry, from its line numbers, then the
  /// bytes of no instruction. Null if the entry has no line numbers.
  static int[] sizes(CodeAttribute code, int n) {
    if (code == null) return null;
    var table = code.findAttribute(Attributes.lineNumberTable());
    if (table.isEmpty() || table.get().lineNumbers().isEmpty()) return null;
    var lines =
        table.get().lineNumbers().stream()
            .sorted(Comparator.comparingInt(LineNumberInfo::startPc))
            .toList();
    int[] sizes = new int[n + 1];
    sizes[n] = lines.getFirst().startPc();
    int range = FramelessLines.RANGE;
    for (int k = 0; k < lines.size(); k++) {
      int end = k + 1 < lines.size() ? lines.get(k + 1).startPc() : code.codeLength();
      int size = end - lines.get(k).startPc(), line = lines.get(k).lineNumber();
      // The code of a call in tail position and of a call of a cold path is part of its
      // instruction.
      int pc =
          line > 0 && line < range
              ? line - 1
              : line >= FramelessLines.TAIL && line < FramelessLines.STUB
                  ? line - FramelessLines.TAIL
                  : line >= FramelessLines.STUB && line < FramelessLines.STUB + range
                      ? line - FramelessLines.STUB
                      : -1;
      sizes[pc >= 0 && pc < n ? pc : n] += size;
    }
    return sizes;
  }
}
