package ie.gaus.rocksteady.internal.bytecode;

import ie.gaus.rocksteady.Engine;
import ie.gaus.rocksteady.internal.ir.Instructions.Code;
import ie.gaus.rocksteady.internal.ir.Instructions.Instruction;
import ie.gaus.rocksteady.internal.ir.Instructions.Op;
import ie.gaus.rocksteady.internal.ir.Operator;
import java.util.*;

/**
 * The instructions of one body and the speculation that the caller of the optimizer requests. All
 * facts here come from the instructions alone, so every analysis and every emitter can share them.
 */
final class Body {
  // Abstract values: untouched since entry, number, boolean, uninitialized, undefined, other.
  static final int INIT = 1, D = 2, B = 4, E = 8, U = 16, O = 32;
  // Storage of a pseudo register that holds any value in an object local.
  static final byte LOCAL = 8;

  enum Handling {
    NATIVE,
    HELPER,
    EXIT
  }

  // Operations run through the same runtime method as baseline. Others hand over to baseline.
  static final Set<Op> HELPERS =
      EnumSet.of(
          Op.GET,
          Op.SET,
          Op.INIT,
          Op.RESOLVE,
          Op.GET_RESOLVED,
          Op.TYPE_NAME,
          Op.PROPERTY,
          Op.PUT,
          Op.DEFINE,
          Op.OBJECT,
          Op.ARRAY,
          Op.THIS,
          Op.FUNCTION,
          Op.CALL,
          Op.CONSTRUCT,
          Op.UPDATE,
          Op.UNARY,
          Op.THROW,
          Op.TEMPLATE,
          Op.APPEND,
          Op.SPREAD,
          Op.ITER,
          Op.STEP,
          Op.KEYS,
          Op.NEXT,
          Op.REGEXP,
          Op.PROPERTY_KEY,
          Op.COERCE,
          Op.COPY,
          Op.DELETE,
          Op.NEW_TARGET,
          Op.PROTO,
          Op.GETTER,
          Op.SETTER,
          Op.NAME,
          Op.REST,
          Op.ITER_READY,
          Op.PRIVATE_IN,
          Op.ENTER,
          Op.REBIND,
          Op.RESULT,
          Op.VALUE,
          Op.TRY,
          Op.COMPLETE,
          Op.RESUME,
          Op.CLOSE,
          Op.PULL,
          Op.YIELD,
          Op.HOIST);
  // Only these can push a guest frame for the trampoline.
  static final Set<Op> CHILD = EnumSet.of(Op.CALL, Op.CONSTRUCT, Op.PROPERTY, Op.PUT);
  private static final Set<Op> WRITES_DEST =
      EnumSet.of(
          Op.GET,
          Op.RESOLVE,
          Op.GET_RESOLVED,
          Op.TYPE_NAME,
          Op.PROPERTY,
          Op.OBJECT,
          Op.ARRAY,
          Op.THIS,
          Op.FUNCTION,
          Op.CALL,
          Op.CONSTRUCT,
          Op.UNARY,
          Op.UPDATE,
          Op.TEMPLATE,
          Op.SPREAD,
          Op.ITER,
          Op.STEP,
          Op.KEYS,
          Op.NEXT,
          Op.REGEXP,
          Op.PROPERTY_KEY,
          Op.COPY,
          Op.DELETE,
          Op.NEW_TARGET,
          Op.REST,
          Op.PRIVATE_IN,
          Op.VALUE,
          Op.PULL,
          Op.YIELD);
  // Helpers that always write their destination before anything can read it, including on
  // return from a child frame.
  static final Set<Op> KILLS =
      EnumSet.of(
          Op.GET,
          Op.RESOLVE,
          Op.GET_RESOLVED,
          Op.TYPE_NAME,
          Op.PROPERTY,
          Op.OBJECT,
          Op.ARRAY,
          Op.THIS,
          Op.FUNCTION,
          Op.CALL,
          Op.CONSTRUCT,
          Op.TEMPLATE,
          Op.REGEXP,
          Op.NEW_TARGET,
          Op.VALUE);
  static final Set<Operator> ARITHMETIC =
      EnumSet.range(Operator.ADD, Operator.SHIFT_RIGHT_UNSIGNED);
  static final Set<Operator> COMPARISON = EnumSet.range(Operator.LESS, Operator.STRICT_NOT_EQUALS);
  static final Set<Operator> SPECULATED_ARITHMETIC =
      EnumSet.of(
          Operator.ADD, Operator.SUBTRACT, Operator.MULTIPLY, Operator.DIVIDE, Operator.REMAINDER);
  static final Set<Op> SPECULABLE = EnumSet.of(Op.GET, Op.PROPERTY, Op.CALL);

