package ie.gaus.rocksteady.internal.bytecode;

import static ie.gaus.rocksteady.internal.bytecode.Body.*;

import ie.gaus.rocksteady.Engine;
import ie.gaus.rocksteady.internal.ir.Instructions.Op;
import ie.gaus.rocksteady.internal.ir.Operator;
import java.util.*;

/**
 * An abstract state per register and program counter, and the registers that are live there. The
 * states decide which operations run inline and what each register can hold. Later passes read the
 * results only through the methods here, so the dense tables can become per-block states.
 */
final class TypeFlow {
  private final Body body;
  final TryRegions regions;
  // Null if no object is kept in locals.
  private final Virtualization virtual;
  // Frame registers, then one pseudo register per field of each object kept in locals.
  final int width;
  private int[][] in;
  private Handling[] handling;
  // Registers that baseline or optimized code can read before it writes them. Only these need a
  // value in the frame when control leaves, and the entry reloads only these.
  private BitSet[] live;
  // Successors of each instruction and its state on the fallthrough path, once states settle.
  private int[][] successors;
  private int[][] fallthrough;
  // Set while flow reports the edges of a throw, which never fall through.
  private boolean exceptional;
  private final Map<int[], BitSet> reached = new IdentityHashMap<>();

  TypeFlow(Body body, TryRegions regions, Virtualization virtual) {
    this.body = body;
    this.regions = regions;
    this.virtual = virtual;
    this.width = virtual == null ? body.registers : virtual.width;
    states();
  }

  /** The state before the instruction, or null if no path reaches it. */
  int[] state(int pc) {
    return in[pc];
  }

  boolean reached(int pc) {
    return in[pc] != null;
  }

  Handling handling(int pc) {
    return handling[pc];
  }

  BitSet live(int pc) {
    return live[pc];
  }

  int[] successors(int pc) {
    return successors[pc];
  }

  int[] guards(int pc) {
    return regions.guards[pc];
  }

  int[] transfers(int pc) {
    return regions.transfers[pc];
  }

  /** How the instruction acts on an object kept in locals, or 0. */
  int virtual(int pc) {
    return virtual == null ? 0 : virtual.kinds[pc];
  }

  /** The pseudo register of the field that a virtual instruction uses. */
  int field(int pc) {
    return virtual.fields[pc];
  }

  /** The state after the instruction on its fallthrough path, or null if it never falls through. */
  int[] after(int pc, int[] st) {
    if (st != in[pc]) throw new AssertionError("State after an unsettled instruction");
    return fallthrough[pc];
  }

  boolean nativeBinary(int pc, int[] st) {
    var i = body.ops.get(pc);
    return st[i.left()] == D
        && st[i.right()] == D
        && (ARITHMETIC.contains(i.data()) || COMPARISON.contains(i.data()));
  }

  // Strict equality of values that are not both numbers: no conversion, so it cannot throw or
  // run guest code.
  boolean strictEquality(int pc, int[] st) {
    var i = body.ops.get(pc);
    return i.op() == Op.BINARY
        && (i.data() == Operator.STRICT_EQUALS || i.data() == Operator.STRICT_NOT_EQUALS)
        && !nativeBinary(pc, st)
        && !body.spec.get(pc);
  }

  Handling handle(int pc, int[] st) {
    var i = body.ops.get(pc);
    if (virtual(pc) != 0) return Handling.NATIVE;
    return switch (i.op()) {
      case LOCALS,
          RESET_LOCALS,
          MOVE,
          READ_LOCAL,
          WRITE_LOCAL,
          ADD,
          LESS,
          BINARY,
          TRUE,
          FALSE,
          JUMP,
          OPTIONAL,
          PRESENT,
          SAVE_ENV,
          LEAVE ->
          Handling.NATIVE;
      case RETURN -> regions.guards[pc] != null ? Handling.HELPER : Handling.NATIVE;
      case VALUE -> nativeConstant(i.data()) ? Handling.NATIVE : Handling.HELPER;
      case UPDATE -> st[i.left()] == D ? Handling.NATIVE : Handling.HELPER;
      // typeof cannot throw or run guest code.
      case UNARY ->
          i.data() == Operator.NOT
                  || i.data() == Operator.TYPEOF
                  || i.data() == Operator.NEGATE && st[i.left()] == D
              ? Handling.NATIVE
              : Handling.HELPER;
      case ENTER -> body.trivialEnter(pc) ? Handling.NATIVE : Handling.HELPER;
      case EXIT_LOOP -> i.right() == 0 ? Handling.NATIVE : Handling.HELPER;
      default -> HELPERS.contains(i.op()) ? Handling.HELPER : Handling.EXIT;
    };
  }

