package ie.gaus.rocksteady.internal.bytecode;

import static ie.gaus.rocksteady.internal.bytecode.Body.*;
import static ie.gaus.rocksteady.internal.bytecode.BytecodeLinkage.*;
import static ie.gaus.rocksteady.internal.bytecode.BytecodeLinkage.Optimized.*;

import ie.gaus.rocksteady.Engine;
import ie.gaus.rocksteady.internal.bytecode.CallProtocol.ClassHeader;
import ie.gaus.rocksteady.internal.ir.Instructions.Code;
import ie.gaus.rocksteady.internal.ir.Instructions.Handler;
import ie.gaus.rocksteady.internal.ir.Instructions.Op;
import ie.gaus.rocksteady.internal.ir.Operator;
import ie.gaus.rocksteady.internal.runtime.Frame;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import java.lang.invoke.*;
import java.util.*;

/**
 * Compiles a whole body to one class. A register lives in a JVM local if its values are always
 * numbers or booleans, by proof or by speculation. Every other register stays in the frame. Thus
 * the runtime operations that baseline code also uses see exactly the state that they expect.
 *
 * <p>The passes run in order. {@link TypeFlow} finds an abstract state for each register and
 * program counter. {@link Virtualization} keeps some objects in locals. {@link FramelessPlan} and
 * {@link StoragePlan} decide the entries and where each register lives. The emitters write the
 * framed entry ({@link FramedEmitter}) and the frameless entries ({@link FramelessEmitter}). {@link
 * EntryLayout} puts the entries in methods that the JVM and the JIT can take.
 */
final class OptimizingCompiler {
  private static final SequencedMap<String, OptimizedCode> compiled =
      new LinkedHashMap<>(256, .75f, true);

  private final Code code;
  private final long params;
  private final BitSet spec;
  // The step counting level, which decides where the code charges steps.
  private final boolean exact;
  private Body body;
  private TypeFlow flow;
  private FramelessPlan frameless;
  private StoragePlan plan;

  OptimizingCompiler(Code code, long params, BitSet sites, boolean exact) {
    this.code = code;
    this.params = Body.speculatedParams(code, params);
    this.spec = sites;
    this.exact = exact;
  }