  final Code code;
  final List<Instruction> ops;
  final int n, registers, base, arity;
  final long params;
  // Whether the parameter registers alias a mapped arguments object.
  final boolean mapped;
  // Whether the frameless entry takes all the arguments in one array and makes the arguments
  // object from it. The object goes in the register after the parameters.
  final boolean collects;
  // Whether the arguments object of a body that collects goes only to calls that pass it second,
  // as apply takes it, maybe through moves to other registers. The frameless entry then makes the
  // object only when it needs it. Forwarded holds the registers that can hold the object.
  final boolean forwards;
  final BitSet forwarded = new BitSet();
  final BitSet spec;
  // Registers that can hold a spread marker. A call with one of them as an argument needs the
  // general path, which expands the marker.
  final BitSet spreads = new BitSet();

  /// @param params the parameters to speculate on, already cleared by [#speculatedParams]
  Body(Code code, long params, BitSet spec) {
    this.code = code;
    this.ops = code.instructions();
    this.n = ops.size();
    this.registers = code.registers();
    this.base = code.parameterBase();
    this.arity = code.params().size();
    this.mapped = mapped(code);
    this.collects = base >= 0 && code.usesArguments() && !mapped;
    this.params = params;
    this.spec = spec;
    this.forwards = collects && forwards();
    if (!forwards) forwarded.clear();
    for (var i : ops) if (i.op() == Op.SPREAD && i.dest() >= 0) spreads.set(i.dest());
    for (boolean changed = !spreads.isEmpty(); changed; ) {
      changed = false;
      for (var i : ops)
        if ((i.op() == Op.MOVE || i.op() == Op.READ_LOCAL || i.op() == Op.WRITE_LOCAL)
            && i.left() >= 0
            && i.dest() >= 0
            && spreads.get(i.left())
            && !spreads.get(i.dest())) {
          spreads.set(i.dest());
          changed = true;
        }
    }
  }

  private boolean forwards() {
    forwarded.set(base + arity);
    for (boolean changed = true; changed; ) {
      changed = false;
      for (var i : ops)
        if (i.op() == Op.MOVE && holds(i.left()) && i.dest() >= 0 && !holds(i.dest())) {
          forwarded.set(i.dest());
          changed = true;
        }
    }
    boolean passed = false;
    for (int pc = 0; pc < n; pc++) {
      var i = ops.get(pc);
      boolean move = i.op() == Op.MOVE && holds(i.left());
      BitSet w = writes(pc);
      w.or(nativeWrites(pc));
      // A register that holds the object holds nothing else, and the object is not written.
      if (w.get(base + arity) || w.intersects(forwarded) && !move) return false;
      // reads gives too many registers for these.
      BitSet r =
          switch (i.op()) {
            case LOCALS, RESET_LOCALS -> new BitSet();
            case MOVE -> nativeReads(pc);
            default -> {
              BitSet all = reads(pc);
              all.or(nativeReads(pc));
              yield all;
            }
          };
      if (move || !r.intersects(forwarded)) continue;
      if (!forwards(pc)) return false;
      passed = true;
    }
    return passed;
  }

  boolean holds(int r) {
    return r >= 0 && forwarded.get(r);
  }