  boolean speculated(int pc, int[] st) {
    if (!body.spec.get(pc)) return false;
    var i = body.ops.get(pc);
    return switch (handle(pc, st)) {
      case HELPER -> SPECULABLE.contains(i.op());
      case NATIVE ->
          (i.op() == Op.ADD || i.op() == Op.BINARY)
              && SPECULATED_ARITHMETIC.contains(i.data())
              && !nativeBinary(pc, st);
      case EXIT -> false;
    };
  }

  // Instructions that may throw or run guest code end their charged block.
  boolean impure(int pc) {
    var i = body.ops.get(pc);
    int[] st = in[pc];
    return switch (i.op()) {
      case READ_LOCAL -> maybeEmpty(st[i.left()]);
      case WRITE_LOCAL -> i.right() != 0 || maybeEmpty(st[i.dest()]);
      case ADD, LESS, BINARY -> !nativeBinary(pc, st) && !strictEquality(pc, st);
      default -> false;
    };
  }

  // Registers live at any of the targets.
  BitSet reach(int[] targets) {
    return reached.computeIfAbsent(
        targets,
        t -> {
          var set = new BitSet();
          for (int to : t) set.or(live[to]);
          return set;
        });
  }

  // What the frame must hold when this activation stops for a child frame or a yield. This
  // includes anything that a catch or finally block reads if the child throws, or if the
  // generator resumes with a throw.
  BitSet suspended(int pc) {
    var set = minus(live[pc + 1], body.writes(pc));
    if (regions.guards[pc] != null) set.or(reach(regions.guards[pc]));
    return set;
  }

  interface Edge {
    void to(int pc, int[] state);
  }

  // A throw inside a try can reach its handlers from any instruction, with the state before it.
  private void flow(int pc, int[] st, Edge edge) {
    if (body.mapped) edge = forgetParameters(edge);
    flowNormal(pc, st, edge);
    if (regions.guards[pc] == null || handle(pc, st) == Handling.EXIT) return;
    exceptional = true;
    for (int to : regions.guards[pc]) edge.to(to, st);
    exceptional = false;
  }

  // Any helper, getter or callee can change a parameter through a mapped arguments object, so no
  // instruction may assume what a parameter holds. That also keeps the parameters in the frame.
  private Edge forgetParameters(Edge edge) {
    int count = body.code.params().size();
    return (to, s) -> {
      int[] forgotten = s.clone();
      for (int r = body.base; r < body.base + count; r++) forgotten[r] = O;
      edge.to(to, forgotten);
    };
  }

  private void flowNormal(int pc, int[] st, Edge edge) {
    var i = body.ops.get(pc);
    int a = i.left(), b = i.right(), d = i.dest();
    int[] out = st.clone();
    switch (handle(pc, st)) {
      case EXIT -> {
        return;
      }
      case HELPER -> {
        body.writes(pc).stream().forEach(r -> out[r] = O);
        if (speculated(pc, st)) out[d] = D;
        if (i.op() == Op.THROW) return;
        if (regions.dynamic(pc)) {
          edge.to(regions.expected(pc), out);
          for (int to : regions.transfers[pc]) edge.to(to, out);
          return;
        }
        edge.to(pc + 1, out);
        if (i.op() == Op.NEXT) edge.to(target(i), out);
        return;
      }
      case NATIVE -> {}
    }
    if (virtual(pc) != 0) {
      switch (virtual(pc)) {
        case Virtualization.V_FIELD_DEFINE -> out[field(pc)] = copy(st[b]);
        case Virtualization.V_FIELD_READ -> out[d] = copy(st[field(pc)]);
        case Virtualization.V_NESTED_DEFINE -> {}
        default -> out[d] = O;
      }
      edge.to(pc + 1, out);
      return;
    }
    switch (i.op()) {
      case LOCALS -> {
        if (b != 0) for (int r = d; r < b; r++) out[r] = U;
      }
      case RESET_LOCALS -> {
        for (int r = a; r < b; r++) out[r] = E;
      }
      case VALUE -> out[d] = i.data() instanceof Double ? D : i.data() == Engine.UNDEFINED ? U : O;
      case MOVE -> out[d] = copy(st[a]);
      case READ_LOCAL -> {
        int v = st[a] == E ? 0 : st[a] & ~E;
        if (v == 0) return;
        out[d] = copy(v);
      }
      case WRITE_LOCAL -> {
        if (b != 0 || st[d] == E) return;
        out[d] = copy(st[a]);
      }
      case ADD, LESS, BINARY -> {
        if (nativeBinary(pc, st)) out[d] = ARITHMETIC.contains(i.data()) ? D : B;
        else if (strictEquality(pc, st)) out[d] = B;
        else out[d] = speculated(pc, st) ? D : O;
      }
      case UPDATE -> {
        out[b] = D;
        out[d] = D;
      }
      case UNARY -> out[d] = i.data() == Operator.NOT ? B : i.data() == Operator.TYPEOF ? O : D;
      case TRUE, FALSE, PRESENT -> {
        edge.to(pc + 1, out);
        edge.to(target(i), out);
        return;
      }
      case OPTIONAL -> {
        edge.to(pc + 1, out);
        int[] jump = out.clone();
        jump[d] = O;
        edge.to(target(i), jump);
        return;
      }
      case JUMP, EXIT_LOOP -> {
        edge.to(target(i), out);
        return;
      }
      case RETURN -> {
        return;
      }
      case SAVE_ENV -> out[d] = O;
      default -> {}
    }
    edge.to(pc + 1, out);
  }