  // Registers that flow into arithmetic or comparisons. Only their sources are worth a guard.
  static BitSet numericUses(Code code) {
    var ops = code.instructions();
    BitSet targets = new BitSet();
    for (var i : ops) if (JUMPS.contains(i.op())) targets.set(target(i));
    BitSet wanted = new BitSet();
    // NUMBER or STRING for a register whose last write in this block surely made one. A write in an
    // earlier block can come from more than one path. Each block has its own value of block, so a
    // new block forgets all kinds at once.
    int[] known = new int[code.registers()];
    int block = 0;
    for (int pc = 0; pc < ops.size(); pc++) {
      if (targets.get(pc)) block += 4;
      var i = ops.get(pc);
      Object op = i.data();
      switch (i.op()) {
        case ADD, LESS, BINARY -> {
          // Equality also compares strings, objects and null, and a number guard on such a value
          // fails. Thus only a number on one side makes the other side worth a guard. A string on
          // one side of + makes a string.
          int left = kind(known, block, i.left()), right = kind(known, block, i.right());
          if (EQUALITY.contains(op)
              ? left == NUMBER || right == NUMBER
              : op == Operator.ADD
                  ? left != STRING && right != STRING
                  : ARITHMETIC.contains(op) || COMPARISON.contains(op)) {
            wanted.set(i.left());
            wanted.set(i.right());
          }
        }
        case UPDATE -> wanted.set(i.left());
        case UNARY -> {
          if (op == Operator.NEGATE) wanted.set(i.left());
        }
        default -> {}
      }
      if (JUMPS.contains(i.op()) || i.op() == Op.LOCALS || i.op() == Op.RESET_LOCALS) block += 4;
      else if (i.op() == Op.UPDATE) {
        set(known, block, i.dest(), NUMBER);
        set(known, block, i.right(), NUMBER);
      } else
        set(
            known,
            block,
            i.dest(),
            switch (i.op()) {
              case VALUE -> op instanceof Double ? NUMBER : op instanceof String ? STRING : 0;
              case BINARY -> ARITHMETIC.contains(op) ? NUMBER : 0;
              case UNARY -> NUMERIC_UNARY.contains(op) ? NUMBER : 0;
              case MOVE -> kind(known, block, i.left());
              case ADD -> {
                int left = kind(known, block, i.left()), right = kind(known, block, i.right());
                yield left == STRING || right == STRING
                    ? STRING
                    : left == NUMBER && right == NUMBER ? NUMBER : 0;
              }
              default -> 0;
            });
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

  private static final Set<Operator>
      EQUALITY = EnumSet.range(Operator.LOOSE_EQUALS, Operator.STRICT_NOT_EQUALS),
      NUMERIC_UNARY = EnumSet.of(Operator.NEGATE, Operator.PLUS, Operator.BIT_NOT);
  private static final Set<Op> JUMPS =
      EnumSet.of(Op.JUMP, Op.TRUE, Op.FALSE, Op.OPTIONAL, Op.PRESENT, Op.NEXT, Op.EXIT_LOOP);

  private static final int NUMBER = 1, STRING = 2;

  // A known kind is block plus the kind. Kinds are under 4, so the block is a multiple of 4.
  private static int kind(int[] known, int block, int r) {
    return r >= 0 && r < known.length && (known[r] & ~3) == block ? known[r] & 3 : 0;
  }

  private static void set(int[] known, int block, int r, int kind) {
    if (r >= 0 && r < known.length) known[r] = block | kind;
  }

  /** Definitions whose result is worth speculating on, given the registers that want numbers. */
  static BitSet speculable(Code code, BitSet wanted) {
    BitSet sites = new BitSet();
    var ops = code.instructions();
    for (int pc = 0; pc < ops.size(); pc++) {
      var i = ops.get(pc);
      if (!wanted.get(i.dest())) continue;
      if (SPECULABLE.contains(i.op())
          || (i.op() == Op.ADD || i.op() == Op.BINARY) && SPECULATED_ARITHMETIC.contains(i.data()))
        sites.set(pc);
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
    var header = ClassHeader.decode(payload);
    byte[] bytes = ClassHeader.classBytes(payload);
    MethodHandle entry, direct = null, typed = null;
    try {
      var lookup = MethodHandles.lookup().defineHiddenClass(bytes, true);
      entry =
          lookup.findStatic(
              lookup.lookupClass(),
              ENTRY_NAME,
              MethodType.methodType(boolean.class, RuntimeRealm.class, Frame.class));
      if (header.arity() >= 0)
        direct =
            lookup.findStatic(
                lookup.lookupClass(),
                CallProtocol.FRAMELESS_NAME,
                MethodType.fromMethodDescriptorString(
                    header.framelessType().descriptorString(),
                    OptimizingCompiler.class.getClassLoader()));
      if (header.typed() != 0)
        typed =
            lookup.findStatic(
                lookup.lookupClass(),
                CallProtocol.TYPED_NAME,
                MethodType.fromMethodDescriptorString(
                    header.typedType().descriptorString(),
                    OptimizingCompiler.class.getClassLoader()));
    } catch (ReflectiveOperationException e) {
      throw new AssertionError(e);
    }
    var result =
        new OptimizedCode(
            key,
            entry,
            direct,
            typed,
            header.resumes(),
            params != 0 || !spec.isEmpty(),
            header.returnsFrameless(),
            header.collects(),
            header.split());
    synchronized (compiled) {
      compiled.putIfAbsent(key, result);
      if (compiled.size() > TierPolicy.OPTIMIZED_CACHE) compiled.pollFirstEntry();
    }
    return result;
  }

  /// Removes code that its body no longer runs from the cache, so that the JVM can unload its
  /// class. A body in another script with the same content keeps the code while it runs it.
  ///
  /// @param code the code, or null
  static void release(OptimizedCode code) {
    if (code == null) return;
    synchronized (compiled) {
      compiled.remove(code.key, code);
    }
  }

  // The class as the compiler builds it, without either cache, for tests.
  byte[] classBytes() {
    return ClassHeader.classBytes(payload());
  }

  private byte[] payload() {
    analyze();
    var layout = new EntryLayout(code, body, flow, frameless, plan, exact);
    byte[] bytes = layout.generate();
    // The layout can change the frameless plan and the storage plan as it makes the class smaller.
    var frameless = layout.frameless();
    return new ClassHeader(
            frameless.frameless == null ? -1 : body.arity,
            !frameless.typedEntry ? 0 : frameless.typedReturn ? 2 : 1,
            frameless.returnsFrameless,
            layout.framedInParts(),
            frameless.typedDoubles,
            body.collects,
            layout.plan().entries)
        .encode(bytes);
  }

  // Everything that has an effect on the emitted bytes. Realm values and binding identities never
  // appear, so a hit cannot capture another script's globals. The body's part is a digest that its
  // CompiledBody keeps, so each build hashes only what it speculates on.
  private String key() {
    return "optimized/210/"
        + TierPolicy.CODE_KEY
        + "/"
        + TierPolicy.SPECIALIZED
        + "/"
        + (exact ? "exact" : "coarse")
        + "/"
        + params
        + "/"
        + spec
        + "/"
        + CompiledBody.of(code).digest(code, OptimizingCompiler::content);
  }

  // The body as the generated code sees it. Each string starts with its length.
  static String content(Code code) {
    var key =
        new StringBuilder()
            .append(code.async())
            .append(code.generator())
            .append(code.arrow())
            .append(code.usesArguments())
            .append(code.mapsParameters())
            .append(code.strict())
            .append(code.classInitializer())
            .append(code.shape())
            .append(code.params().size())
            .append('/')
            .append(code.registers())
            .append('/')
            .append(code.vars().isEmpty())
            .append(code.blockFunctions().isEmpty());
    for (var i : code.instructions()) {
      key.append(';')
          .append(i.op().ordinal())
          .append(',')
          .append(i.dest())
          .append(',')
          .append(i.left())
          .append(',')
          .append(i.right())
          .append(',')
          .append(i.strict() ? 'S' : 's');
      Object data = i.data();
      switch (data) {
        case null -> key.append('n');
        case String s -> key.append('s').append(s.length()).append(':').append(s);
        case Operator o -> key.append('p').append(o.name());
        case Double x -> key.append('d').append(Double.doubleToRawLongBits(x));
        case Integer x -> key.append('i').append(x);
        case Boolean x -> key.append('b').append(x);
        case Map<?, ?> m -> key.append('m').append(m.isEmpty());
        case List<?> list -> {
          // The argument registers of a call.
          key.append('l').append(list.size());
          for (Object v : list) key.append(':').append(v);
        }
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

  // What the analysis decides about the entries of the body, for the diagnostic mode. This runs
  // the analysis of compile and emits nothing, so no cache changes. The built code tells what the
  // layout removed to make the class small enough.
  static Explanation explain(
      Code code, long params, BitSet sites, boolean exact, OptimizedCode built) {
    var compiler = new OptimizingCompiler(code, params, sites, exact);
    var refusal = FramelessPlan.refusal(new Body(code, compiler.params, sites));
    if (refusal != null) return new Explanation(refusal, null, null, false, Map.of());
    compiler.analyze();
    var frameless = compiler.frameless;
    var handovers = new TreeMap<Integer, Explanation.Handover>();
    for (int pc = 0; pc < compiler.body.n; pc++) {
      var handover = frameless.handover(pc);
      if (handover != null) handovers.put(pc, handover);
    }
    var name = new String[1];
    var typed = frameless.typedRefusal(compiler.plan, name);
    if (typed == null && built != null && built.typed == null) typed = Explanation.Typed.CLASS_SIZE;
    var none = built != null && !built.frameless() ? Explanation.Refusal.CLASS_SIZE : null;
    boolean mixed = typed == null && frameless.mixedReturn();
    return new Explanation(none, typed, name[0], mixed, handovers);
  }

  private void analyze() {
    body = new Body(code, params, spec);
    var regions = new TryRegions(body);
    flow = new TypeFlow(body, regions, null);
    if (TierPolicy.SPECIALIZED) {
      var virtual = Virtualization.find(body, flow);
      if (virtual != null) flow = new TypeFlow(body, regions, virtual);
    }
    frameless = new FramelessPlan(body, flow, Integer.MAX_VALUE);
    plan = new StoragePlan(body, flow, frameless, null, exact);
    frameless.planTyped(plan);
  }
}