  // Whether the instruction at pc is a call that passes the arguments object second and does not
  // use it in another way.
  boolean forwards(int pc) {
    var i = ops.get(pc);
    if (i.op() != Op.CALL
        || holds(i.left())
        || holds(i.right())
        || !(i.data() instanceof List<?> args)
        || args.size() < 2) return false;
    for (int k = 0; k < args.size(); k++)
      if ((args.get(k) instanceof Integer r && holds(r)) != (k == 1)) return false;
    return true;
  }

  private static boolean mapped(Code code) {
    return code.parameterBase() >= 0 && code.mapsParameters();
  }

  // Parameters that the code can speculate on. A mapped arguments object can change them.
  static long speculatedParams(Code code, long params) {
    return code.parameterBase() < 0 || mapped(code) ? 0 : params;
  }

  static boolean nativeConstant(Object data) {
    return data == null
        || data instanceof Double
        || data instanceof String
        || data instanceof Boolean
        || data == Engine.UNDEFINED;
  }

  boolean trivialEnter(int pc) {
    var i = ops.get(pc);
    if (i.left() < 0 || !(i.data() instanceof Map<?, ?> bindings) || !bindings.isEmpty())
      return false;
    boolean body = pc == 0 && i.right() == 0;
    boolean vars =
        (i.left() != 0 || body) && !code.vars().isEmpty()
            || body && !code.blockFunctions().isEmpty();
    return !vars;
  }

  boolean register(int r) {
    return r >= 0 && r < registers;
  }

  boolean parameter(int r) {
    return base >= 0 && r >= base && r < base + arity;
  }

  // A register that has its value when the call starts: a parameter or the arguments object.
  boolean given(int r) {
    return parameter(r) || collects && r == base + arity;
  }

  static int target(Instruction i) {
    return (Integer) i.data();
  }

  static int copy(int s) {
    return (s & INIT) != 0 ? (s & ~INIT) | O : s;
  }

  // A register untouched since entry may hold the EMPTY marker of an uninitialized binding.
  static boolean maybeEmpty(int s) {
    return (s & (E | INIT)) != 0;
  }

  static BitSet minus(BitSet set, BitSet removed) {
    var result = (BitSet) set.clone();
    result.andNot(removed);
    return result;
  }

  static BitSet minus(BitSet set, int removed) {
    var result = (BitSet) set.clone();
    result.clear(removed);
    return result;
  }

  // An over-approximation: a spill of a register that no instruction reads only costs a store.
  BitSet reads(int pc) {
    var i = ops.get(pc);
    BitSet set = new BitSet();
    int[] candidates =
        switch (i.op()) {
          // Exact operands of the common operations, from their runtime methods.
          case GET, OBJECT, ARRAY, THIS, TEMPLATE, NEW_TARGET, REGEXP -> new int[0];
          case FUNCTION -> new int[] {i.right() != 0 ? i.left() : -1};
          case CALL, CONSTRUCT -> new int[] {i.left(), i.right()};
          case SET -> new int[] {i.left(), i.right() - 1};
          case PROPERTY -> new int[] {i.left(), i.right() > 0 ? i.right() - 1 : -1};
          case PUT -> new int[] {i.left(), i.right(), i.dest() > 0 ? i.dest() - 1 : -1};
          case DEFINE -> new int[] {i.left(), i.right()};
          case UPDATE,
              UNARY,
              KEYS,
              ITER,
              STEP,
              NEXT,
              SPREAD,
              REST,
              THROW,
              RETURN,
              EXIT_LOOP,
              CLOSE,
              PULL ->
              new int[] {i.left()};
          case TRY, COMPLETE, RESUME -> new int[0];
          // A delegating yield keeps its cursor in the right operand for the resume.
          case YIELD -> new int[] {i.left(), i.right()};
          default -> new int[] {i.left(), i.right(), i.dest(), i.right() - 1, i.dest() - 1};
        };
    for (int r : candidates) if (register(r)) set.set(r);
    if (i.data() instanceof Integer r && register(r)) set.set(r);
    if (i.data() instanceof List<?> list)
      for (Object v : list) if (v instanceof Integer r && register(r)) set.set(r);
    return set;
  }

