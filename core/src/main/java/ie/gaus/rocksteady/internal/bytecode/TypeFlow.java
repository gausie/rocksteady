package ie.gaus.rocksteady.internal.bytecode;

import static ie.gaus.rocksteady.internal.bytecode.Body.*;

import ie.gaus.rocksteady.Engine;
import ie.gaus.rocksteady.internal.ir.Instructions.Op;
import ie.gaus.rocksteady.internal.ir.Operator;
import java.util.*;

/**
 * An abstract state per register and program counter, and the registers that are live there. The
 * states decide which operations run inline and what each register can hold. Later passes read the
 * results only through the methods here.
 *
 * <p>Most registers are temporaries that one block of straight code writes and then reads. Their
 * state at the start of a block has no effect, so the analysis keeps the state at a block start
 * only for the other registers. Thus the stored states grow with the blocks times the registers
 * that pass between blocks, and not with the instructions times all registers. The state of each
 * instruction comes again from the start of its block when a later pass asks for it.
 */
final class TypeFlow {
  private final Body body;
  final TryRegions regions;
  // Null if no object is kept in locals.
  private final Virtualization virtual;
  // Frame registers, then one pseudo register per field of each object kept in locals.
  final int width;
  private final int n;
  // The state on entry. A register that no block reads before it writes it has this state at
  // each block start.
  private int[] initial;
  // The block starts. The instruction before a block start is its only predecessor if it is not a
  // block start.
  private BitSet leaders;
  // The registers that some block can read before it writes them, in the order of a stored state.
  private int[] globals;
  // The state of the globals at each reached block start, by pc.
  private int[][] entry;
  private BitSet reachable;
  private Handling[] handling;
  // Registers that baseline or optimized code can read before it writes them. Only these need a
  // value in the frame when control leaves, and the entry reloads only these.
  private BitSet[] live;
  // Successors of each instruction.
  private int[][] successors;
  // Each value that each register can hold at some instruction.
  private int[] union;
  // Set while flow reports the edges of a throw, which never fall through.
  private boolean exceptional;
  // Set while the solver changes the state that it gives to flow, to save a copy per instruction.
  private boolean inPlace;
  private final Map<int[], BitSet> reached = new IdentityHashMap<>();

  TypeFlow(Body body, TryRegions regions, Virtualization virtual) {
    this.body = body;
    this.regions = regions;
    this.virtual = virtual;
    this.width = virtual == null ? body.registers : virtual.width;
    this.n = body.n;
    states();
  }

  /** The state before the instruction, or null if no path reaches it. */
  int[] state(int pc) {
    if (!reachable.get(pc)) return null;
    var block = block(pc);
    return block.in(pc);
  }

