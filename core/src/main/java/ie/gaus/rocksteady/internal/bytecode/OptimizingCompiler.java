package ie.gaus.rocksteady.internal.bytecode;

import static ie.gaus.rocksteady.internal.bytecode.Body.*;
import static ie.gaus.rocksteady.internal.bytecode.BytecodeLinkage.*;
import static ie.gaus.rocksteady.internal.bytecode.BytecodeLinkage.Optimized.*;

import ie.gaus.rocksteady.Engine;
import ie.gaus.rocksteady.internal.compiler.Instructions.Code;
import ie.gaus.rocksteady.internal.compiler.Instructions.Handler;
import ie.gaus.rocksteady.internal.compiler.Instructions.Op;
import ie.gaus.rocksteady.internal.runtime.Frame;
import ie.gaus.rocksteady.internal.runtime.HandoverStats;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import java.lang.classfile.*;
import java.lang.classfile.attribute.CodeAttribute;
import java.lang.classfile.attribute.LineNumberInfo;
import java.lang.constant.ConstantDescs;
import java.lang.invoke.*;
import java.util.*;

/**
 * Compiles a whole body to one class. Registers whose values are provably or speculatively always
 * numbers or booleans live in JVM locals; every other register stays in the frame, so the runtime
 * operations shared with baseline code see exactly the state they expect.
 *
 * <p>The passes run in order. {@link TypeFlow} finds an abstract state per register and program
 * counter, {@link Virtualization} keeps some objects in locals, {@link FramelessPlan} and {@link
 * StoragePlan} decide the entries and where each register lives, and the emitters write the framed
 * entry ({@link FramedEmitter}) and the frameless entries ({@link FramelessEmitter}).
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
  // Whether the framed entry tries the property sites before its helpers. They make the method
  // larger, so a body that is too large with them goes without them.
  private boolean framedSites = TierPolicy.SPECIALIZED;
  // The parts of the framed entry, or null if it is one method.
  private SplitPlan split;
  private int partBytes = TierPolicy.PART_BYTES;
  // The size of each instruction's framed code, for the frameless plan it was measured with, or
  // null if the sizes are not known.
  private FramelessPlan measured;
  private int[] sizes;
  private int unowned;
  // Whether the sizes come from an earlier build with other types, so they are not exact.
  private boolean estimated;
  // The methods of the frameless entries, or null if each is one method, and whether they come
  // from the sizes of an earlier build.
  private FramelessParts parts;
  private boolean framelessEstimated;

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
              : "+".equals(op)
                  ? left != STRING && right != STRING
                  : ARITHMETIC.contains(op) || COMPARISON.contains(op)) {
            wanted.set(i.left());
            wanted.set(i.right());
          }
        }
        case UPDATE -> wanted.set(i.left());
        case UNARY -> {
          if ("-".equals(op)) wanted.set(i.left());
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

  private static final Set<String> EQUALITY = Set.of("==", "!=", "===", "!=="),
      NUMERIC_UNARY = Set.of("-", "+", "~");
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
    int end = HEADER + data.getInt(3);
    BitSet resumes = BitSet.valueOf(Arrays.copyOfRange(payload, HEADER, end));
    byte[] bytes = Arrays.copyOfRange(payload, end, payload.length);
    MethodHandle entry, direct = null, typed = null;
    try {
      var lookup = MethodHandles.lookup().defineHiddenClass(bytes, true);
      entry =
          lookup.findStatic(
              lookup.lookupClass(),
              ENTRY_NAME,
              MethodType.methodType(boolean.class, RuntimeRealm.class, Frame.class));
      if (payload[0] != 0)
        direct =
            lookup.findStatic(
                lookup.lookupClass(),
                FramelessEmitter.FRAMELESS_NAME,
                MethodType.fromMethodDescriptorString(
                    (payload[11] != 0
                            ? FramelessEmitter.collectingType()
                            : FramelessEmitter.framelessType(payload[0] - 1))
                        .descriptorString(),
                    OptimizingCompiler.class.getClassLoader()));
      if (payload[1] != 0)
        typed =
            lookup.findStatic(
                lookup.lookupClass(),
                FramelessEmitter.TYPED_NAME,
                MethodType.fromMethodDescriptorString(
                    FramelessEmitter.typedType(payload[0] - 1, data.getInt(7), payload[1] == 2)
                        .descriptorString(),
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
            (payload[2] & 1) != 0,
            payload[11] != 0,
            (payload[2] & 2) != 0);
    synchronized (compiled) {
      compiled.putIfAbsent(key, result);
      if (compiled.size() > TierPolicy.OPTIMIZED_CACHE) compiled.pollFirstEntry();
    }
    return result;
  }

  // One more than the parameters of the frameless entry (or 0), whether there is a typed entry
  // (2 if it returns a double), flags (1 if the entry can return without a frame, 2 if the framed
  // entry is split), the length of the entries, which parameters of the typed entry are doubles,
  // whether the frameless entry collects its arguments, the entries, then the class.
  private static final int HEADER = 12;

  private byte[] payload() {
    analyze();
    byte[] bytes = generate();
    byte[] resumes = plan.entries.toByteArray();
    return java.nio.ByteBuffer.allocate(HEADER + resumes.length + bytes.length)
        .put((byte) (frameless.frameless == null ? 0 : body.arity + 1))
        .put((byte) (!frameless.typedEntry ? 0 : frameless.typedReturn ? 2 : 1))
        .put((byte) ((frameless.returnsFrameless ? 1 : 0) | (split != null ? 2 : 0)))
        .putInt(resumes.length)
        .putInt(frameless.typedDoubles)
        .put((byte) (body.collects ? 1 : 0))
        .put(resumes)
        .put(bytes)
        .array();
  }

  // Everything that shapes the emitted bytes. Realm values and binding identities never appear,
  // so a hit cannot capture another script's globals. The body's part is a digest that its
  // CompiledBody keeps, so each build hashes only what it speculates on.
  private String key() {
    return "optimized/43/"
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
        + code.methods().digest(code, OptimizingCompiler::content);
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

  // A frameless entry that is too large must not keep the framed entry in baseline. Without the
  // typed entry, and then with a frameless entry that only hands over, the class is smaller. A
  // framed entry that is too large is split into parts, smaller each time a part is too large.
  private byte[] generate() {
    var methods = code.methods();
    if (methods.split) {
      if (methods.framelessLimit < Integer.MAX_VALUE && frameless.reducible())
        reduceFrameless(methods.framelessLimit);
      int[] known = methods.sizes;
      if (known != null && known.length == body.n) {
        sizes = known;
        unowned = methods.unowned;
        measured = frameless;
        estimated = true;
      }
      // A body that fits in one method after all does not take a frame for the parts.
      if (split() && split.parts() == 1) {
        split = null;
        plan = new StoragePlan(body, flow, frameless, null, exact);
      }
    }
    while (true) {
      try {
        byte[] built = build();
        if (split != null) {
          methods.split = true;
          methods.framelessLimit = framelessLimit;
          if (!estimated) {
            methods.unowned = unowned;
            methods.sizes = sizes;
          }
          if (HandoverStats.ON)
            HandoverStats.count(
                "body split in " + split.parts() + " parts: " + CompiledBody.describe(code));
        }
        return built;
      } catch (TooLarge e) {
        if (!reduce(e.methods)) throw e;
      }
    }
  }

  // Makes the entries smaller if some of their methods are too large. All changes for one build
  // happen at once, so the parts are planned for the frameless plan that the next build uses.
  private boolean reduce(List<String> methods) {
    // Sizes from an earlier build can give a part that is too large. Measure them again first.
    if (parts != null
        && framelessEstimated
        && methods.stream().anyMatch(m -> m.contains(FramelessEmitter.PART_MARK))) {
      code.methods().framelessSizes = null;
      return true;
    }
    boolean typed = false, framed = false, part = false, other = false;
    for (String method : methods) {
      if (method.startsWith(FramelessEmitter.TYPED_NAME) || method.startsWith("typed$"))
        typed = true;
      else if (method.equals(ENTRY_NAME)) framed = true;
      else if (method.startsWith(FramedEmitter.PART_NAME)) part = true;
      else other = true;
    }
    if (framed && split != null || other && !frameless.reducible()) return false;
    // Parts as small as policy allows that are still too large go without the property sites.
    boolean smallest = part && !estimated && partBytes <= TierPolicy.MIN_PART_BYTES;
    if (smallest && !framedSites) return false;
    if (typed) {
      frameless.dropTyped();
      if (HandoverStats.ON)
        HandoverStats.count("body without typed entry: " + CompiledBody.describe(code));
    }
    if (other) reduceFrameless(frameless.smaller());
    if (part && estimated) measured = null;
    else if (smallest) dropSites();
    else if (part) partBytes = TierPolicy.smallerPart(partBytes);
    if (!(framed || part || other && split != null) || split()) return true;
    // A split is better than code without the property sites, so drop them only if no split
    // fits. The next build tries the body as one method, then in parts, without them.
    if (!framedSites) return false;
    dropSites();
    split = null;
    plan = new StoragePlan(body, flow, frameless, null, exact);
    return true;
  }

  private void dropSites() {
    framedSites = false;
    partBytes = TierPolicy.PART_BYTES;
    measured = null;
    if (HandoverStats.ON)
      HandoverStats.count("body without framed property sites: " + CompiledBody.describe(code));
  }

  // The limit of the frameless plan of this build.
  private int framelessLimit = Integer.MAX_VALUE;

  private void reduceFrameless(int limit) {
    framelessLimit = limit;
    frameless = new FramelessPlan(body, flow, limit);
    plan = new StoragePlan(body, flow, frameless, null, exact);
    if (HandoverStats.ON)
      HandoverStats.count(
          (limit == 0 ? "body with hand-over entry: " : "body with smaller frameless entry: ")
              + CompiledBody.describe(code));
  }

  // Plans the parts of the framed entry from the size of each instruction's code.
  private boolean split() {
    var whole = new StoragePlan(body, flow, frameless, null, exact);
    if (measured != frameless) {
      sizes = new int[body.n];
      int[] other = {0};
      if (!measure(whole, 0, body.n, sizes, other)) return false;
      unowned = other[0];
      measured = frameless;
      estimated = false;
    }
    split = SplitPlan.of(body, flow, whole, sizes, unowned, partBytes);
    if (split == null && estimated) {
      measured = null;
      return split();
    }
    if (split == null) return false;
    plan = new StoragePlan(body, flow, frameless, split.cuts, exact);
    // A new entry can box a parameter, and then the typed entry cannot pass it unboxed.
    if (frameless.typedEntry) {
      frameless.dropTyped();
      frameless.planTyped(plan);
    }
    return true;
  }

  // The bytes of code for each instruction in a range, from a method with a line number at the
  // code of each instruction. A range too large for one method is measured in halves.
  private boolean measure(StoragePlan whole, int lo, int hi, int[] sizes, int[] other) {
    if (hi - lo <= 0) return true;
    byte[] built = null;
    // Line numbers are 16 bits.
    if (hi - lo < 65000)
      try {
        var emitter =
            new FramedEmitter(body, flow, whole, frameless, framedSites, lo, hi, true, true);
        built =
            ClassFile.of()
                .build(
                    OPTIMIZED,
                    c ->
                        c.withMethodBody(
                            FramedEmitter.PART_NAME, FramedEmitter.PART, 0, emitter::emit));
      } catch (IllegalArgumentException e) {
        if (hi - lo == 1) return false;
      }
    if (built == null) {
      int mid = (lo + hi) >>> 1;
      return measure(whole, lo, mid, sizes, other) && measure(whole, mid, hi, sizes, other);
    }
    var code =
        (CodeAttribute) ClassFile.of().parse(built).methods().getFirst().code().orElseThrow();
    var lines =
        code.findAttribute(Attributes.lineNumberTable()).orElseThrow().lineNumbers().stream()
            .sorted(Comparator.comparingInt(LineNumberInfo::startPc))
            .toList();
    int unowned = lines.isEmpty() ? code.codeLength() : lines.getFirst().startPc();
    for (int k = 0; k < lines.size(); k++) {
      int end = k + 1 < lines.size() ? lines.get(k + 1).startPc() : code.codeLength();
      int size = end - lines.get(k).startPc(), line = lines.get(k).lineNumber();
      if (line == 0) unowned += size;
      else sizes[lo + line - 1] += size;
    }
    // Each entry has a case in two switches, which SplitPlan counts with its instruction.
    int entries = whole.entries.get(lo, hi).cardinality();
    other[0] = Math.max(other[0], unowned - 16 * entries);
    return true;
  }

  // A frameless entry too large for the JIT to compile quickly is split into parts. The size of
  // each instruction's code comes from the class with the entry as one method, and later builds
  // of the body use the same sizes. If that class is too large for the JVM, a class with only the
  // entry gives the sizes.
  private byte[] build() {
    parts = null;
    var methods = code.methods();
    int[] known = methods.framelessSizes;
    framelessEstimated = known != null && known.length == body.n + 1;
    byte[] bytes;
    if (framelessEstimated) {
      parts = FramelessParts.of(body, flow, plan, frameless, known);
      bytes = emit();
    } else {
      TooLarge failed = null;
      bytes = null;
      try {
        bytes = emit();
      } catch (TooLarge e) {
        failed = e;
      }
      if (frameless.frameless != null) {
        int[] sizes =
            FramelessParts.sizes(framelessCode(bytes != null ? bytes : framelessAlone()), body.n);
        methods.framelessSizes = sizes;
        if (sizes != null) parts = FramelessParts.of(body, flow, plan, frameless, sizes);
      }
      if (parts != null) bytes = bytes != null ? withParts(bytes) : emit();
      else if (failed != null) throw failed;
    }
    if (parts != null && HandoverStats.ON)
      HandoverStats.count(
          "frameless entry in " + parts.parts() + " parts: " + CompiledBody.describe(code));
    // HotSpot does not JIT very large methods, which would be slower than baseline chunks.
    var large = new ArrayList<String>();
    for (var method : ClassFile.of().parse(bytes).methods())
      if (((CodeAttribute) method.code().orElseThrow()).codeLength() > TierPolicy.MAX_METHOD_BYTES)
        large.add(method.methodName().stringValue());
    if (!large.isEmpty()) throw new TooLarge(large);
    return bytes;
  }

  private static CodeAttribute framelessCode(byte[] bytes) {
    if (bytes == null) return null;
    for (var method : ClassFile.of().parse(bytes).methods())
      if (method.methodName().equalsString(FramelessEmitter.FRAMELESS_NAME))
        return (CodeAttribute) method.code().orElseThrow();
    return null;
  }

  // The class with the frameless entries in parts. The framed methods stay as they are.
  private byte[] withParts(byte[] whole) {
    try {
      return ClassFile.of()
          .transformClass(
              ClassFile.of().parse(whole),
              ClassTransform.dropping(
                      e ->
                          e instanceof MethodModel m
                              && (m.methodName()
                                      .stringValue()
                                      .startsWith(FramelessEmitter.FRAMELESS_NAME)
                                  || m.methodName().stringValue().startsWith("typed$")))
                  .andThen(ClassTransform.endHandler(this::framelessEntries)));
    } catch (IllegalArgumentException e) {
      throw new TooLarge(List.of(FramelessEmitter.FRAMELESS_NAME));
    }
  }

  private void framelessEntries(ClassBuilder c) {
    if (frameless.frameless != null)
      new FramelessEmitter(body, flow, plan, frameless, false, parts).emit(c);
    if (frameless.typedEntry)
      new FramelessEmitter(body, flow, plan, frameless, true, parts).emit(c);
  }

  private byte[] framelessAlone() {
    try {
      return ClassFile.of()
          .build(
              OPTIMIZED,
              c -> new FramelessEmitter(body, flow, plan, frameless, false, null).emit(c));
    } catch (IllegalArgumentException e) {
      return null;
    }
  }

  private byte[] emit() {
    byte[] bytes;
    try {
      bytes =
          ClassFile.of()
              .build(
                  OPTIMIZED,
                  c -> {
                    if (split == null)
                      c.withMethodBody(
                          ENTRY_NAME,
                          ENTRY,
                          ClassFile.ACC_STATIC,
                          new FramedEmitter(body, flow, plan, frameless, framedSites)::emit);
                    else {
                      c.withMethodBody(ENTRY_NAME, ENTRY, ClassFile.ACC_STATIC, this::driver);
                      for (int k = 0; k < split.parts(); k++) {
                        var part =
                            new FramedEmitter(
                                body,
                                flow,
                                plan,
                                frameless,
                                framedSites,
                                split.bounds[k],
                                split.bounds[k + 1],
                                true,
                                false);
                        c.withMethodBody(
                            FramedEmitter.PART_NAME + k,
                            FramedEmitter.PART,
                            ClassFile.ACC_STATIC | ClassFile.ACC_PRIVATE,
                            part::emit);
                      }
                    }
                    framelessEntries(c);
                  });
    } catch (IllegalArgumentException e) {
      // The JVM's own 64 KiB method limit. The framed entry is the largest method, then the
      // frameless entry that runs the same code, which is then too large for the JIT as well.
      var methods = new ArrayList<String>();
      // A frameless entry in parts is seldom the cause.
      if (frameless.reducible() && (parts == null || split != null))
        methods.add(FramelessEmitter.FRAMELESS_NAME);
      if (split == null) methods.add(ENTRY_NAME);
      else if (methods.isEmpty()) methods.add(FramedEmitter.PART_NAME);
      throw new TooLarge(methods);
    }
    return bytes;
  }

  // The framed entry of a split body calls the part that holds the frame's pc until a part
  // returns something other than CONTINUE. A part that cannot start at the pc after an earlier
  // part ran returns true, so the trampoline continues the frame in baseline code.
  private void driver(CodeBuilder out) {
    int first = 2, pc = 3, result = 4;
    out.iconst_1().istore(first);
    Label loop = out.newBoundLabel(), returned = out.newLabel();
    out.aload(1).getfield(FRAME, "pc", ConstantDescs.CD_int).istore(pc);
    for (int k = 0; k < split.parts(); k++) {
      Label next = out.newLabel();
      if (k + 1 < split.parts()) out.iload(pc).loadConstant(split.bounds[k + 1]).if_icmpge(next);
      out.aload(0)
          .aload(1)
          .invokestatic(OPTIMIZED, FramedEmitter.PART_NAME + k, FramedEmitter.PART);
      out.goto_(returned).labelBinding(next);
    }
    Label done = out.newLabel(), ran = out.newLabel();
    out.labelBinding(returned).istore(result);
    out.iload(result).loadConstant(FramedEmitter.CONTINUE).if_icmpne(done);
    out.iconst_0().istore(first).goto_(loop);
    out.labelBinding(done).iload(result).ifne(ran).iload(first).ifeq(ran);
    out.iconst_0().ireturn();
    out.labelBinding(ran).iconst_1().ireturn();
  }

  static final class TooLarge extends RuntimeException {
    // The names of the methods that are too large.
    final List<String> methods;

    TooLarge(List<String> methods) {
      super(null, null, false, false);
      this.methods = methods;
    }
  }
}
