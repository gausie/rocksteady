package ie.gaus.rocksteady.internal.bytecode;

import static ie.gaus.rocksteady.internal.bytecode.BytecodeLinkage.*;
import static ie.gaus.rocksteady.internal.bytecode.BytecodeLinkage.Optimized.*;
import static java.lang.constant.ConstantDescs.*;

import ie.gaus.rocksteady.Engine;
import ie.gaus.rocksteady.internal.compiler.Instructions;
import ie.gaus.rocksteady.internal.compiler.Instructions.Code;
import ie.gaus.rocksteady.internal.compiler.Instructions.Handler;
import ie.gaus.rocksteady.internal.compiler.Instructions.Instruction;
import ie.gaus.rocksteady.internal.compiler.Instructions.Op;
import ie.gaus.rocksteady.internal.runtime.Frame;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import java.lang.classfile.*;
import java.lang.classfile.attribute.CodeAttribute;
import java.lang.classfile.instruction.*;
import java.lang.constant.*;
import java.lang.invoke.*;
import java.util.*;

/**
 * Compiles a whole body to one method. Registers whose values are provably or speculatively always
 * numbers or booleans live in JVM locals; every other register stays in the frame, so the runtime
 * operations shared with baseline code see exactly the state they expect.
 *
 * <p>An abstract state per register and program counter drives everything: which operations run
 * inline, which registers can be unboxed, and what to write back to the frame before an operation
 * reads it, a call suspends, a guard fails or an unsupported instruction hands over to baseline.
 */
final class OptimizingCompiler {
  // Abstract values: untouched since entry, number, boolean, uninitialized, undefined, other.
  static final int INIT = 1, D = 2, B = 4, E = 8, U = 16, O = 32;
  // Storage of a pseudo register that holds any value in an object local.
  static final byte LOCAL = 8;
  // Operations on an object whose fields live in pseudo registers instead of a heap object.
  private static final int V_OBJECT = 1,
      V_MOVE = 2,
      V_FIELD_DEFINE = 3,
      V_NESTED_DEFINE = 4,
      V_FIELD_READ = 5,
      V_NESTED_READ = 6;

  private enum Handling {
    NATIVE,
    HELPER,
    EXIT
  }

  private static final boolean CACHES = !Instructions.GENERIC;
  private static final int MAX_CODE = 7900;
  private static final SequencedMap<String, OptimizedCode> compiled =
      new LinkedHashMap<>(256, .75f, true);