  private void states() {
    int n = body.n, registers = body.registers, base = body.base;
    in = new int[n + 1][];
    int[] initial = new int[width];
    Arrays.fill(initial, INIT);
    // A call fills the registers after the parameters (and arguments object) with EMPTY.
    if (base >= 0) {
      int locals = base + body.code.params().size() + (body.code.usesArguments() ? 1 : 0);
      for (int r = locals; r < registers; r++) initial[r] = E;
    }
    for (int k = 0; k < 64 && base >= 0 && base + k < registers; k++)
      if ((body.params & (1L << k)) != 0) initial[base + k] = D;
    in[0] = initial;
    ArrayDeque<Integer> work = new ArrayDeque<>();
    BitSet queued = new BitSet();
    work.add(0);
    queued.set(0);
    while (!work.isEmpty()) {
      int pc = work.poll();
      queued.clear(pc);
      if (pc == n) continue;
      flow(
          pc,
          in[pc],
          (to, s) -> {
            boolean changed;
            if (in[to] == null) {
              in[to] = s.clone();
              changed = true;
            } else {
              changed = false;
              for (int r = 0; r < width; r++) {
                int merged = in[to][r] | s[r];
                if (merged != in[to][r]) {
                  in[to][r] = merged;
                  changed = true;
                }
              }
            }
            if (changed && !queued.get(to)) {
              queued.set(to);
              work.add(to);
            }
          });
    }
    handling = new Handling[n];
    for (int pc = 0; pc < n; pc++) if (in[pc] != null) handling[pc] = handle(pc, in[pc]);
    liveness();
  }

  private void liveness() {
    int n = body.n;
    live = new BitSet[n + 1];
    successors = new int[n][];
    fallthrough = new int[n][];
    int[] buffer = new int[n + 8];
    for (int pc = 0; pc < n; pc++) {
      live[pc] = new BitSet();
      if (in[pc] == null) continue;
      int[] count = {0};
      int from = pc;
      flow(
          pc,
          in[pc],
          (to, st) -> {
            buffer[count[0]++] = to;
            if (to == from + 1 && fallthrough[from] == null && !exceptional) fallthrough[from] = st;
          });
      successors[pc] = Arrays.copyOf(buffer, count[0]);
    }
    live[n] = new BitSet();
    boolean changed = true;
    while (changed) {
      changed = false;
      for (int pc = n - 1; pc >= 0; pc--) {
        if (in[pc] == null) continue;
        BitSet result = new BitSet();
        for (int to : successors[pc]) result.or(live[to]);
        transferLive(pc, result);
        if (!result.equals(live[pc])) {
          live[pc] = result;
          changed = true;
        }
      }
    }
  }

  private void transferLive(int pc, BitSet set) {
    var i = body.ops.get(pc);
    int a = i.left(), b = i.right(), d = i.dest();
    switch (handling[pc]) {
      case EXIT -> set.set(0, body.registers);
      case HELPER -> {
        if (KILLS.contains(i.op()) && body.register(d)) set.clear(d);
        set.or(body.reads(pc));
      }
      case NATIVE -> {
        if (virtual(pc) != 0) {
          switch (virtual(pc)) {
            case Virtualization.V_FIELD_DEFINE -> {
              set.clear(field(pc));
              set.set(b);
            }
            case Virtualization.V_FIELD_READ -> {
              set.clear(d);
              set.set(field(pc));
            }
            case Virtualization.V_NESTED_DEFINE -> {}
            default -> set.clear(d);
          }
          return;
        }
        switch (i.op()) {
          case LOCALS -> {
            if (b != 0) set.clear(d, b);
          }
          case RESET_LOCALS -> set.clear(a, b);
          case VALUE, SAVE_ENV -> set.clear(d);
          case MOVE, READ_LOCAL -> {
            set.clear(d);
            set.set(a);
          }
          case WRITE_LOCAL -> {
            set.set(a);
            set.set(d);
          }
          case ADD, LESS, BINARY -> {
            set.clear(d);
            set.set(a);
            set.set(b);
          }
          case UPDATE -> {
            set.clear(d);
            set.clear(b);
            set.set(a);
          }
          case UNARY -> {
            set.clear(d);
            set.set(a);
          }
          case TRUE, FALSE, OPTIONAL, PRESENT, RETURN, EXIT_LOOP -> set.set(a);
          default -> {}
        }
      }
    }
  }
}