  // Whether the value of the PROPERTY at pc is the callee of a CALL on the same receiver. Such a
  // read mostly finds a method on a prototype. The search stops at a write to either register.
  boolean methodRead(int pc) {
    var p = ops.get(pc);
    for (int k = pc + 1; k < n && k <= pc + TierPolicy.METHOD_READ_SCAN; k++) {
      var i = ops.get(k);
      if (i.op() == Op.CALL && i.left() == p.dest() && i.right() == p.left()) return true;
      BitSet w = writes(k);
      if (w.get(p.dest()) || w.get(p.left())) return false;
    }
    return false;
  }

  BitSet writes(int pc) {
    var i = ops.get(pc);
    BitSet set = new BitSet();
    if (WRITES_DEST.contains(i.op()) && register(i.dest())) set.set(i.dest());
    if (i.op() == Op.UPDATE && register(i.right())) set.set(i.right());
    if (i.op() == Op.PULL && "delegate".equals(i.data()) && register(i.right())) set.set(i.right());
    return set;
  }

  BitSet nativeReads(int pc) {
    var i = ops.get(pc);
    BitSet set = new BitSet();
    int[] candidates =
        switch (i.op()) {
          case MOVE, READ_LOCAL, UPDATE, UNARY, TRUE, FALSE, OPTIONAL, PRESENT, RETURN, EXIT_LOOP ->
              new int[] {i.left()};
          case WRITE_LOCAL -> new int[] {i.left(), i.dest()};
          case ADD, LESS, BINARY -> new int[] {i.left(), i.right()};
          default -> new int[0];
        };
    for (int r : candidates) if (register(r)) set.set(r);
    return set;
  }

  BitSet nativeWrites(int pc) {
    var i = ops.get(pc);
    BitSet set = new BitSet();
    switch (i.op()) {
      case LOCALS -> {
        if (i.right() != 0) set.set(i.dest(), i.right());
      }
      case RESET_LOCALS -> set.set(i.left(), i.right());
      case VALUE, MOVE, READ_LOCAL, WRITE_LOCAL, ADD, LESS, BINARY, UNARY, SAVE_ENV ->
          set.set(i.dest());
      case UPDATE -> {
        set.set(i.dest());
        set.set(i.right());
      }
      default -> {}
    }
    return set;
  }

  // The guard site that a failed type check at entry p for register r reports.
  int site(int p, int r) {
    if (p == 0 && base >= 0 && r >= base && r < base + 64 && (params & (1L << (r - base))) != 0)
      return -1 - (r - base);
    if (p > 0 && spec.get(p - 1) && ops.get(p - 1).dest() == r) return p - 1;
    return Integer.MIN_VALUE;
  }

  boolean direct(int pc) {
    return callable(pc) && (ops.get(pc).op() == Op.CONSTRUCT || !returnsCall(pc));
  }

  // A call whose result the function returns. Baseline replaces the frame there, so only a
  // frameless entry calls it directly, as a callee that takes the caller's place.
  boolean tail(int pc) {
    return callable(pc) && ops.get(pc).op() == Op.CALL && returnsCall(pc);
  }

  private boolean callable(int pc) {
    var i = ops.get(pc);
    if (!TierPolicy.SPECIALIZED
        || i.op() != Op.CALL && i.op() != Op.CONSTRUCT
        || !(i.data() instanceof List<?> args)
        || args.size() > TierPolicy.MAX_FRAMELESS_ARITY) return false;
    for (Object r : args) if (r instanceof Integer register && spreads.get(register)) return false;
    return true;
  }

  private boolean returnsCall(int pc) {
    return BaselineCompiler.tailPosition(code, pc);
  }
}