  // Operations run through the same runtime method as baseline. Others hand over to baseline.
  private static final Set<Op> HELPERS =
      EnumSet.of(
          Op.GET,
          Op.SET,
          Op.INIT,
          Op.RESOLVE,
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
          Op.YIELD);
  // Only these can push a guest frame for the trampoline.
  private static final Set<Op> CHILD = EnumSet.of(Op.CALL, Op.CONSTRUCT, Op.PROPERTY, Op.PUT);
  private static final Set<Op> WRITES_DEST =
      EnumSet.of(
          Op.GET,
          Op.RESOLVE,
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
  private static final Set<Op> KILLS =
      EnumSet.of(
          Op.GET,
          Op.RESOLVE,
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
  private static final Set<String> ARITHMETIC =
      Set.of("+", "-", "*", "/", "%", "**", "&", "|", "^", "<<", ">>", ">>>");
  private static final Set<String> COMPARISON =
      Set.of("<", "<=", ">", ">=", "==", "!=", "===", "!==");
  private static final Set<Op> SPECULABLE = EnumSet.of(Op.GET, Op.PROPERTY, Op.CALL);

  private final Code code;
  private final List<Instruction> ops;
  private final int n, registers, base;
  // Frame registers, then one pseudo register per field of each object kept in locals.
  private int width;
  private final long params;
  private final BitSet spec;
  private int[][] in;
  private Handling[] handling;
  private byte[] storage; // 0 frame, D or B
  private int[] slot;
  private final BitSet entries = new BitSet(), starts = new BitSet();
  private int tempD, tempO, tempF, tempC, tempL, tempX;
  // Back edges in one run of generic code before asking for specialized code.
  private static final int LOOP = 1000;
  private boolean counting;
  // Parameters an entry from a direct call may pass unboxed.
  private int typedParams;
  // Calls whose arguments cannot be spread markers.
  private boolean spreads, readsEmpty;
  private int[] nameSites;
  private int names;
  // Per instruction inside a try statement: where a throw can land (catch and finally blocks),
  // and every place a completion that leaves a block can send control. Null outside any try.
  private int[][] guards, transfers;
  // The innermost try around each instruction, by the pc of its TRY.
  private int[] innermost;
  // Set while flow reports the edges of a throw, which never fall through.
  private boolean exceptional;

  OptimizingCompiler(Code code, long params, BitSet sites) {
    this.code = code;
    this.ops = code.instructions();
    this.n = ops.size();
    this.registers = code.registers();
    this.width = registers;
    this.base = ops.getFirst().op() == Op.LOCALS ? ops.getFirst().left() : -1;
    this.params = base < 0 ? 0 : params;
    this.spec = sites;
  }

  // Registers that flow into arithmetic or comparisons. Only their sources are worth a guard.
  static BitSet numericUses(Code code) {
    var ops = code.instructions();
    BitSet wanted = new BitSet();
    for (var i : ops) {
      switch (i.op()) {
        case ADD, LESS, BINARY -> {
          if (ARITHMETIC.contains(i.data()) || COMPARISON.contains(i.data())) {
            wanted.set(i.left());
            wanted.set(i.right());
          }
        }
        case UPDATE -> wanted.set(i.left());
        case UNARY -> {
          if ("-".equals(i.data())) wanted.set(i.left());
        }
        default -> {}
      }
    }
    boolean changed = true;
    while (changed) {
      changed = false;
      for (var i : ops)
        if ((i.op() == Op.MOVE || i.op() == Op.READ_LOCAL || i.op() == Op.WRITE_LOCAL)
            && i.left() >= 0
            && wanted.get(i.dest())
            && !wanted.get(i.left())) {
          wanted.set(i.left());
          changed = true;
        }
    }
    return wanted;
  }

  /** Definitions whose result is worth speculating on, given the registers that want numbers. */
  static BitSet speculable(Code code, BitSet wanted) {
    BitSet sites = new BitSet();
    var ops = code.instructions();
    for (int pc = 0; pc < ops.size(); pc++) {
      var i = ops.get(pc);
      if (!wanted.get(i.dest())) continue;
      if (SPECULABLE.contains(i.op())
          || (i.op() == Op.ADD || i.op() == Op.BINARY)
              && Set.of("+", "-", "*", "/", "%").contains(i.data())) sites.set(pc);
    }
    return sites;
  }

  OptimizedCode compile() {
    String key = key();
    synchronized (compiled) {
      var hit = compiled.get(key);
      if (hit != null) return hit;
    }
    // The cached form carries what the analysis found, so a hit skips the analysis too.
    byte[] payload = DiskCodeCache.load(() -> key, this::payload);
    var data = java.nio.ByteBuffer.wrap(payload);
    BitSet resumes = BitSet.valueOf(Arrays.copyOfRange(payload, 16, 16 + data.getInt(8)));
    byte[] bytes = Arrays.copyOfRange(payload, 16 + data.getInt(8), payload.length);
    MethodHandle entry, direct = null, typed = null;
    try {
      var lookup = MethodHandles.lookup().defineHiddenClass(bytes, true);
      entry =
          lookup.findStatic(
              lookup.lookupClass(),
              ENTRY_NAME,
              MethodType.methodType(boolean.class, RuntimeRealm.class, Frame.class));
      if (payload[5] != 0)
        direct =
            lookup.findStatic(
                lookup.lookupClass(),
                FRAMELESS_NAME,
                MethodType.fromMethodDescriptorString(
                    framelessType(payload[5] - 1).descriptorString(),
                    OptimizingCompiler.class.getClassLoader()));
      if (payload[6] != 0)
        typed =
            lookup.findStatic(
                lookup.lookupClass(),
                TYPED_NAME,
                MethodType.fromMethodDescriptorString(
                    typedType(payload[5] - 1, data.getInt(12), payload[6] == 2).descriptorString(),
                    OptimizingCompiler.class.getClassLoader()));
    } catch (ReflectiveOperationException e) {
      throw new AssertionError(e);
    }
    var result =
        new OptimizedCode(
            entry,
            direct,
            typed,
            resumes,
            params != 0 || !spec.isEmpty(),
            data.getInt(0),
            payload[4] != 0);
    synchronized (compiled) {
      compiled.putIfAbsent(key, result);
      if (compiled.size() > 512) compiled.pollFirstEntry();
    }
    return result;
  }

  // Typed parameters, whether locals can be read uninitialized, one more than the parameters of
  // the frameless entry (or 0), whether there is a typed entry (2 if it returns a double), the
  // length of the entries, which parameters of the typed entry are doubles, the entries, then the
  // class.
  private byte[] payload() {
    analyze();
    byte[] bytes = generate();
    byte[] resumes = entries.toByteArray();
    return java.nio.ByteBuffer.allocate(16 + resumes.length + bytes.length)
        .putInt(typedParams)
        .put((byte) (readsEmpty ? 1 : 0))
        .put((byte) (frameless == null ? 0 : arity + 1))
        .put((byte) (!typedEntry ? 0 : typedReturn ? 2 : 1))
        .put((byte) 0)
        .putInt(resumes.length)
        .putInt(typedDoubles)
        .put(resumes)
        .put(bytes)
        .array();
  }

  // Everything that shapes the emitted bytes. Realm values and binding identities never appear,
  // so a hit cannot capture another script's globals. Strings are length-prefixed.
  private String key() {
    var key =
        new StringBuilder("optimized/14/")
            .append(CACHES)
            .append('/')
            .append(code.async())
            .append(code.generator())
            .append(code.arrow())
            .append(code.usesArguments())
            .append(code.params().size())
            .append('/')
            .append(registers)
            .append('/')
            .append(code.vars().isEmpty())
            .append('/')
            .append(params)
            .append('/')
            .append(spec);
    for (var i : ops) {
      key.append(';')
          .append(i.op().ordinal())
          .append(',')
          .append(i.dest())
          .append(',')
          .append(i.left())
          .append(',')
          .append(i.right())
          .append(',');
      Object data = i.data();
      switch (data) {
        case null -> key.append('n');
        case String s -> key.append('s').append(s.length()).append(':').append(s);
        case Double x -> key.append('d').append(Double.doubleToRawLongBits(x));
        case Integer x -> key.append('i').append(x);
        case Boolean x -> key.append('b').append(x);
        case Map<?, ?> m -> key.append('m').append(m.isEmpty());
        case Handler h ->
            key.append('h')
                .append(h.catcher())
                .append(',')
                .append(h.cleanup())
                .append(',')
                .append(h.end());
        default -> key.append(data == Engine.UNDEFINED ? "u" : "o" + data.getClass().getName());
      }
    }
    return key.toString();
  }

  // ---------------------------------------------------------------- analysis

  private static boolean nativeConstant(Object data) {
    return data == null
        || data instanceof Double
        || data instanceof String
        || data instanceof Boolean
        || data == Engine.UNDEFINED;
  }

  private boolean trivialEnter(int pc) {
    var i = ops.get(pc);
    if (i.left() < 0 || !(i.data() instanceof Map<?, ?> bindings) || !bindings.isEmpty())
      return false;
    boolean vars = (i.left() != 0 || pc == 0 && i.right() == 0) && !code.vars().isEmpty();
    return !vars;
  }

  private boolean nativeBinary(int pc, int[] st) {
    var i = ops.get(pc);
    return st[i.left()] == D
        && st[i.right()] == D
        && (ARITHMETIC.contains(i.data()) || COMPARISON.contains(i.data()));
  }

  // Strict equality of values that are not both numbers: no conversion, so it cannot throw or
  // run guest code.
  private boolean strictEquality(int pc, int[] st) {
    var i = ops.get(pc);
    return i.op() == Op.BINARY
        && ("===".equals(i.data()) || "!==".equals(i.data()))
        && !nativeBinary(pc, st)
        && !spec.get(pc);
  }

  private Handling handle(int pc, int[] st) {
    var i = ops.get(pc);
    if (virtual != null && virtual[pc] != 0) return Handling.NATIVE;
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
      case RETURN -> guards[pc] != null ? Handling.HELPER : Handling.NATIVE;
      case VALUE -> nativeConstant(i.data()) ? Handling.NATIVE : Handling.HELPER;
      case UPDATE -> st[i.left()] == D ? Handling.NATIVE : Handling.HELPER;
      case UNARY ->
          "!".equals(i.data()) || "-".equals(i.data()) && st[i.left()] == D
              ? Handling.NATIVE
              : Handling.HELPER;
      case ENTER -> trivialEnter(pc) ? Handling.NATIVE : Handling.HELPER;
      case EXIT_LOOP -> i.right() == 0 ? Handling.NATIVE : Handling.HELPER;
      default -> HELPERS.contains(i.op()) ? Handling.HELPER : Handling.EXIT;
    };
  }

  private boolean register(int r) {
    return r >= 0 && r < registers;
  }

  // An over-approximation: spilling a register that is not read only costs a store.
  private BitSet reads(int pc) {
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

  private BitSet writes(int pc) {
    var i = ops.get(pc);
    BitSet set = new BitSet();
    if (WRITES_DEST.contains(i.op()) && register(i.dest())) set.set(i.dest());
    if (i.op() == Op.UPDATE && register(i.right())) set.set(i.right());
    if (i.op() == Op.PULL && "delegate".equals(i.data()) && register(i.right())) set.set(i.right());
    return set;
  }

  private boolean speculated(int pc, int[] st) {
    if (!spec.get(pc)) return false;
    var i = ops.get(pc);
    return switch (handle(pc, st)) {
      case HELPER -> SPECULABLE.contains(i.op());
      case NATIVE ->
          (i.op() == Op.ADD || i.op() == Op.BINARY)
              && Set.of("+", "-", "*", "/", "%").contains(i.data())
              && !nativeBinary(pc, st);
      case EXIT -> false;
    };
  }

  private static int copy(int s) {
    return (s & INIT) != 0 ? (s & ~INIT) | O : s;
  }

  private static int target(Instruction i) {
    return (Integer) i.data();
  }

  private interface Edge {
    void to(int pc, int[] state);
  }

  /** The state after the instruction on its fallthrough path, or null if it never falls through. */
  private int[] after(int pc, int[] st) {
    if (st != in[pc]) throw new AssertionError("State after an unsettled instruction");
    return fallthrough[pc];
  }

  // A throw inside a try can reach its handlers from any instruction, with the state before it.
  private void flow(int pc, int[] st, Edge edge) {
    flowNormal(pc, st, edge);
    if (guards[pc] == null || handle(pc, st) == Handling.EXIT) return;
    exceptional = true;
    for (int to : guards[pc]) edge.to(to, st);
    exceptional = false;
  }

  // Completions that leave a try block go wherever the runtime's unwinding sends them.
  private boolean dynamic(int pc) {
    var i = ops.get(pc);
    return switch (i.op()) {
      case COMPLETE, RESUME -> true;
      case RETURN -> guards[pc] != null;
      case EXIT_LOOP -> i.right() != 0;
      default -> false;
    };
  }

  // Where a dynamic completion goes when it does not reach its usual target.
  private int expected(int pc) {
    var i = ops.get(pc);
    return switch (i.op()) {
      case COMPLETE -> {
        var h = (Handler) ops.get(innermost[pc]).data();
        yield h.cleanup() >= 0 ? h.cleanup() : h.end();
      }
      case RESUME -> pc + 1;
      case RETURN -> n;
      default -> target(i);
    };
  }

  private void flowNormal(int pc, int[] st, Edge edge) {
    var i = ops.get(pc);
    int a = i.left(), b = i.right(), d = i.dest();
    int[] out = st.clone();
    switch (handle(pc, st)) {
      case EXIT -> {
        return;
      }
      case HELPER -> {
        writes(pc).stream().forEach(r -> out[r] = O);
        if (speculated(pc, st)) out[d] = D;
        if (i.op() == Op.THROW) return;
        if (dynamic(pc)) {
          edge.to(expected(pc), out);
          for (int to : transfers[pc]) edge.to(to, out);
          return;
        }
        edge.to(pc + 1, out);
        if (i.op() == Op.NEXT) edge.to(target(i), out);
        return;
      }
      case NATIVE -> {}
    }
    if (virtual != null && virtual[pc] != 0) {
      switch (virtual[pc]) {
        case V_FIELD_DEFINE -> out[field[pc]] = copy(st[b]);
        case V_FIELD_READ -> out[d] = copy(st[field[pc]]);
        case V_NESTED_DEFINE -> {}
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
      case UNARY -> out[d] = "!".equals(i.data()) ? B : D;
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

  private void analyze() {
    states();
    if (CACHES && virtualize()) states();
    layout();
  }

  // Per instruction, how it acts on an object kept in locals, and the field it uses.
  private int[] virtual, field;

  /**
   * Finds object literals that never leave one straight run of instructions: only their own
   * property definitions and reads of defined properties touch them, and no frame or baseline code
   * can see them. Their fields become pseudo registers and the objects are never built.
   */
  private boolean virtualize() {
    BitSet sites = new BitSet();
    for (int pc = 0; pc < n; pc++)
      if (in[pc] != null && ops.get(pc).op() == Op.OBJECT && ops.get(pc).data() == null)
        sites.set(pc);
    if (sites.isEmpty()) return false;
    // A run starts wherever control can arrive other than by falling through.
    int[] preds = new int[n + 1];
    BitSet leaders = new BitSet();
    leaders.set(0);
    for (int pc = 0; pc < n; pc++) {
      if (in[pc] == null) continue;
      for (int to : successors[pc]) {
        preds[to]++;
        if (to != pc + 1) leaders.set(to);
      }
    }
    for (int pc = 1; pc <= n; pc++) if (preds[pc] != 1) leaders.set(pc);
    BitSet escaped = new BitSet();
    int[] kinds = new int[n];
    Map<String, Integer> pseudo = new HashMap<>();
    int[] fields = new int[n];
    while (true) {
      Arrays.fill(kinds, 0);
      boolean changed = false;
      for (int start = 0; start < n; start = leaders.nextSetBit(start + 1)) {
        if (start < 0) break;
        int end = leaders.nextSetBit(start + 1);
        if (end < 0 || end > n) end = n;
        int site = sites.nextSetBit(start);
        if (site < 0 || site >= end) continue;
        changed |= walk(start, end, escaped, kinds, pseudo, fields, false);
      }
      if (!changed) break;
    }
    boolean any = false;
    for (int k : kinds) any |= k == V_OBJECT;
    if (!any) return false;
    pseudo.clear();
    for (int start = 0; start < n; start = leaders.nextSetBit(start + 1)) {
      if (start < 0) break;
      int end = leaders.nextSetBit(start + 1);
      if (end < 0 || end > n) end = n;
      int site = sites.nextSetBit(start);
      if (site < 0 || site >= end) continue;
      walk(start, end, escaped, kinds, pseudo, fields, true);
    }
    virtual = kinds;
    field = fields;
    width = registers + pseudo.size();
    return true;
  }

  // One straight run. Returns true if it found another object that must be real.
  private boolean walk(
      int start,
      int end,
      BitSet escaped,
      int[] kinds,
      Map<String, Integer> pseudo,
      int[] fields,
      boolean assign) {
    Map<Integer, Integer> alias = new HashMap<>();
    Map<Integer, Map<String, Integer>> shapes = new HashMap<>();
    boolean[] changed = {false};
    java.util.function.IntConsumer escape =
        site -> {
          if (!escaped.get(site)) {
            escaped.set(site);
            changed[0] = true;
          }
        };
    for (int pc = start; pc < end; pc++) {
      if (in[pc] == null) break;
      var i = ops.get(pc);
      int a = i.left(), b = i.right(), d = i.dest();
      Integer source = alias.get(a);
      switch (i.op()) {
        case OBJECT -> {
          alias.remove(d);
          if (i.data() == null && !escaped.get(pc) && register(d)) {
            alias.put(d, pc);
            shapes.put(pc, new HashMap<>());
            kinds[pc] = V_OBJECT;
          }
          continue;
        }
        case MOVE -> {
          if (source != null) {
            alias.put(d, source);
            kinds[pc] = V_MOVE;
            continue;
          }
        }
        case DEFINE -> {
          Integer value = alias.get(b);
          if (source != null && i.data() instanceof String key) {
            if (value != null && value.equals(source)) escape.accept(source);
            else if (value != null) {
              shapes.get(source).put(key, value);
              kinds[pc] = V_NESTED_DEFINE;
              continue;
            } else {
              shapes.get(source).put(key, -1);
              kinds[pc] = V_FIELD_DEFINE;
              if (assign) fields[pc] = pseudo.computeIfAbsent(source + "/" + key, k -> width());
              continue;
            }
          }
        }
        case PROPERTY -> {
          if (source != null
              && b == 0
              && i.data() instanceof String key
              && shapes.get(source).get(key) instanceof Integer found) {
            if (found >= 0) {
              alias.put(d, found);
              kinds[pc] = V_NESTED_READ;
            } else {
              alias.remove(d);
              kinds[pc] = V_FIELD_READ;
              if (assign) fields[pc] = pseudo.get(source + "/" + key);
            }
            continue;
          }
        }
        default -> {}
      }
      // Anything else that sees one of these objects needs it built.
      BitSet seen =
          switch (handling[pc]) {
            case HELPER -> reads(pc);
            case NATIVE -> nativeReads(pc);
            case EXIT -> {
              var all = new BitSet();
              all.set(0, registers);
              yield all;
            }
          };
      int[] st = in[pc];
      boolean frame =
          handling[pc] == Handling.HELPER
                  && (CHILD.contains(i.op()) || i.op() == Op.YIELD || speculated(pc, st))
              || handling[pc] == Handling.NATIVE && speculated(pc, st);
      if (frame && pc + 1 <= n) seen.or(live[pc + 1]);
      for (int to : successors[pc]) if (to != pc + 1) seen.or(live[to]);
      if (guards[pc] != null) for (int to : guards[pc]) seen.or(live[to]);
      for (var entry : alias.entrySet())
        if (seen.get(entry.getKey())) escape.accept(entry.getValue());
      BitSet written = handling[pc] == Handling.NATIVE ? nativeWrites(pc) : writes(pc);
      written.stream().forEach(alias::remove);
    }
    if (end <= n && end > start && in[end - 1] != null)
      for (var entry : alias.entrySet())
        if (live[end].get(entry.getKey())) escape.accept(entry.getValue());
    return changed[0];
  }

  private int pseudoCount;

  private int width() {
    return registers + pseudoCount++;
  }

  private BitSet nativeReads(int pc) {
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

  private BitSet nativeWrites(int pc) {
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

  private void regions() {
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

  private void states() {
    if (guards == null) regions();
    in = new int[n + 1][];
    int[] initial = new int[width];
    Arrays.fill(initial, INIT);
    // A call fills the registers after the parameters (and arguments object) with EMPTY.
    if (base >= 0) {
      int locals = base + code.params().size() + (code.usesArguments() ? 1 : 0);
      for (int r = locals; r < registers; r++) initial[r] = E;
    }
    for (int k = 0; k < 64 && base >= 0 && base + k < registers; k++)
      if ((params & (1L << k)) != 0) initial[base + k] = D;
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

  private void layout() {
    // Entries: the start, after each call that may push a frame, and each loop header.
    entries.set(0);
    for (int pc = 0; pc < n; pc++) {
      if (in[pc] == null) continue;
      var i = ops.get(pc);
      if (handling[pc] == Handling.HELPER
          && (CHILD.contains(i.op()) || i.op() == Op.YIELD)
          && in[pc + 1] != null) entries.set(pc + 1);
      // Handlers and completions leave this method and come back through the frame.
      if (guards[pc] != null) for (int to : guards[pc]) if (in[to] != null) entries.set(to);
      if (handling[pc] == Handling.HELPER && dynamic(pc))
        for (int to : transfers[pc]) if (to < n && in[to] != null) entries.set(to);
      if (handling[pc] == Handling.NATIVE
          && switch (i.op()) {
            case JUMP, TRUE, FALSE, OPTIONAL, PRESENT, EXIT_LOOP -> true;
            default -> false;
          }
          && target(i) <= pc
          && in[target(i)] != null) entries.set(target(i));
    }
    entries.clear(n);
    for (var i : ops) if (i.op() == Op.SPREAD) spreads = true;
    planFrameless();

    // Blocks: straight runs of native instructions charged at once.
    starts.set(0);
    entries.stream().forEach(starts::set);
    for (int pc = 0; pc < n; pc++) {
      if (in[pc] == null) continue;
      var i = ops.get(pc);
      switch (handling[pc]) {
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
              if (impure(pc)) starts.set(pc + 1);
            }
          }
        }
      }
    }

    // Storage: a register is unboxed if every value it holds is a number (or boolean) or a
    // constant the code can rematerialize, and wherever the frame needs it the state is exact.
    int[] union = new int[width];
    for (int pc = 0; pc <= n; pc++)
      if (in[pc] != null) for (int r = 0; r < width; r++) union[r] |= in[pc][r];
    storage = new byte[width];
    for (int r = 0; r < width; r++) {
      if ((union[r] & ~(INIT | D | E | U)) == 0 && (union[r] & D) != 0) storage[r] = D;
      else if ((union[r] & ~(INIT | B | E | U)) == 0 && (union[r] & B) != 0) storage[r] = B;
    }
    visitFrameUses(
        (r, s) -> {
          if (storage[r] != 0 && Integer.bitCount(s) > 1) storage[r] = 0;
        });
    for (int r = registers; r < width; r++) if (storage[r] == 0) storage[r] = LOCAL;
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
    if (frameless != null) planTyped();
    counting = params == 0 && spec.isEmpty() && !numericUses(code).isEmpty();
    for (int k = 0; k < 4 && base >= 0; k++) {
      int r = base + k;
      if ((params & (1L << k)) != 0 && register(r) && storage[r] == D && live[0].get(r))
        typedParams |= 1 << k;
    }
    nameSites = new int[n];
    for (int pc = 0; pc < n; pc++) {
      if (ops.get(pc).op() == Op.GET) nameSites[pc] = names++;
    }
    visitFrameUses(
        (r, st) -> {
          if ((st & E) != 0 && storage[r] == 0) readsEmpty = true;
        });
  }

  private BitSet[] live;

  // Registers that baseline or optimized code may read before writing them. Only these need a
  // value in the frame when control leaves, and only these are reloaded on entry.
  // Successors of each instruction and its state on the fallthrough path, once states settle.
  private int[][] successors;
  private int[][] fallthrough;

  private void liveness() {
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
    var i = ops.get(pc);
    int a = i.left(), b = i.right(), d = i.dest();
    switch (handling[pc]) {
      case EXIT -> set.set(0, registers);
      case HELPER -> {
        if (KILLS.contains(i.op()) && register(d)) set.clear(d);
        set.or(reads(pc));
      }
      case NATIVE -> {
        if (virtual != null && virtual[pc] != 0) {
          switch (virtual[pc]) {
            case V_FIELD_DEFINE -> {
              set.clear(field[pc]);
              set.set(b);
            }
            case V_FIELD_READ -> {
              set.clear(d);
              set.set(field[pc]);
            }
            case V_NESTED_DEFINE -> {}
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

  private static BitSet minus(BitSet set, BitSet removed) {
    var result = (BitSet) set.clone();
    result.andNot(removed);
    return result;
  }

  private static BitSet minus(BitSet set, int removed) {
    var result = (BitSet) set.clone();
    result.clear(removed);
    return result;
  }

  private interface Use {
    void at(int register, int state);
  }

  // Every point where a register's value must be in the frame or loaded in boxed form.
  private void visitFrameUses(Use use) {
    for (int pc = 0; pc < n; pc++) {
      int[] st = in[pc];
      if (st == null) continue;
      var i = ops.get(pc);
      int a = i.left(), d = i.dest();
      if (throwsToHandler(pc)) reach(guards[pc]).stream().forEach(r -> use.at(r, st[r]));
      if (handsOverBlock(pc)) live[pc].stream().forEach(r -> use.at(r, st[r]));
      switch (handling[pc]) {
        case EXIT -> live[pc].stream().forEach(r -> use.at(r, st[r]));
        case HELPER -> {
          reads(pc).stream().forEach(r -> use.at(r, st[r]));
          if (dynamic(pc)) reach(transfers[pc]).stream().forEach(r -> use.at(r, st[r]));
          int[] out = after(pc, st);
          if (out == null) break;
          if (CHILD.contains(i.op()) || i.op() == Op.YIELD)
            suspended(pc).stream().forEach(r -> use.at(r, out[r]));
          if (speculated(pc, st)) minus(live[pc + 1], d).stream().forEach(r -> use.at(r, out[r]));
        }
        case NATIVE -> {
          if (virtual != null && virtual[pc] != 0) {
            if (virtual[pc] == V_FIELD_DEFINE) {
              use.at(i.right(), st[i.right()]);
              use.at(field[pc], copy(st[i.right()]));
            } else if (virtual[pc] == V_FIELD_READ) {
              use.at(field[pc], st[field[pc]]);
              use.at(d, copy(st[field[pc]]));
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
              if (nativeBinary(pc, st)) break;
              use.at(a, st[a]);
              use.at(i.right(), st[i.right()]);
              if (speculated(pc, st)) {
                int[] out = after(pc, st);
                minus(live[pc + 1], d).stream().forEach(r -> use.at(r, out[r]));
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
    entries.stream().forEach(p -> live[p].stream().forEach(r -> use.at(r, in[p][r])));
  }

  private final Map<int[], BitSet> reached = new IdentityHashMap<>();

  // Registers live at any of the targets.
  private BitSet reach(int[] targets) {
    return reached.computeIfAbsent(
        targets,
        t -> {
          var set = new BitSet();
          for (int to : t) set.or(live[to]);
          return set;
        });
  }

  // What the frame must hold when this activation stops for a child frame or a yield, including
  // anything a catch or finally block will read if the child throws or the generator is resumed
  // with a throw.
  private BitSet suspended(int pc) {
    var set = minus(live[pc + 1], writes(pc));
    if (guards[pc] != null) set.or(reach(guards[pc]));
    return set;
  }

  private int blockLength(int pc) {
    int end = starts.nextSetBit(pc + 1);
    return (end < 0 || end > n ? n : end) - pc;
  }

  // A catch or finally block in this activation could see the effects of the instructions
  // before the one where the budget runs out, so a block in a try that the slice cannot cover
  // whole runs in baseline, one instruction at a time.
  private boolean handsOverBlock(int pc) {
    return guards[pc] != null
        && in[pc] != null
        && handling[pc] == Handling.NATIVE
        && starts.get(pc)
        && blockLength(pc) > 1;
  }

  // Instructions inside a try that can throw, so their registers must reach the frame first.
  private boolean throwsToHandler(int pc) {
    return guards[pc] != null
        && in[pc] != null
        && switch (handling[pc]) {
          case HELPER -> true;
          case NATIVE -> starts.get(pc) || impure(pc);
          case EXIT -> false;
        };
  }

  // A register untouched since entry may hold the EMPTY marker of an uninitialized binding.
  private static boolean maybeEmpty(int s) {
    return (s & (E | INIT)) != 0;
  }

  // Instructions that may throw or run guest code end their charged block.
  private boolean impure(int pc) {
    var i = ops.get(pc);
    int[] st = in[pc];
    return switch (i.op()) {
      case READ_LOCAL -> maybeEmpty(st[i.left()]);
      case WRITE_LOCAL -> i.right() != 0 || maybeEmpty(st[i.dest()]);
      case ADD, LESS, BINARY -> !nativeBinary(pc, st) && !strictEquality(pc, st);
      default -> false;
    };
  }

  // ---------------------------------------------------------------- emission

  private byte[] generate() {
    byte[] bytes;
    try {
      if (frameless != null) entryInits();
      bytes =
          ClassFile.of()
              .build(
                  OPTIMIZED,
                  c -> {
                    c.withMethodBody(ENTRY_NAME, ENTRY, ClassFile.ACC_STATIC, this::emit);
                    if (frameless != null) framelessEntry(c, false);
                    if (typedEntry) framelessEntry(c, true);
                  });
    } catch (IllegalArgumentException e) {
      // The JVM's own 64 KiB method limit.
      throw new TooLarge();
    }
    // HotSpot does not JIT very large methods, which would be slower than baseline chunks.
    for (var method : ClassFile.of().parse(bytes).methods())
      if (((CodeAttribute) method.code().orElseThrow()).codeLength() > MAX_CODE)
        throw new TooLarge();
    return bytes;
  }

  static final class TooLarge extends RuntimeException {
    TooLarge() {
      super(null, null, false, false);
    }
  }

  private Label[] labels;
  private CodeBuilder out;

  private void emit(CodeBuilder out) {
    this.out = out;
    labels = new Label[n + 1];
    Arrays.setAll(labels, k -> out.newLabel());
    out.aload(1).getfield(FRAME, "regs", CD_Object.arrayType()).astore(2);
    out.iconst_0().istore(tempL);
    for (int r = 0; r < width; r++) {
      if (storage[r] == D) out.dconst_0().dstore(slot[r]);
      else if (storage[r] == B) out.iconst_0().istore(slot[r]);
      else if (storage[r] == LOCAL) out.aconst_null().astore(slot[r]);
    }
    Label refuse = out.newLabel();
    List<SwitchCase> cases = new ArrayList<>();
    Map<Integer, Label> resumes = new TreeMap<>();
    entries.stream()
        .forEach(
            p -> {
              Label l = out.newLabel();
              resumes.put(p, l);
              cases.add(SwitchCase.of(p, l));
            });
    out.aload(1).getfield(FRAME, "pc", CD_int).lookupswitch(refuse, cases);
    out.labelBinding(refuse).iconst_0().ireturn();
    redispatch = out.newLabel();
    Map<String, Label> handlers = new LinkedHashMap<>();
    Map<String, int[]> handlerStates = new HashMap<>();
    Map<String, BitSet> handlerRegisters = new HashMap<>();
    resumes.forEach(
        (p, l) -> {
          out.labelBinding(l);
          resume(p);
          out.goto_(labels[p]);
        });
    for (int pc = 0; pc < n; pc++) {
      out.labelBinding(labels[pc]);
      if (in[pc] == null) continue;
      if (handsOverBlock(pc)) {
        Label whole = out.newLabel();
        out.aload(0).loadConstant(blockLength(pc));
        CHARGE_WHOLE.emit(out).ifne(whole);
        spillAll(in[pc], live[pc]);
        out.aload(0).aload(1).loadConstant(pc);
        EXIT.emit(out).iconst_1().ireturn();
        out.labelBinding(whole);
      } else if (handling[pc] == Handling.NATIVE && starts.get(pc)) {
        out.aload(0).aload(1).loadConstant(pc).loadConstant(blockLength(pc));
        CHARGE_BLOCK.emit(out);
      }
      switch (handling[pc]) {
        case EXIT -> {
          spillAll(in[pc], live[pc]);
          out.aload(0).aload(1).loadConstant(pc);
          EXIT.emit(out).iconst_1().ireturn();
        }
        case HELPER -> helper(pc);
        case NATIVE -> nativeOp(pc);
      }
      if (throwsToHandler(pc)) {
        // One handler per distinct set of registers to save, which consecutive instructions
        // usually share.
        var saved = new BitSet();
        var key = new StringBuilder();
        for (int r : reach(guards[pc]).stream().toArray()) {
          int st = in[pc][r];
          if (r >= registers || storage[r] == 0 || storage[r] == LOCAL || st == INIT || st == 0)
            continue;
          saved.set(r);
          key.append(r).append(':').append(st).append(',');
        }
        String id = key.toString();
        Label handler = handlers.computeIfAbsent(id, k -> out.newLabel());
        handlerStates.putIfAbsent(id, in[pc]);
        handlerRegisters.putIfAbsent(id, saved);
        out.exceptionCatch(labels[pc], labels[pc + 1], handler, JS_EXCEPTION);
      }
    }
    out.labelBinding(labels[n]);
    out.aload(1);
    FINISH.emit(out).iconst_1().ireturn();
    // A throw caught by this activation's own try statements continues here, without unwinding
    // the JVM stack, so a try in a directly called function stays in that function.
    handlers.forEach(
        (id, label) -> {
          out.labelBinding(label).astore(tempX);
          spillAll(handlerStates.get(id), handlerRegisters.get(id));
          out.aload(0).aload(1).aload(tempX);
          CAUGHT.emit(out).goto_(redispatch);
        });
    // Completions that leave a try block resume at the frame's pc, or leave if it has no entry.
    Label leave = out.newLabel();
    out.labelBinding(redispatch);
    out.aload(1).getfield(FRAME, "pc", CD_int).lookupswitch(leave, cases);
    out.labelBinding(leave).iconst_1().ireturn();
  }

  private Label redispatch;

  private int site(int p, int r) {
    if (p == 0 && base >= 0 && r >= base && r < base + 64 && (params & (1L << (r - base))) != 0)
      return -1 - (r - base);
    if (p > 0 && spec.get(p - 1) && ops.get(p - 1).dest() == r) return p - 1;
    return Integer.MIN_VALUE;
  }

  // The frame holds every register on entry. Check what the code assumes and unbox.
  private void resume(int p) {
    if (p == 0 && typedParams != 0) {
      Label boxed = out.newLabel();
      out.aload(1).getfield(FRAME, "typedArgs", CD_int).ifeq(boxed);
      for (int k = 0; k < 4; k++) {
        if ((typedParams & (1 << k)) == 0) continue;
        Label next = out.newLabel(), typed = out.newLabel();
        out.aload(1).getfield(FRAME, "typedArgs", CD_int).loadConstant(1 << k).iand().ifne(typed);
        resumeRegister(0, base + k);
        out.goto_(next).labelBinding(typed);
        out.aload(1).getfield(FRAME, "d" + k, CD_double).dstore(slot[base + k]);
        out.labelBinding(next);
      }
      for (int r = live[0].nextSetBit(0); r >= 0; r = live[0].nextSetBit(r + 1))
        if (r < base || r >= base + 4 || (typedParams & (1 << (r - base))) == 0)
          resumeRegister(0, r);
      out.aload(1).iconst_0().putfield(FRAME, "typedArgs", CD_int);
      out.goto_(labels[0]).labelBinding(boxed);
    }
    for (int r = live[p].nextSetBit(0); r >= 0; r = live[p].nextSetBit(r + 1)) resumeRegister(p, r);
  }

  private void resumeRegister(int p, int r) {
    {
      int s = in[p][r];
      if (r >= registers || s != D && s != B) return;
      Label ok = out.newLabel();
      ClassDesc type = s == D ? CD_Double : CD_Boolean;
      out.aload(2).loadConstant(r).aaload().instanceOf(type).ifne(ok);
      out.aload(0).aload(1).loadConstant(p).loadConstant(site(p, r));
      DEOPTIMIZE.emit(out).iconst_1().ireturn();
      out.labelBinding(ok);
      if (storage[r] == D)
        out.aload(2)
            .loadConstant(r)
            .aaload()
            .checkcast(CD_Double)
            .invokevirtual(CD_Double, "doubleValue", MethodTypeDesc.of(CD_double))
            .dstore(slot[r]);
      else if (storage[r] == B)
        out.aload(2)
            .loadConstant(r)
            .aaload()
            .checkcast(CD_Boolean)
            .invokevirtual(CD_Boolean, "booleanValue", MethodTypeDesc.of(CD_boolean))
            .istore(slot[r]);
    }
  }

  private void spill(int r, int s) {
    // Pseudo registers are never live where the frame is needed.
    if (r >= registers || storage[r] == 0 || storage[r] == LOCAL || s == INIT || s == 0) return;
    if (Integer.bitCount(s) != 1) throw new AssertionError("Inexact state");
    out.aload(2).loadConstant(r);
    constantOrLocal(r, s);
    out.aastore();
  }

  private void spillAll(int[] st, BitSet registers) {
    registers.stream().forEach(r -> spill(r, st[r]));
  }

  // Push the boxed value of an unboxed register in an exact state.
  private void constantOrLocal(int r, int s) {
    switch (s) {
      case D -> BOX.emit(out.dload(slot[r]));
      case B ->
          out.iload(slot[r])
              .invokestatic(CD_Boolean, "valueOf", MethodTypeDesc.of(CD_Boolean, CD_boolean));
      case E -> out.getstatic(SUPPORT, "EMPTY", CD_Object);
      case U -> out.getstatic(SUPPORT, "UNDEFINED_VALUE", CD_Object);
      case INIT -> {
        // Untouched since entry: a frameless call still has it as an argument, if anywhere.
        if (!emittingFrameless) out.aload(2).loadConstant(r).aaload();
        else if (parameter(r)) out.aload(argument(r));
        else out.aconst_null();
      }
      default -> throw new AssertionError("Inexact state");
    }
  }

  private void loadObject(int r, int s) {
    if (storage[r] == 0) out.aload(2).loadConstant(r).aaload();
    else if (storage[r] == LOCAL
        && emittingFrameless
        && (s == INIT && !parameter(r) && r < registers || s == E)) entryValue(r, s);
    else if (storage[r] == LOCAL) out.aload(slot[r]);
    else constantOrLocal(r, s);
  }

  // A boxed register, from the frame or an object local.
  private void loadBoxed(int r) {
    if (storage[r] == LOCAL) out.aload(slot[r]);
    else out.aload(2).loadConstant(r).aaload();
  }

  private void loadDouble(int r) {
    if (storage[r] == D) out.dload(slot[r]);
    else {
      loadBoxed(r);
      out.checkcast(CD_Double)
          .invokevirtual(CD_Double, "doubleValue", MethodTypeDesc.of(CD_double));
    }
  }

  private void loadBoolean(int r) {
    if (storage[r] == B) out.iload(slot[r]);
    else {
      loadBoxed(r);
      out.checkcast(CD_Boolean)
          .invokevirtual(CD_Boolean, "booleanValue", MethodTypeDesc.of(CD_boolean));
    }
  }

  private void storeObject(int r) {
    if (storage[r] == LOCAL) out.astore(slot[r]);
    else if (storage[r] != 0) throw new AssertionError("Boxed value in unboxed register");
    else out.astore(tempO).aload(2).loadConstant(r).aload(tempO).aastore();
  }

  private void storeDouble(int r) {
    if (storage[r] == D) out.dstore(slot[r]);
    else if (storage[r] == 0 || storage[r] == LOCAL) {
      BOX.emit(out);
      storeObject(r);
    } else throw new AssertionError("Number in boolean register");
  }

  private void storeBoolean(int r) {
    if (storage[r] == B) out.istore(slot[r]);
    else if (storage[r] == 0 || storage[r] == LOCAL) {
      out.invokestatic(CD_Boolean, "valueOf", MethodTypeDesc.of(CD_Boolean, CD_boolean));
      storeObject(r);
    } else throw new AssertionError("Boolean in number register");
  }

  // Record a constant write. Unboxed registers rematerialize it when the frame needs it.
  private void storeConstant(int r, int s) {
    if (storage[r] == LOCAL) {
      constantOrLocal(r, s);
      out.astore(slot[r]);
      return;
    }
    if (storage[r] != 0) return;
    out.aload(2).loadConstant(r);
    constantOrLocal(r, s);
    out.aastore();
  }

  // Copy a register in any exact or boxed state.
  private void copy(int from, int to, int s) {
    int v = copy(s);
    if (storage[to] != 0 && storage[to] != LOCAL && (v == E || v == U)) return;
    if (storage[to] == D) {
      loadDouble(from);
      out.dstore(slot[to]);
    } else if (storage[to] == B) {
      loadBoolean(from);
      out.istore(slot[to]);
    } else {
      loadObject(from, s);
      storeObject(to);
    }
  }

  private void setPc(int pc) {
    if (emittingFrameless) activation(out).loadConstant(pc).putfield(ACTIVATION, "pc", CD_int);
    else out.aload(1).loadConstant(pc).putfield(FRAME, "pc", CD_int);
  }

  private boolean direct(int pc) {
    return callable(pc) && !returnsCall(pc);
  }

  // A call whose result is returned. Baseline replaces the frame there, so only a frameless
  // entry calls it directly, as a callee that takes the caller's place.
  private boolean tail(int pc) {
    return callable(pc) && returnsCall(pc);
  }

  private boolean callable(int pc) {
    var i = ops.get(pc);
    return CACHES
        && i.op() == Op.CALL
        && !spreads
        && i.data() instanceof List<?> args
        && args.size() <= MAX_FRAMELESS_ARITY;
  }

  private boolean returnsCall(int pc) {
    return !code.async()
        && !code.generator()
        && BaselineCompiler.returnsCall(ops, pc + 1, ops.get(pc).dest());
  }

  // A plain closure runs as a JVM call with its arguments passed straight from this frame's
  // registers, numbers unboxed where both sides allow it.
  @SuppressWarnings("unchecked")
  private void directCall(int pc, Label general, Label done) {
    var i = ops.get(pc);
    int[] st = in[pc];
    int d = i.dest();
    boolean unboxed = speculated(pc, st) && storage[d] == D;
    // Without a frame if the callee can run that way now.
    Label declined = out.newLabel(), returned = out.newLabel();
    framelessCall(pc);
    out.astore(tempO).aload(tempO).getstatic(REALM, "DECLINED", CD_Object).if_acmpeq(declined);
    out.aload(tempO).getstatic(REALM, "SUSPENDED", CD_Object).if_acmpne(returned);
    out.aload(0).aload(1).loadConstant(d);
    ADOPT.emit(out).goto_(done);
    out.labelBinding(returned);
    if (unboxed) {
      Label boxed = out.newLabel();
      out.aload(tempO).instanceOf(CD_Double).ifeq(boxed);
      out.aload(tempO)
          .checkcast(CD_Double)
          .invokevirtual(CD_Double, "doubleValue", MethodTypeDesc.of(CD_double))
          .dstore(slot[d])
          .goto_(labels[pc + 1])
          .labelBinding(boxed);
    }
    out.aload(2).loadConstant(d).aload(tempO).aastore().goto_(done);
    out.labelBinding(declined);
    out.aload(0).aload(1);
    loadObject(i.left(), st[i.left()]);
    out.loadConstant(pc).loadConstant(d);
    ENTER_CALL.emit(out).astore(tempF).aload(tempF).ifnull(general);
    if (i.right() >= 0) {
      out.aload(0).aload(tempF);
      loadObject(i.right(), st[i.right()]);
      RECEIVER.emit(out);
    }
    var args = (List<Integer>) i.data();
    for (int k = 0; k < args.size(); k++) {
      int r = args.get(k);
      out.aload(0).aload(tempF).loadConstant(k);
      if (st[r] == D) {
        loadDouble(r);
        NUMBER_ARGUMENT.emit(out);
      } else {
        loadObject(r, st[r]);
        ARGUMENT.emit(out);
      }
    }
    boolean number = speculated(pc, st) && storage[d] == D;
    out.aload(0).aload(1).aload(tempF).loadConstant(number ? 1 : 0);
    BEGIN_CALL.emit(out).astore(tempC).aload(tempC).ifnull(done);
    out.aload(0).aload(1).aload(tempF);
    out.aload(tempC)
        .aload(0)
        .aload(tempF)
        .invokedynamic(
            DynamicCallSiteDesc.of(
                LINK_CALL, "run", MethodTypeDesc.of(CD_boolean, CODE, REALM, FRAME)));
    out.loadConstant(d);
    if (number) {
      Label missed = out.newLabel();
      END_NUMBER.emit(out).dstore(slot[d]);
      out.aload(1).getfield(FRAME, "missed", CD_boolean).ifne(missed);
      out.goto_(labels[pc + 1]).labelBinding(missed);
      out.aload(1).iconst_0().putfield(FRAME, "missed", CD_boolean).goto_(done);
    } else END_CALL.emit(out).goto_(done);
  }

  private void helper(int pc) {
    var i = ops.get(pc);
    int[] st = in[pc];
    Label done = null;
    if (direct(pc)) {
      Label general = out.newLabel();
      done = out.newLabel();
      directCall(pc, general, done);
      out.labelBinding(general);
    }
    reads(pc).stream().forEach(r -> spill(r, st[r]));
    setPc(pc);
    if (CACHES && i.op() == Op.PROPERTY)
      out.aload(0)
          .aload(1)
          .invokedynamic(
              DynamicCallSiteDesc.of(LINK, "read" + pc, MethodTypeDesc.of(CD_void, REALM, FRAME)));
    else if (CACHES && i.op() == Op.PUT)
      out.aload(0)
          .aload(1)
          .invokedynamic(
              DynamicCallSiteDesc.of(LINK, "write" + pc, MethodTypeDesc.of(CD_void, REALM, FRAME)));
    else if (CACHES && i.op() == Op.GET)
      CACHED_GET.emit(out.aload(0).aload(1).loadConstant(nameSites[pc]).loadConstant(names));
    else if (i.op() == Op.CALL) CALL_OPTIMIZED.emit(out.aload(0).aload(1));
    else out.aload(0).aload(1).invokevirtual(REALM, operation(i.op()), BytecodeLinkage.OP);
    if (i.op() == Op.THROW) {
      out.iconst_1().ireturn();
      return;
    }
    if (dynamic(pc)) {
      int to = expected(pc);
      out.aload(1).getfield(FRAME, "pc", CD_int).loadConstant(to).if_icmpeq(labels[to]);
      spillAll(st, reach(transfers[pc]));
      out.goto_(redispatch);
      return;
    }
    if (done != null) out.labelBinding(done);
    int[] after = after(pc, st);
    if (i.op() == Op.YIELD) {
      // The generator or async function is suspended. It resumes at the next instruction.
      spillAll(after, suspended(pc));
      out.iconst_1().ireturn();
      return;
    }
    if (CHILD.contains(i.op())) {
      Label run = out.newLabel();
      HAS_CHILD.emit(out.aload(1)).ifeq(run);
      spillAll(after, suspended(pc));
      out.iconst_1().ireturn();
      out.labelBinding(run);
    }
    if (i.op() == Op.NEXT)
      out.aload(1).getfield(FRAME, "pc", CD_int).loadConstant(pc + 1).if_icmpne(labels[target(i)]);
    if (speculated(pc, st)) {
      int d = i.dest();
      Label ok = out.newLabel();
      out.aload(2).loadConstant(d).aaload().instanceOf(CD_Double).ifne(ok);
      spillAll(after, minus(live[pc + 1], d));
      out.aload(0).aload(1).loadConstant(pc + 1).loadConstant(pc);
      DEOPTIMIZE.emit(out).iconst_1().ireturn();
      out.labelBinding(ok);
      if (storage[d] == D)
        out.aload(2)
            .loadConstant(d)
            .aaload()
            .checkcast(CD_Double)
            .invokevirtual(CD_Double, "doubleValue", MethodTypeDesc.of(CD_double))
            .dstore(slot[d]);
    }
  }

  private void nativeOp(int pc) {
    var i = ops.get(pc);
    int[] st = in[pc];
    int a = i.left(), b = i.right(), d = i.dest();
    if (virtual != null && virtual[pc] != 0) {
      if (virtual[pc] == V_FIELD_DEFINE) copy(b, field[pc], st[b]);
      else if (virtual[pc] == V_FIELD_READ) copy(field[pc], d, st[field[pc]]);
      return;
    }
    if (impure(pc)) setPc(pc + 1);
    switch (i.op()) {
      case LOCALS -> {
        if (b != 0) for (int r = d; r < b; r++) storeConstant(r, U);
      }
      case RESET_LOCALS -> {
        for (int r = a; r < b; r++) storeConstant(r, E);
      }
      case VALUE -> {
        switch (i.data()) {
          case Double x -> {
            out.loadConstant(x);
            storeDouble(d);
          }
          case String s -> {
            out.ldc(s);
            storeObject(d);
          }
          case Boolean x -> {
            out.getstatic(CD_Boolean, x ? "TRUE" : "FALSE", CD_Boolean);
            storeObject(d);
          }
          case null -> {
            out.aconst_null();
            storeObject(d);
          }
          default -> storeConstant(d, U);
        }
      }
      case MOVE -> copy(a, d, st[a]);
      case READ_LOCAL -> {
        if (maybeEmpty(st[a])) {
          Label ok = out.newLabel();
          loadObject(a, st[a]);
          out.getstatic(SUPPORT, "EMPTY", CD_Object).if_acmpne(ok).ldc(String.valueOf(i.data()));
          UNINITIALIZED.emit(out);
          out.labelBinding(ok);
          if (st[a] == E) {
            thrown();
            return;
          }
        }
        copy(a, d, st[a] & ~E);
      }
      case WRITE_LOCAL -> {
        if (maybeEmpty(st[d])) {
          Label ok = out.newLabel();
          loadObject(d, st[d]);
          out.getstatic(SUPPORT, "EMPTY", CD_Object).if_acmpne(ok).ldc(String.valueOf(i.data()));
          UNINITIALIZED.emit(out);
          out.labelBinding(ok);
        }
        if (b != 0 || st[d] == E) {
          out.ldc(String.valueOf(i.data()));
          CONSTANT.emit(out);
          thrown();
          return;
        }
        copy(a, d, st[a]);
      }
      case ADD, LESS, BINARY -> binary(pc);
      case UPDATE -> {
        loadDouble(a);
        out.dup2().dstore(tempD);
        storeDouble(b);
        out.dload(tempD).dconst_1();
        if ("++".equals(i.data())) out.dadd();
        else out.dsub();
        storeDouble(d);
      }
      case UNARY -> {
        if ("-".equals(i.data())) {
          loadDouble(a);
          out.dneg();
          storeDouble(d);
        } else {
          truth(a, st[a]);
          out.iconst_1().ixor();
          storeBoolean(d);
        }
      }
      case TRUE, FALSE -> {
        truth(a, st[a]);
        if (i.op() == Op.TRUE) out.ifne(labels[target(i)]);
        else out.ifeq(labels[target(i)]);
      }
      case JUMP -> {
        int t = target(i);
        if (t <= pc && counting && !emittingFrameless) {
          // A loop in generic code that runs long enough is worth specializing now, rather
          // than after enough calls. Hand the frame over at the loop header if that worked.
          Label go = out.newLabel();
          out.iinc(tempL, 1).iload(tempL).loadConstant(LOOP).if_icmplt(go);
          spillAll(in[t], live[t]);
          setPc(t);
          out.aload(0).aload(1);
          LOOP_HOT.emit(out).ifeq(go).iconst_1().ireturn();
          out.labelBinding(go);
        }
        out.goto_(labels[t]);
      }
      case OPTIONAL, PRESENT -> {
        Label nullish = out.newLabel();
        loadObject(a, st[a]);
        out.astore(tempO).aload(tempO).ifnull(nullish);
        out.aload(tempO).getstatic(SUPPORT, "UNDEFINED_VALUE", CD_Object).if_acmpeq(nullish);
        if (i.op() == Op.OPTIONAL) {
          out.goto_(labels[pc + 1]).labelBinding(nullish);
          if (b == 1) out.getstatic(CD_Boolean, "TRUE", CD_Boolean);
          else out.getstatic(SUPPORT, "UNDEFINED_VALUE", CD_Object);
          storeObject(d);
          out.goto_(labels[target(i)]);
        } else out.goto_(labels[target(i)]).labelBinding(nullish);
      }
      case RETURN -> {
        if (emittingTyped && typedReturn && st[a] == D) {
          if (!paidReturns.get(pc)) leaveFrameless();
          loadDouble(a);
          NUMBER.emit(out).dreturn();
          return;
        }
        if (emittingTyped && typedReturn) {
          // Only after a tail call: the value waits in the realm for the caller.
          loadObject(a, st[a]);
          out.astore(tempO);
          if (!paidReturns.get(pc)) leaveFrameless();
          out.aload(tempO);
          framelessReturn();
          return;
        }
        if (emittingFrameless && paidReturns.get(pc)) {
          loadObject(a, st[a]);
          out.areturn();
          return;
        }
        if (emittingFrameless) {
          loadObject(a, st[a]);
          out.astore(tempO);
          leaveFrameless();
          out.aload(tempO).areturn();
          return;
        }
        if (st[a] == D) {
          // A direct caller that keeps numbers unboxed takes the result as it is.
          Label boxed = out.newLabel();
          out.aload(1).getfield(FRAME, "typedReturn", CD_boolean).ifeq(boxed);
          out.aload(1);
          loadDouble(a);
          out.putfield(FRAME, "dresult", CD_double);
          out.aload(1).iconst_1().putfield(FRAME, "numeric", CD_boolean);
          out.aload(1);
          FINISH.emit(out).iconst_1().ireturn();
          out.labelBinding(boxed);
        }
        out.aload(1);
        loadObject(a, st[a]);
        COMPLETE.emit(out).iconst_1().ireturn();
      }
      case SAVE_ENV -> {
        out.aload(1);
        ENVIRONMENT.emit(out);
        storeObject(d);
      }
      case LEAVE -> LEAVE_SCOPE.emit(out.aload(1));
      case ENTER -> {}
      case EXIT_LOOP -> {
        out.aload(1);
        loadObject(a, st[a]);
        EXIT_SCOPE.emit(out).goto_(labels[target(i)]);
      }
      default -> throw new AssertionError(i);
    }
  }

  // Leave 1 on the stack if the register's value is truthy.
  private void truth(int r, int s) {
    if (s == B) loadBoolean(r);
    else if (s == D) {
      loadDouble(r);
      TRUTH_NUMBER.emit(out);
    } else {
      loadObject(r, s);
      TRUTH.emit(out);
    }
  }

  private void binary(int pc) {
    var i = ops.get(pc);
    int[] st = in[pc];
    int a = i.left(), b = i.right(), d = i.dest();
    String op = (String) i.data();
    if (nativeBinary(pc, st)) {
      loadDouble(a);
      loadDouble(b);
      if (COMPARISON.contains(op)) {
        Opcode branch =
            switch (op) {
              case "<" -> {
                out.dcmpg();
                yield Opcode.IFLT;
              }
              case "<=" -> {
                out.dcmpg();
                yield Opcode.IFLE;
              }
              case ">" -> {
                out.dcmpl();
                yield Opcode.IFGT;
              }
              case ">=" -> {
                out.dcmpl();
                yield Opcode.IFGE;
              }
              case "==", "===" -> {
                out.dcmpl();
                yield Opcode.IFEQ;
              }
              default -> {
                out.dcmpl();
                yield Opcode.IFNE;
              }
            };
        out.ifThenElse(branch, t -> t.iconst_1(), f -> f.iconst_0());
        storeBoolean(d);
        return;
      }
      switch (op) {
        case "+" -> out.dadd();
        case "-" -> out.dsub();
        case "*" -> out.dmul();
        case "/" -> out.ddiv();
        case "%" -> out.drem();
        default -> {
          Target target =
              switch (op) {
                case "**" -> POW;
                case "&" -> AND;
                case "|" -> OR;
                case "^" -> XOR;
                case "<<" -> SHL;
                case ">>" -> SAR;
                default -> SHR;
              };
          target.emit(out);
        }
      }
      storeDouble(d);
      return;
    }
    loadObject(a, st[a]);
    loadObject(b, st[b]);
    if (strictEquality(pc, st)) {
      STRICT_EQUALS.emit(out);
      if ("!==".equals(op)) out.iconst_1().ixor();
      storeBoolean(d);
      return;
    }
    switch (i.op()) {
      case ADD -> ADD_VALUES.emit(out);
      case LESS -> LESS_VALUES.emit(out);
      default -> {
        out.ldc(op);
        BINARY_VALUES.emit(out);
      }
    }
    if (!speculated(pc, st)) {
      storeObject(d);
      return;
    }
    Label ok = out.newLabel();
    if (emittingFrameless) {
      out.dup().instanceOf(CD_Double).ifne(ok);
      callStub("result" + pc, true, deoptimizeReads(pc), () -> deoptimizeAfter(pc));
      out.labelBinding(ok);
      out.checkcast(CD_Double)
          .invokevirtual(CD_Double, "doubleValue", MethodTypeDesc.of(CD_double));
      storeDouble(d);
      return;
    }
    out.astore(tempO).aload(tempO).instanceOf(CD_Double).ifne(ok);
    out.aload(2).loadConstant(d).aload(tempO).aastore();
    spillAll(after(pc, st), minus(live[pc + 1], d));
    out.aload(0).aload(1).loadConstant(pc + 1).loadConstant(pc);
    DEOPTIMIZE.emit(out).iconst_1().ireturn();
    out.labelBinding(ok);
    out.aload(tempO)
        .checkcast(CD_Double)
        .invokevirtual(CD_Double, "doubleValue", MethodTypeDesc.of(CD_double));
    storeDouble(d);
  }

  // ------------------------------------------------------------ frameless entry

  // A second method runs the same instructions for a call from optimized code, with every
  // register in a JVM local and no frame. It does the pure instructions, cached name and
  // property reads and calls to other frameless entries itself. At anything else it builds the
  // frame, stores the live registers and continues in the first method at that instruction, so
  // only the common path has two implementations.
  static final String FRAMELESS_NAME = "call";
  // The call site passes the depth and nesting this call has as its own. What the hot path uses
  // most comes first, where loading it takes one byte, and the caller's pc gives way to the
  // call's Activation once read.
  private static final int F_CALLEE = 0,
      F_REALM = 1,
      F_CALLER = 2,
      F_PC = 3,
      F_DEPTH = 4,
      F_NESTING = 5,
      F_RECEIVER = 6,
      F_CODE = 7,
      F_ARGS = 8;
  private static final int MAX_FRAMELESS_ARITY = 16;
  private int arity;
  // Instructions the frameless entry runs itself, or null if the body has no such entry.
  private BitSet frameless;
  // Instructions where it may build a frame. Each is an entry of the first method.
  private BitSet handovers;
  private boolean emittingFrameless;
  private int act, tempR;

  static MethodTypeDesc framelessType(int arity) {
    var types =
        new ArrayList<>(
            List.of(CLOSURE, REALM, ACTIVATION, CD_int, CD_int, CD_int, CD_Object, CODE));
    types.addAll(Collections.nCopies(arity, CD_Object));
    return MethodTypeDesc.of(CD_Object, types);
  }

  private boolean parameter(int r) {
    return base >= 0 && r >= base && r < base + arity;
  }

  private boolean framelessOp(int pc) {
    var i = ops.get(pc);
    // A try needs a frame to unwind to.
    if (guards[pc] != null) return false;
    if (virtual != null && virtual[pc] != 0) return true;
    return switch (handling[pc]) {
      case NATIVE ->
          switch (i.op()) {
            // The scope is the closure's until an instruction that needs a frame changes it.
            case SAVE_ENV, LEAVE, EXIT_LOOP -> false;
            default -> true;
          };
      case HELPER ->
          switch (i.op()) {
            case GET, OBJECT, ARRAY, DEFINE, APPEND -> true;
            // An arrow function's receiver is the one it closed over.
            case THIS -> !code.arrow();
            case PROPERTY ->
                i.right() == 0 && (i.data() instanceof String || i.data() instanceof Integer);
            case PUT -> i.dest() == 0 && i.data() instanceof String;
            case CALL -> direct(pc) || tail(pc);
            default -> false;
          };
      case EXIT -> false;
    };
  }

  private boolean declines(int pc) {
    return handling[pc] == Handling.HELPER
        && switch (ops.get(pc).op()) {
          case GET, PROPERTY, CALL, THIS, PUT -> true;
          default -> false;
        };
  }

  // Where the frameless entry looks for a stop: the instructions a backward jump goes to.
  private final BitSet loops = new BitSet();
  // Instructions a frameless entry reaches only after a call in tail position returned to it.
  private final BitSet tailOnly = new BitSet();

  // Worth having if some path returns without a frame.
  private void planFrameless() {
    arity = code.params().size();
    if (!CACHES
        || base < 0
        || code.usesArguments()
        || code.async()
        || code.generator()
        || arity > MAX_FRAMELESS_ARITY
        || base + arity > registers) return;
    BitSet own = new BitSet(), leave = new BitSet(), seen = new BitSet();
    boolean returns = false;
    ArrayDeque<Integer> work = new ArrayDeque<>(), later = new ArrayDeque<>();
    boolean first = true;
    work.add(0);
    while (!work.isEmpty() || !later.isEmpty()) {
      if (work.isEmpty()) {
        // What only a tail call reaches, when its callee was a built-in.
        if (first) {
          tailOnly.set(0, n + 1);
          tailOnly.andNot(seen);
          first = false;
        }
        work.addAll(later);
        later.clear();
      }
      int pc = work.poll();
      if (seen.get(pc)) continue;
      seen.set(pc);
      if (pc == n) {
        returns = true;
        continue;
      }
      if (in[pc] == null) continue;
      if (!framelessOp(pc)) {
        leave.set(pc);
        continue;
      }
      own.set(pc);
      // A lookup that misses or a callee that needs a frame is done again with one.
      if (declines(pc)) leave.set(pc);
      if (ops.get(pc).op() == Op.RETURN) returns = true;
      boolean tail = tail(pc);
      if (tail) returns = true;
      for (int to : successors[pc]) {
        (tail ? later : work).add(to);
        if (to <= pc) loops.set(to);
      }
    }
    if (!returns) return;
    frameless = own;
    handovers = leave;
    leave.stream().forEach(entries::set);
    falls = seen.get(n);
  }

  // A second frameless entry takes the parameters this code expects to be numbers as doubles,
  // and returns a double if every return is of a number, so calls between such functions box
  // nothing. A result that is not a number comes back through RuntimeRealm.pass.
  private int typedDoubles;
  private boolean typedEntry, typedReturn, emittingTyped, falls;
  // Returns whose block has already paid for leaving the call.
  private final BitSet paidReturns = new BitSet();
  // Registers a frameless entry sets on entry. It reads a register untouched since then as a
  // constant, so only one that some path may have written, and that is read where it may not
  // have been, needs a value before that.
  private final BitSet initial = new BitSet();

  private void entryInits() {
    for (int pc = 0; pc <= n; pc++) {
      if (in[pc] == null || live[pc] == null) continue;
      // What is read here, or kept for a catch, after the instruction before or this one.
      BitSet used = (BitSet) live[pc].clone();
      if (pc < n && guards[pc] != null) used.or(reach(guards[pc]));
      if (pc > 0 && guards[pc - 1] != null) used.or(reach(guards[pc - 1]));
      for (int r = used.nextSetBit(0); r >= 0 && r < width; r = used.nextSetBit(r + 1))
        if ((in[pc][r] & (INIT | E)) != 0 && Integer.bitCount(in[pc][r]) > 1) initial.set(r);
    }
  }

  private void planTyped() {
    for (int r = live[0].nextSetBit(0); r >= 0; r = live[0].nextSetBit(r + 1)) {
      int s = in[0][r];
      if (r >= registers || s != D && s != B) continue;
      if (s != D || storage[r] != D || !parameter(r)) return;
      typedDoubles |= 1 << r - base;
    }
    typedReturn = !falls;
    // A callee in tail position returns for the caller, so its result says nothing here.
    for (int pc = frameless.nextSetBit(0); pc >= 0; pc = frameless.nextSetBit(pc + 1))
      if (ops.get(pc).op() == Op.RETURN && in[pc][ops.get(pc).left()] != D && !tailOnly.get(pc))
        typedReturn = false;
    typedEntry = typedDoubles != 0 || typedReturn;
  }

  static final String TYPED_NAME = "callTyped";

  static MethodTypeDesc typedType(int arity, int doubles, boolean number) {
    var types =
        new ArrayList<>(
            List.of(CLOSURE, REALM, ACTIVATION, CD_int, CD_int, CD_int, CD_Object, CODE));
    for (int k = 0; k < arity; k++) types.add((doubles & 1 << k) != 0 ? CD_double : CD_Object);
    return MethodTypeDesc.of(number ? CD_double : CD_Object, types);
  }

  // The JVM slot of a parameter of the entry being emitted.
  private int argument(int r) {
    int at = F_ARGS;
    for (int k = 0; k < r - base; k++) at += typedParameter(base + k) ? 2 : 1;
    return at;
  }

  private boolean typedParameter(int r) {
    return emittingTyped && parameter(r) && (typedDoubles & 1 << r - base) != 0;
  }

  // The result of a frameless entry: a double from a typed entry that returns numbers.
  private ClassDesc entryResult() {
    return emittingTyped && typedReturn ? CD_double : CD_Object;
  }

  // Return the value on the stack from a frameless entry.
  private void framelessReturn() {
    if (emittingTyped && typedReturn) {
      out.aload(F_REALM).swap();
      PASS.emit(out).dreturn();
    } else out.areturn();
  }

  private void leaveFrameless() {
    out.aload(F_REALM).aload(act).aload(F_CALLEE).aload(F_CALLER).loadConstant(n);
    LEAVE_FRAMELESS.emit(out);
  }

  // A call that returns without calling anything or needing its position never has an
  // Activation. Anything that takes one makes it first.
  private CodeBuilder activation(CodeBuilder b) {
    b.aload(F_REALM).aload(act).aload(F_CALLEE).aload(F_CALLER);
    ACTIVATION_OF.emit(b);
    return b.dup().astore(act);
  }

  // After a call that always throws.
  private void thrown() {
    if (emittingTyped && typedReturn) out.dconst_0().dreturn();
    else if (emittingFrameless) out.aconst_null().areturn();
    else out.iconst_1().ireturn();
  }

  // Leaves the callee's result on the stack, or SUSPENDED, or DECLINED before anything happened.
  // A call that wants a number gets a double instead, which a frameless caller checks itself.
  @SuppressWarnings("unchecked")
  private void framelessCall(int pc) {
    var i = ops.get(pc);
    int[] st = in[pc];
    var args = (List<Integer>) i.data();
    loadObject(i.left(), st[i.left()]);
    if (emittingFrameless)
      activation(out.aload(F_REALM)).loadConstant(pc).iload(F_DEPTH).iload(F_NESTING);
    else
      out.aload(0)
          .aload(1)
          .loadConstant(pc)
          .aload(1)
          .getfield(FRAME, "depth", CD_int)
          .aload(1)
          .getfield(FRAME, "nesting", CD_int);
    if (i.right() >= 0) loadObject(i.right(), st[i.right()]);
    else out.getstatic(SUPPORT, "UNDEFINED_VALUE", CD_Object);
    var types =
        new ArrayList<>(List.of(CD_Object, REALM, ACTIVATION, CD_int, CD_int, CD_int, CD_Object));
    // Numbers go as they are. The site boxes them for a callee that wants them boxed.
    for (int r : args) {
      if (st[r] == D) loadDouble(r);
      else loadObject(r, st[r]);
      types.add(st[r] == D ? CD_double : CD_Object);
    }
    int d = i.dest();
    boolean tail = emittingFrameless && tail(pc);
    boolean number = tail ? entryResult() == CD_double : speculated(pc, st) && storage[d] == D;
    out.invokedynamic(
        DynamicCallSiteDesc.of(
            LINK_FRAMELESS,
            tail ? "tail" : "call",
            MethodTypeDesc.of(number ? CD_double : CD_Object, types)));
    if (!number || emittingFrameless) return;
    // Anything but a number comes back as one particular NaN, with the value left in the realm.
    Label passed = out.newLabel();
    out.dstore(tempD).dload(tempD);
    out.invokestatic(CD_Double, "doubleToRawLongBits", MethodTypeDesc.of(CD_long, CD_double));
    out.loadConstant(RuntimeRealm.PASSED).lcmp().ifeq(passed);
    out.dload(tempD).dstore(slot[d]).goto_(labels[pc + 1]).labelBinding(passed);
    out.aload(0);
    TAKEN.emit(out);
  }

  // Build the frame at pc with the given registers stored, leaving it in tempF.
  private void materialize(int pc, int[] st, BitSet registers) {
    activation(out.aload(F_REALM).aload(F_CODE))
        .aload(F_RECEIVER)
        .iload(F_DEPTH)
        .iload(F_NESTING)
        .loadConstant(pc);
    MATERIALIZE.emit(out).astore(tempF);
    out.aload(tempF).getfield(FRAME, "regs", CD_Object.arrayType()).astore(tempR);
    registers.stream()
        .forEach(
            r -> {
              int s = st[r];
              if (r >= this.registers || s == 0) return;
              if (storage[r] != LOCAL) {
                if (s == INIT && !parameter(r)) return;
                if (Integer.bitCount(s) != 1) throw new AssertionError("Inexact state");
              }
              out.aload(tempR).loadConstant(r);
              if (storage[r] == LOCAL && (s == INIT && !parameter(r) || s == E)) entryValue(r, s);
              else if (storage[r] == LOCAL) out.aload(slot[r]);
              else constantOrLocal(r, s);
              out.aastore();
            });
  }

  // What a register untouched since entry, or known to be uninitialized, holds, without reading
  // a local that may be unset.
  private void entryValue(int r, int s) {
    if (s == E || r >= base + arity && r < registers) out.getstatic(SUPPORT, "EMPTY", CD_Object);
    else out.aconst_null();
  }

  // Continue in the first method, in a frame, from an instruction this one does not do.
  private void handOver(int pc) {
    materialize(pc, in[pc], live[pc]);
    out.aload(F_REALM).aload(tempF);
    out.aload(F_REALM).aload(tempF).invokestatic(OPTIMIZED, ENTRY_NAME, ENTRY);
    FINISH_FRAMELESS.emit(out);
    framelessReturn();
  }

  // A speculated result, in tempO, was not a number. Baseline takes over after the instruction.
  private void deoptimizeAfter(int pc) {
    int d = ops.get(pc).dest();
    materialize(pc + 1, after(pc, in[pc]), minus(live[pc + 1], d));
    out.aload(tempR).loadConstant(d).aload(tempO).aastore();
    out.aload(F_REALM).aload(tempF).loadConstant(pc + 1).loadConstant(pc);
    DEOPTIMIZE.emit(out);
    out.aload(F_REALM).aload(tempF);
    SUSPEND.emit(out);
    framelessReturn();
  }

  // The callee left a frame for the trampoline, so this call needs one too, to resume in after
  // the call.
  private void adoptAfter(int pc) {
    materialize(pc + 1, after(pc, in[pc]), suspended(pc));
    out.aload(F_REALM).aload(tempF).loadConstant(ops.get(pc).dest());
    ADOPT_FRAMELESS.emit(out);
    framelessReturn();
  }

  // An argument of the wrong type for what the code assumes goes to baseline as it would from a
  // frame.
  private void deoptimizeEntry(int r) {
    materialize(0, in[0], new BitSet());
    for (int p = live[0].nextSetBit(0); p >= 0; p = live[0].nextSetBit(p + 1))
      if (parameter(p)) out.aload(tempR).loadConstant(p).aload(argument(p)).aastore();
    out.aload(F_REALM).aload(tempF).iconst_0().loadConstant(site(0, r));
    DEOPTIMIZE.emit(out);
    out.aload(F_REALM).aload(tempF);
    SUSPEND.emit(out);
    framelessReturn();
  }

  // An operation's result, in tempO, that is not what the frameless code expects: DECLINED
  // hands over, SUSPENDED adopts, and anything else where a number was speculated deoptimizes.
  // A typed call left any result but a number in the realm.
  private void unexpected(int pc, boolean typed) {
    var i = ops.get(pc);
    boolean call = i.op() == Op.CALL, spec = speculated(pc, in[pc]);
    if (typed) {
      out.aload(F_REALM);
      TAKEN.emit(out).astore(tempO);
    }
    // The last possibility needs no test.
    Label next = out.newLabel();
    if (call || spec) out.aload(tempO).getstatic(REALM, "DECLINED", CD_Object).if_acmpne(next);
    handOver(pc);
    out.labelBinding(next);
    if (call) {
      next = out.newLabel();
      if (spec) out.aload(tempO).getstatic(REALM, "SUSPENDED", CD_Object).if_acmpne(next);
      adoptAfter(pc);
      out.labelBinding(next);
    }
    if (spec) deoptimizeAfter(pc);
  }

  // ------------------------------------------------------------ cold paths
  //
  // HotSpot inlines a hot callee only if its bytecode is small, so what a frameless entry does
  // when its guesses fail lives in private static methods of the same class. Each takes the
  // locals it reads, in order of their slots, after the value on the stack if it takes one, and
  // returns what the entry returns.

  private record Stub(
      String name, MethodTypeDesc type, int[] inputs, int[] map, boolean onStack, Runnable body) {}

  private Map<String, Stub> stubs;
  // The JVM type of each slot of the entry being emitted.
  private ClassDesc[] slotTypes;
  // A slot past the entry's locals, standing for the value on the stack.
  private int stacked;

  // Finish the call on the cold path with the given key.
  private void callStub(String key, boolean onStack, BitSet reads, Runnable body) {
    String name = (emittingTyped ? "typed" : "call") + "$" + key;
    Stub stub = stubs.computeIfAbsent(name, k -> stub(k, onStack, reads, body));
    for (int s : stub.inputs()) out.loadLocal(TypeKind.from(slotTypes[s]), s);
    out.invokestatic(OPTIMIZED, stub.name(), stub.type());
    if (entryResult() == CD_double) out.dreturn();
    else out.areturn();
  }

  // A stub takes the locals its body reads, then has the temporaries it writes.
  private Stub stub(String name, boolean onStack, BitSet reads, Runnable body) {
    List<ClassDesc> params = new ArrayList<>();
    int[] map = new int[stacked + 1];
    Arrays.fill(map, -1);
    int next = 0;
    if (onStack) {
      params.add(CD_Object);
      map[stacked] = next++;
    }
    int[] inputs = reads.stream().toArray();
    for (int s : inputs) {
      params.add(slotTypes[s]);
      map[s] = next;
      next += TypeKind.from(slotTypes[s]).slotSize();
    }
    for (int s : new int[] {tempO, tempF, tempR}) if (map[s] < 0) map[s] = next++;
    return new Stub(name, MethodTypeDesc.of(entryResult(), params), inputs, map, onStack, body);
  }

  // The entry's locals that materialize reads for these registers in these states, and those
  // every cold path reads.
  private BitSet materialReads(int[] st, BitSet registers) {
    BitSet reads = new BitSet();
    reads.set(0, F_ARGS);
    registers.stream()
        .forEach(
            r -> {
              int s = st[r];
              if (r >= this.registers || s == 0) return;
              if (storage[r] == LOCAL) {
                if (!(s == INIT && !parameter(r) || s == E)) reads.set(slot[r]);
              } else if (s == D || s == B) reads.set(slot[r]);
              else if (s == INIT && parameter(r)) reads.set(argument(r));
            });
    return reads;
  }

  private BitSet handOverReads(int pc) {
    return materialReads(in[pc], live[pc]);
  }

  private BitSet deoptimizeReads(int pc) {
    return materialReads(after(pc, in[pc]), minus(live[pc + 1], ops.get(pc).dest()));
  }

  private BitSet entryReads() {
    BitSet reads = materialReads(in[0], new BitSet());
    for (int p = live[0].nextSetBit(0); p >= 0; p = live[0].nextSetBit(p + 1))
      if (parameter(p)) reads.set(argument(p));
    return reads;
  }

  private BitSet unexpectedReads(int pc) {
    BitSet reads = handOverReads(pc);
    if (ops.get(pc).op() == Op.CALL) reads.or(materialReads(after(pc, in[pc]), suspended(pc)));
    if (speculated(pc, in[pc])) reads.or(deoptimizeReads(pc));
    return reads;
  }

  private static int mapped(int[] map, int slot) {
    if (slot >= map.length || map[slot] < 0)
      throw new AssertionError("Stub reads an unplanned local");
    return map[slot];
  }

  private void stubBody(CodeBuilder b, boolean onStack, Runnable body) {
    out = b;
    if (onStack) out.aload(stacked).astore(tempO);
    body.run();
  }

  private void emitStub(CodeBuilder b, Stub stub) {
    int[] map = stub.map();
    CodeTransform remap =
        (c, e) -> {
          if (e instanceof LoadInstruction l) c.loadLocal(l.typeKind(), mapped(map, l.slot()));
          else if (e instanceof StoreInstruction s)
            c.storeLocal(s.typeKind(), mapped(map, s.slot()));
          else if (e instanceof IncrementInstruction i) c.iinc(mapped(map, i.slot()), i.constant());
          else c.with(e);
        };
    b.transforming(remap, inner -> stubBody(inner, stub.onStack(), stub.body()));
  }

  // ------------------------------------------------------------ frameless emission

  private void framelessEntry(ClassBuilder c, boolean typed) {
    byte[] frameStorage = storage;
    int[] frameSlot = slot;
    int[] temps = {tempD, tempO, tempF, tempC, tempL, tempX};
    emittingFrameless = true;
    emittingTyped = typed;
    stubs = new LinkedHashMap<>();
    try {
      storage = frameStorage.clone();
      slot = new int[width];
      int next = argument(base + arity);
      act = F_PC;
      for (int r = 0; r < width; r++) {
        if (storage[r] == 0) storage[r] = LOCAL;
        // A boxed parameter stays in its argument, and so does one that arrives as a double.
        if (storage[r] == LOCAL && parameter(r) || typedParameter(r)) slot[r] = argument(r);
        else {
          slot[r] = next;
          next += storage[r] == D ? 2 : 1;
        }
      }
      tempD = next;
      tempO = next + 2;
      tempF = next + 3;
      tempR = next + 4;
      stacked = next + 5;
      slotTypes = new ClassDesc[stacked + 1];
      var type = typed ? typedType(arity, typedDoubles, typedReturn) : framelessType(arity);
      for (int k = 0; k < type.parameterCount(); k++) {
        int at = k < F_ARGS ? k : argument(base + k - F_ARGS);
        slotTypes[at] = type.parameterType(k);
      }
      slotTypes[act] = ACTIVATION;
      for (int r = 0; r < width; r++)
        if (!(storage[r] == LOCAL && parameter(r) || typedParameter(r)))
          slotTypes[slot[r]] =
              storage[r] == D ? CD_double : storage[r] == B ? CD_boolean : CD_Object;
      slotTypes[tempD] = CD_double;
      slotTypes[tempO] = CD_Object;
      slotTypes[tempF] = FRAME;
      slotTypes[tempR] = CD_Object.arrayType();
      slotTypes[stacked] = CD_Object;
      c.withMethodBody(
          typed ? TYPED_NAME : FRAMELESS_NAME,
          type,
          ClassFile.ACC_STATIC,
          b -> {
            out = b;
            framelessBody();
          });
      for (var stub : stubs.values())
        c.withMethodBody(
            stub.name(),
            stub.type(),
            ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC,
            b -> emitStub(b, stub));
    } finally {
      emittingFrameless = false;
      emittingTyped = false;
      stubs = null;
      storage = frameStorage;
      slot = frameSlot;
      tempD = temps[0];
      tempO = temps[1];
      tempF = temps[2];
      tempC = temps[3];
      tempL = temps[4];
      tempX = temps[5];
    }
  }

  private void framelessBody() {
    labels = new Label[n + 1];
    Arrays.setAll(labels, k -> out.newLabel());
    out.aload(F_REALM).aload(F_CALLEE).aload(F_CALLER).iload(F_PC);
    ENTER_FRAMELESS.emit(out).astore(act);
    for (int r = initial.nextSetBit(0); r >= 0 && r < width; r = initial.nextSetBit(r + 1)) {
      if (typedParameter(r)) continue;
      if (storage[r] == D) out.dconst_0().dstore(slot[r]);
      else if (storage[r] == B) out.iconst_0().istore(slot[r]);
      else if (parameter(r)) continue;
      else if (r >= base + arity && r < registers)
        out.getstatic(SUPPORT, "EMPTY", CD_Object).astore(slot[r]);
      else out.aconst_null().astore(slot[r]);
    }
    for (int r = live[0].nextSetBit(0); r >= 0; r = live[0].nextSetBit(r + 1)) {
      int s = in[0][r];
      if (r >= registers || s != D && s != B || emittingTyped) continue;
      // Only a parameter can be typed on entry.
      ClassDesc type = s == D ? CD_Double : CD_Boolean;
      Label ok = out.newLabel();
      out.aload(argument(r)).instanceOf(type).ifne(ok);
      int guarded = r;
      callStub("entry" + r, false, entryReads(), () -> deoptimizeEntry(guarded));
      out.labelBinding(ok);
      if (storage[r] == D)
        out.aload(argument(r))
            .checkcast(CD_Double)
            .invokevirtual(CD_Double, "doubleValue", MethodTypeDesc.of(CD_double))
            .dstore(slot[r]);
      else if (storage[r] == B)
        out.aload(argument(r))
            .checkcast(CD_Boolean)
            .invokevirtual(CD_Boolean, "booleanValue", MethodTypeDesc.of(CD_boolean))
            .istore(slot[r]);
    }
    paidReturns.clear();
    // Labels for results that need a cold path, and whether that result is a double.
    Map<Integer, Label> declined = new TreeMap<>(), unexpected = new TreeMap<>();
    Map<Integer, Label> tails = new TreeMap<>();
    BitSet passed = new BitSet();
    for (int pc = 0; pc < n; pc++) {
      out.labelBinding(labels[pc]);
      if (in[pc] == null) continue;
      if (!frameless.get(pc)) {
        if (handovers.get(pc)) handOverStub(pc);
        continue;
      }
      if (loops.get(pc)) {
        out.aload(F_REALM);
        POLL_STOP.emit(out);
      }
      if (handling[pc] == Handling.NATIVE) {
        if (starts.get(pc)) {
          int length = blockLength(pc), last = pc + length - 1;
          out.aload(F_REALM).aload(act).aload(F_CALLEE).aload(F_CALLER);
          out.loadConstant(pc).loadConstant(length);
          // A block that returns pays for leaving too, as nothing after its start can throw.
          if (ops.get(last).op() == Op.RETURN && frameless.get(last)) {
            PAY_RETURN.emit(out);
            paidReturns.set(last);
          } else PAY_BLOCK.emit(out).astore(act);
        }
        nativeOp(pc);
        continue;
      }
      var i = ops.get(pc);
      int[] st = in[pc];
      int d = i.dest();
      switch (i.op()) {
        case OBJECT, ARRAY -> {
          activation(out.aload(F_REALM)).loadConstant(pc);
          FRAMELESS_LITERAL.emit(out);
          storeObject(d);
          continue;
        }
        case DEFINE -> {
          activation(out.aload(F_REALM));
          loadObject(i.left(), st[i.left()]);
          if (i.data() instanceof Integer key) loadObject(key, st[key]);
          else out.aconst_null();
          loadObject(i.right(), st[i.right()]);
          out.loadConstant(pc);
          FRAMELESS_DEFINE.emit(out);
          continue;
        }
        case APPEND -> {
          activation(out.aload(F_REALM));
          loadObject(i.left(), st[i.left()]);
          loadObject(i.right(), st[i.right()]);
          out.loadConstant(pc);
          FRAMELESS_APPEND.emit(out);
          continue;
        }
        // These take the activation as it is: without one they answer DECLINED if the step
        // could need a position.
        case PUT -> {
          out.aload(F_REALM).aload(act);
          loadObject(i.left(), st[i.left()]);
          out.ldc((String) i.data());
          loadObject(i.right(), st[i.right()]);
          out.loadConstant(pc)
              .invokedynamic(
                  DynamicCallSiteDesc.of(
                      LINK,
                      "framelessPut" + pc,
                      MethodTypeDesc.of(
                          CD_boolean, REALM, ACTIVATION, CD_Object, CD_String, CD_Object, CD_int)))
              .ifeq(declined.computeIfAbsent(pc, k -> out.newLabel()));
          continue;
        }
        case THIS -> {
          out.aload(F_REALM).aload(act).aload(F_RECEIVER);
          out.loadConstant(i.data() == Boolean.TRUE ? 1 : 0).loadConstant(pc);
          FRAMELESS_THIS.emit(out);
        }
        case GET -> {
          out.aload(F_REALM).aload(act).aload(F_CALLEE);
          out.loadConstant(nameSites[pc]).loadConstant(names).loadConstant(pc);
          FRAMELESS_GET.emit(out);
        }
        case PROPERTY -> {
          out.aload(F_REALM).aload(act);
          loadObject(i.left(), st[i.left()]);
          boolean named = i.data() instanceof String;
          if (named) out.ldc((String) i.data());
          else loadObject((Integer) i.data(), st[(Integer) i.data()]);
          out.loadConstant(pc)
              .invokedynamic(
                  DynamicCallSiteDesc.of(
                      LINK,
                      (named ? "frameless" : "framelessAt") + pc,
                      MethodTypeDesc.of(
                          CD_Object,
                          REALM,
                          ACTIVATION,
                          CD_Object,
                          named ? CD_String : CD_Object,
                          CD_int)));
        }
        default -> {
          framelessCall(pc);
          if (tail(pc)) {
            // The callee's result is this call's. Anything else is a marker.
            Label cold = tails.computeIfAbsent(pc, k -> out.newLabel());
            if (entryResult() == CD_double) {
              out.dup2()
                  .invokestatic(
                      CD_Double, "doubleToRawLongBits", MethodTypeDesc.of(CD_long, CD_double));
              out.loadConstant(RuntimeRealm.PASSED).lcmp().ifeq(cold).dreturn();
            } else out.dup().instanceOf(MARKER).ifne(cold).areturn();
            continue;
          }
          if (speculated(pc, st) && storage[d] == D) {
            // A number, or the NaN that says the value is waiting in the realm.
            out.dup2()
                .invokestatic(
                    CD_Double, "doubleToRawLongBits", MethodTypeDesc.of(CD_long, CD_double));
            out.loadConstant(RuntimeRealm.PASSED).lcmp();
            out.ifeq(unexpected.computeIfAbsent(pc, k -> out.newLabel()));
            out.dstore(slot[d]);
            passed.set(pc);
            continue;
          }
        }
      }
      Label cold = unexpected.computeIfAbsent(pc, k -> out.newLabel());
      out.dup();
      if (speculated(pc, st)) out.instanceOf(CD_Double).ifeq(cold);
      else if (i.op() == Op.CALL) out.instanceOf(MARKER).ifne(cold);
      else out.getstatic(REALM, "DECLINED", CD_Object).if_acmpeq(cold);
      if (storage[d] == D)
        out.checkcast(CD_Double)
            .invokevirtual(CD_Double, "doubleValue", MethodTypeDesc.of(CD_double))
            .dstore(slot[d]);
      else storeObject(d);
    }
    out.labelBinding(labels[n]);
    if (falls) {
      leaveFrameless();
      out.getstatic(SUPPORT, "UNDEFINED_VALUE", CD_Object);
      framelessReturn();
    }
    declined.forEach(
        (pc, label) -> {
          out.labelBinding(label);
          handOverStub(pc);
        });
    tails.forEach(
        (pc, label) -> {
          out.labelBinding(label);
          tailMarker(
              pc,
              speculated(pc, in[pc]) ? unexpected.computeIfAbsent(pc, k -> out.newLabel()) : null);
        });
    unexpected.forEach(
        (pc, label) -> {
          out.labelBinding(label);
          boolean typed = passed.get(pc);
          if (typed) out.pop2();
          callStub("result" + pc, !typed, unexpectedReads(pc), () -> unexpected(pc, typed));
        });
  }

  // A call in tail position gave a marker, or a typed one PASSED. A built-in's value continues
  // here after the call, DECLINED hands over, and the rest is the callee's result.
  private void tailMarker(int pc, Label unexpected) {
    var i = ops.get(pc);
    int d = i.dest();
    if (entryResult() == CD_double) {
      out.pop2().aload(F_REALM);
      TAKEN.emit(out);
    }
    Label other = out.newLabel(), result = out.newLabel();
    out.dup().getstatic(REALM, "HOSTED", CD_Object).if_acmpne(other);
    out.pop().aload(F_REALM);
    HOSTED.emit(out);
    if (speculated(pc, in[pc])) out.dup().instanceOf(CD_Double).ifeq(unexpected);
    if (storage[d] == D)
      out.checkcast(CD_Double)
          .invokevirtual(CD_Double, "doubleValue", MethodTypeDesc.of(CD_double))
          .dstore(slot[d]);
    else storeObject(d);
    out.goto_(labels[pc + 1]);
    out.labelBinding(other).dup().getstatic(REALM, "DECLINED", CD_Object).if_acmpne(result);
    out.pop();
    handOverStub(pc);
    out.labelBinding(result);
    framelessReturn();
  }

  private void handOverStub(int pc) {
    callStub("at" + pc, false, handOverReads(pc), () -> handOver(pc));
  }
}