  boolean reached(int pc) {
    return reachable.get(pc);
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

  /** Each value that the register can hold at a reached instruction or at the end. */
  int union(int r) {
    return union[r];
  }

  /** How the instruction acts on an object kept in locals, or 0. */
  int virtual(int pc) {
    return virtual == null ? 0 : virtual.kinds[pc];
  }

  /** The pseudo register of the field that a virtual instruction uses. */
  int field(int pc) {
    return virtual.fields[pc];
  }

  /**
   * The state after the instruction on its fallthrough path, or null if it never falls through. The
   * state must be the one that {@link #state} gave for the instruction.
   */
  int[] after(int pc, int[] st) {
    if (!reachable.get(pc)) throw new AssertionError("State after an unreached instruction");
    return block(pc).out(pc);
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

  // Loose equality of values that are not both numbers. The result is a boolean. Only a comparison
  // of an object with a primitive converts the object, which can run guest code.
  boolean looseEquality(int pc, int[] st) {
    var i = body.ops.get(pc);
    return i.op() == Op.BINARY
        && (i.data() == Operator.LOOSE_EQUALS || i.data() == Operator.LOOSE_NOT_EQUALS)
        && !nativeBinary(pc, st)
        && !body.spec.get(pc);
  }

  /**
   * For a loose equality where one operand is surely null or undefined, the other operand, else -1.
   * Such a comparison only checks the other operand for null, undefined or an undetectable object,
   * so it cannot throw or run guest code. Valid only once the states settle.
   */
  int nullishComparand(int pc, int[] st) {
    if (!looseEquality(pc, st)) return -1;
    var i = body.ops.get(pc);
    int a = i.left(), b = i.right();
    if (nullish(pc, a, st)) return b;
    if (nullish(pc, b, st)) return a;
    return -1;
  }

  // A literal null leaves no mark in the state, so look for its instruction a little before. Only
  // fallthrough within one block may lead from there, and only simple reads may come between.
  private boolean nullish(int pc, int r, int[] st) {
    if (st[r] == U) return true;
    for (int k = pc - 1; k >= 0 && k >= pc - TierPolicy.NULL_LITERAL_SCAN; k--) {
      if (leaders.get(k + 1)) return false;
      var i = body.ops.get(k);
      if (i.op() == Op.VALUE && i.dest() == r) return i.data() == null;
      if (!NULL_LITERAL_GAP.contains(i.op()) || body.writes(k).get(r)) return false;
    }
    return false;
  }

  private static final Set<Op> NULL_LITERAL_GAP =
      EnumSet.of(Op.VALUE, Op.MOVE, Op.READ_LOCAL, Op.GET, Op.PROPERTY, Op.THIS);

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
    int[] st = state(pc);
    return switch (i.op()) {
      case READ_LOCAL -> maybeEmpty(st[i.left()]);
      case WRITE_LOCAL -> i.right() != 0 || maybeEmpty(st[i.dest()]);
      case ADD, LESS, BINARY ->
          !nativeBinary(pc, st) && !strictEquality(pc, st) && nullishComparand(pc, st) < 0;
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
  // In place, the edges of a throw come first, while the state is still the one before.
  private void flow(int pc, int[] st, Edge edge) {
    if (body.mapped) edge = forgetParameters(edge);
    boolean guarded = regions.guards[pc] != null && handle(pc, st) != Handling.EXIT;
    if (guarded && inPlace) throwEdges(pc, st, edge);
    flowNormal(pc, st, edge);
    if (guarded && !inPlace) throwEdges(pc, st, edge);
  }

  private void throwEdges(int pc, int[] st, Edge edge) {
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
    // Decide everything that reads the state before the first write, in case out is st.
    var handled = handle(pc, st);
    if (handled == Handling.EXIT) return;
    boolean speculated = speculated(pc, st);
    int[] out = inPlace ? st : st.clone();
    switch (handled) {
      case EXIT -> {
        return;
      }
      case HELPER -> {
        body.writes(pc).stream().forEach(r -> out[r] = O);
        if (speculated) out[d] = D;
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
        else if (strictEquality(pc, st) || looseEquality(pc, st)) out[d] = B;
        else out[d] = speculated ? D : O;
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
    int registers = body.registers, base = body.base;
    initial = new int[width];
    Arrays.fill(initial, INIT);
    // A call fills the registers after the parameters (and arguments object) with EMPTY.
    if (base >= 0) {
      int locals = base + body.code.params().size() + (body.code.usesArguments() ? 1 : 0);
      for (int r = locals; r < registers; r++) initial[r] = E;
    }
    for (int k = 0; k < 64 && base >= 0 && base + k < registers; k++)
      if ((body.params & (1L << k)) != 0) initial[base + k] = D;
    leaders = staticLeaders();
    // A jump that the static search did not see adds a block start, and the solver starts again.
    do findGlobals();
    while (!solve());
    finish();
    liveness();
  }

  // The targets of all jumps, handlers and completions, and a start at each STATE_BLOCK
  // instructions, so that a later pass never runs a long block again for one state.
  private BitSet staticLeaders() {
    var set = new BitSet(n + 1);
    set.set(0);
    set.set(n);
    for (int pc = 0; pc < n; pc++) {
      if (pc % TierPolicy.STATE_BLOCK == 0) set.set(pc);
      var i = body.ops.get(pc);
      switch (i.op()) {
        case JUMP, TRUE, FALSE, OPTIONAL, PRESENT, NEXT, EXIT_LOOP -> set.set(target(i));
        default -> {}
      }
      if (regions.guards[pc] != null) for (int to : regions.guards[pc]) set.set(to);
      if (regions.dynamic(pc)) {
        set.set(regions.expected(pc));
        if (regions.transfers[pc] != null) for (int to : regions.transfers[pc]) set.set(to);
      }
    }
    return set;
  }

  // The registers that some block can read before it surely writes them. Only these have a state
  // at a block start that can change what the analysis finds.
  private void findGlobals() {
    var global = new BitSet();
    var written = new BitSet();
    var kill = new BitSet();
    var gen = new BitSet();
    var allKill = new BitSet();
    var anyGen = new BitSet();
    for (int pc = 0; pc < n; pc++) {
      if (leaders.get(pc)) written.clear();
      allKill.clear();
      anyGen.clear();
      boolean first = true;
      for (var h : possible(pc)) {
        kill.clear();
        gen.clear();
        effect(pc, h, kill, gen);
        if (first) allKill.or(kill);
        else allKill.and(kill);
        anyGen.or(gen);
        first = false;
      }
      anyGen.andNot(written);
      global.or(anyGen);
      written.or(allKill);
    }
    globals = global.stream().toArray();
  }

  private static final Handling[] NATIVE_ONLY = {Handling.NATIVE},
      EITHER = {Handling.NATIVE, Handling.HELPER},
      HELPER_ONLY = {Handling.HELPER},
      EXIT_ONLY = {Handling.EXIT};

  // The handlings that the instruction can have in some state.
  private Handling[] possible(int pc) {
    var i = body.ops.get(pc);
    if (virtual(pc) == 0
        && (i.op() == Op.UPDATE || i.op() == Op.UNARY && i.data() == Operator.NEGATE))
      return EITHER;
    // No other instruction reads the state to decide its handling.
    return switch (handle(pc, null)) {
      case NATIVE -> NATIVE_ONLY;
      case HELPER -> HELPER_ONLY;
      case EXIT -> EXIT_ONLY;
    };
  }

  // Runs the flow to a fixed point on the block starts. Returns false if it found a new block
  // start, which can make more registers global.
  private boolean solve() {
    int g = globals.length;
    entry = new int[n + 1][];
    entry[0] = new int[g];
    for (int k = 0; k < g; k++) entry[0][k] = initial[globals[k]];
    // The blocks run in order of pc, from the last one that ran. Thus a change reaches the
    // blocks after it before they run again, and the solver runs each block a few times only.
    BitSet queued = new BitSet();
    queued.set(0);
    int cursor = 0;
    // The registers that are not global hold what an earlier block left in them. No instruction
    // reads them before it writes them, so that has no effect.
    int[] scratch = initial.clone();
    boolean[] grew = {false};
    int[][] next = new int[1][];
    inPlace = true;
    try {
      while (!queued.isEmpty()) {
        int lead = queued.nextSetBit(cursor);
        if (lead < 0) lead = queued.nextSetBit(0);
        queued.clear(lead);
        cursor = lead;
        if (lead == n) continue;
        int[] st = scratch;
        int[] at = entry[lead];
        for (int k = 0; k < g; k++) st[globals[k]] = at[k];
        for (int pc = lead; ; pc++) {
          int from = pc;
          next[0] = null;
          flow(
              pc,
              st,
              (to, s) -> {
                if (!exceptional && to == from + 1 && !leaders.get(to)) {
                  if (next[0] == null) next[0] = s;
                  else if (next[0] != s) for (int r = 0; r < width; r++) next[0][r] |= s[r];
                } else if (!leaders.get(to)) {
                  leaders.set(to);
                  grew[0] = true;
                } else if (merge(to, s)) queued.set(to);
              });
          if (grew[0]) return false;
          if (next[0] == null) break;
          st = next[0];
        }
        scratch = st;
      }
    } finally {
      inPlace = false;
    }
    return true;
  }

  private boolean merge(int to, int[] s) {
    int g = globals.length;
    int[] at = entry[to];
    if (at == null) {
      at = new int[g];
      for (int k = 0; k < g; k++) at[k] = s[globals[k]];
      entry[to] = at;
      return true;
    }
    boolean changed = false;
    for (int k = 0; k < g; k++) {
      int merged = at[k] | s[globals[k]];
      if (merged != at[k]) {
        at[k] = merged;
        changed = true;
      }
    }
    return changed;
  }

  // The state at a block start: the stored globals, and the entry state for the others.
  private int[] expand(int lead) {
    int[] st = initial.clone();
    int[] at = entry[lead];
    for (int k = 0; k < globals.length; k++) st[globals[k]] = at[k];
    return st;
  }

  // Runs each reached block once more on its settled state, for the handling, the successors and
  // the union of the states of each instruction.
  private void finish() {
    reachable = new BitSet(n + 1);
    handling = new Handling[n];
    successors = new int[n][];
    union = initial.clone();
    for (int lead = 0; lead >= 0; lead = leaders.nextSetBit(lead + 1))
      if (entry[lead] != null)
        for (int k = 0; k < globals.length; k++) union[globals[k]] |= entry[lead][k];
    if (entry[n] != null) reachable.set(n);
    int[] buffer = new int[n + 8];
    int[] thrown = new int[n + 8];
    int[] count = new int[2];
    var written = new BitSet();
    inPlace = true;
    try {
      for (int lead = 0; lead < n; lead = leaders.nextSetBit(lead + 1)) {
        if (entry[lead] == null) continue;
        int[] st = expand(lead);
        for (int pc = lead; ; pc++) {
          reachable.set(pc);
          handling[pc] = handle(pc, st);
          writtenAt(pc, written);
          int from = pc;
          int[][] next = new int[1][];
          count[0] = count[1] = 0;
          flow(
              pc,
              st,
              (to, s) -> {
                if (exceptional) thrown[count[1]++] = to;
                else buffer[count[0]++] = to;
                for (int r = written.nextSetBit(0); r >= 0; r = written.nextSetBit(r + 1))
                  union[r] |= s[r];
                if (!exceptional && to == from + 1 && !leaders.get(to)) next[0] = s;
              });
          int[] all = Arrays.copyOf(buffer, count[0] + count[1]);
          System.arraycopy(thrown, 0, all, count[0], count[1]);
          successors[pc] = all;
          if (next[0] == null) break;
          st = next[0];
        }
      }
    } finally {
      inPlace = false;
    }
  }

  // Registers whose state the instruction can change, on any of its edges.
  private void writtenAt(int pc, BitSet set) {
    set.clear();
    var i = body.ops.get(pc);
    set.or(body.writes(pc));
    set.or(body.nativeWrites(pc));
    if (i.op() == Op.OPTIONAL && body.register(i.dest())) set.set(i.dest());
    switch (virtual(pc)) {
      case 0, Virtualization.V_NESTED_DEFINE -> {}
      case Virtualization.V_FIELD_DEFINE -> set.set(field(pc));
      default -> set.set(i.dest());
    }
    if (body.mapped) set.set(body.base, body.base + body.code.params().size());
    set.clear(width, Math.max(width, set.length()));
  }

  // The states of the instructions of a block, made again from its start when a pass asks.
  private final class Block {
    final int lead;
    final int[][] in, out;
    // Instructions with a state after them.
    int done;

    Block(int lead) {
      this.lead = lead;
      int end = leaders.nextSetBit(lead + 1);
      if (end < 0) end = n + 1;
      in = new int[end - lead][];
      out = new int[end - lead][];
      in[0] = expand(lead);
      keep(this);
    }

    int[] in(int pc) {
      while (in[pc - lead] == null) step();
      return in[pc - lead];
    }

    int[] out(int pc) {
      while (done <= pc - lead) step();
      return out[pc - lead];
    }

    private void step() {
      int k = done++, from = lead + k;
      int[] st = in[k];
      int[][] next = new int[1][];
      flow(
          from,
          st,
          (to, s) -> {
            if (to == from + 1 && next[0] == null && !exceptional) next[0] = s;
          });
      out[k] = next[0];
      if (k + 1 < in.length) in[k + 1] = next[0];
      if (next[0] != null) keep(this);
    }
  }

  // The blocks with states, the least recently used first, and the integers that their states
  // hold.
  private final LinkedHashMap<Integer, Block> blocks = new LinkedHashMap<>(16, .75f, true);
  private long held;

  private Block block(int pc) {
    int lead = leaders.previousSetBit(pc);
    var block = blocks.get(lead);
    if (block == null) {
      block = new Block(lead);
      blocks.put(lead, block);
    }
    return block;
  }

  // Counts a new state of the block, and forgets other blocks to stay within STATE_CACHE.
  private void keep(Block owner) {
    held += width;
    for (var it = blocks.values().iterator(); held > TierPolicy.STATE_CACHE && it.hasNext(); ) {
      var block = it.next();
      if (block == owner) continue;
      for (int k = 0; k < block.in.length; k++)
        if (block.in[k] != null && (k == 0 || block.in[k] != block.out[k - 1])) held -= width;
      for (int[] state : block.out) if (state != null) held -= width;
      it.remove();
    }
  }

  private void liveness() {
    live = new BitSet[n + 1];
    for (int pc = 0; pc < n; pc++) live[pc] = new BitSet();
    live[n] = new BitSet();
    var kill = new BitSet();
    var gen = new BitSet();
    boolean changed = true;
    while (changed) {
      changed = false;
      for (int pc = n - 1; pc >= 0; pc--) {
        if (!reachable.get(pc)) continue;
        BitSet result = new BitSet();
        for (int to : successors[pc]) result.or(live[to]);
        kill.clear();
        gen.clear();
        effect(pc, handling[pc], kill, gen);
        result.andNot(kill);
        result.or(gen);
        if (!result.equals(live[pc])) {
          live[pc] = result;
          changed = true;
        }
      }
    }
  }

  // What the instruction does to the live registers with this handling: the live set before it
  // is the set after it without kill, with gen added.
  private void effect(int pc, Handling handled, BitSet kill, BitSet gen) {
    var i = body.ops.get(pc);
    int a = i.left(), b = i.right(), d = i.dest();
    switch (handled) {
      case EXIT -> gen.set(0, body.registers);
      case HELPER -> {
        if (KILLS.contains(i.op()) && body.register(d)) kill.set(d);
        gen.or(body.reads(pc));
      }
      case NATIVE -> {
        if (virtual(pc) != 0) {
          switch (virtual(pc)) {
            case Virtualization.V_FIELD_DEFINE -> {
              kill.set(field(pc));
              gen.set(b);
            }
            case Virtualization.V_FIELD_READ -> {
              kill.set(d);
              gen.set(field(pc));
            }
            case Virtualization.V_NESTED_DEFINE -> {}
            default -> kill.set(d);
          }
          return;
        }
        switch (i.op()) {
          case LOCALS -> {
            if (b != 0) kill.set(d, b);
          }
          case RESET_LOCALS -> kill.set(a, b);
          case VALUE, SAVE_ENV -> kill.set(d);
          case MOVE, READ_LOCAL -> {
            kill.set(d);
            gen.set(a);
          }
          case WRITE_LOCAL -> {
            gen.set(a);
            gen.set(d);
          }
          case ADD, LESS, BINARY -> {
            kill.set(d);
            gen.set(a);
            gen.set(b);
          }
          case UPDATE -> {
            kill.set(d);
            kill.set(b);
            gen.set(a);
          }
          case UNARY -> {
            kill.set(d);
            gen.set(a);
          }
          case TRUE, FALSE, OPTIONAL, PRESENT, RETURN, EXIT_LOOP -> gen.set(a);
          default -> {}
        }
      }
    }
  }
}
