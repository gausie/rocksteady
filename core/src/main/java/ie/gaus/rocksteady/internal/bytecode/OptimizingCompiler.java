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
  private Body body;
  private TypeFlow flow;
  private FramelessPlan frameless;
  private StoragePlan plan;
  // Whether the framed entry tries the property sites before its helpers. They make the method
  // larger, so a body that is too large with them goes without them.
  private boolean framedSites = CACHES;

  OptimizingCompiler(Code code, long params, BitSet sites) {
    this.code = code;
    this.params = Body.speculatedParams(code, params);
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
            payload[2] != 0,
            payload[11] != 0);
    synchronized (compiled) {
      compiled.putIfAbsent(key, result);
      if (compiled.size() > TierPolicy.OPTIMIZED_CACHE) compiled.pollFirstEntry();
    }
    return result;
  }

  // One more than the parameters of the frameless entry (or 0), whether there is a typed entry
  // (2 if it returns a double), whether the entry can return without a frame, the length of the
  // entries, which parameters of the typed entry are doubles, whether the frameless entry collects
  // its arguments, the entries, then the class.
  private static final int HEADER = 12;

  private byte[] payload() {
    analyze();
    byte[] bytes = generate();
    byte[] resumes = plan.entries.toByteArray();
    return java.nio.ByteBuffer.allocate(HEADER + resumes.length + bytes.length)
        .put((byte) (frameless.frameless == null ? 0 : body.arity + 1))
        .put((byte) (!frameless.typedEntry ? 0 : frameless.typedReturn ? 2 : 1))
        .put((byte) (frameless.returnsFrameless ? 1 : 0))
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
    return "optimized/23/"
        + TierPolicy.CODE_KEY
        + "/"
        + CACHES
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
    if (CACHES) {
      var virtual = Virtualization.find(body, flow);
      if (virtual != null) flow = new TypeFlow(body, regions, virtual);
    }
    frameless = new FramelessPlan(body, flow, false);
    plan = new StoragePlan(body, flow, frameless);
    frameless.planTyped(plan);
  }

  // A frameless entry that is too large must not keep the framed entry in baseline. Without the
  // typed entry, and then with a frameless entry that only hands over, the class is smaller.
  private byte[] generate() {
    while (true) {
      try {
        return build();
      } catch (TooLarge e) {
        if (!reduce(e.method)) throw e;
      }
    }
  }

  // Makes the frameless entries smaller if one of their methods is too large.
  private boolean reduce(String method) {
    if (method.equals(FramelessEmitter.TYPED_NAME) || method.startsWith("typed$")) {
      frameless.dropTyped();
      if (HandoverStats.ON)
        HandoverStats.count("body without typed entry: " + CompiledBody.describe(code));
      return true;
    }
    if (method.equals(ENTRY_NAME)) {
      if (!framedSites) return false;
      framedSites = false;
      if (HandoverStats.ON)
        HandoverStats.count("body without framed property sites: " + CompiledBody.describe(code));
      return true;
    }
    if (!frameless.reducible()) return false;
    frameless = new FramelessPlan(body, flow, true);
    plan = new StoragePlan(body, flow, frameless);
    if (HandoverStats.ON)
      HandoverStats.count("body with hand-over entry: " + CompiledBody.describe(code));
    return true;
  }

  private byte[] build() {
    byte[] bytes;
    try {
      var framed = new FramedEmitter(body, flow, plan, frameless, framedSites);
      bytes =
          ClassFile.of()
              .build(
                  OPTIMIZED,
                  c -> {
                    c.withMethodBody(ENTRY_NAME, ENTRY, ClassFile.ACC_STATIC, framed::emit);
                    if (frameless.frameless != null)
                      new FramelessEmitter(body, flow, plan, frameless, false).emit(c);
                    if (frameless.typedEntry)
                      new FramelessEmitter(body, flow, plan, frameless, true).emit(c);
                  });
    } catch (IllegalArgumentException e) {
      // The JVM's own 64 KiB method limit. The framed entry is the largest method, so it is the
      // one that is too large.
      throw new TooLarge(ENTRY_NAME);
    }
    // HotSpot does not JIT very large methods, which would be slower than baseline chunks.
    for (var method : ClassFile.of().parse(bytes).methods())
      if (((CodeAttribute) method.code().orElseThrow()).codeLength() > TierPolicy.MAX_METHOD_BYTES)
        throw new TooLarge(method.methodName().stringValue());
    return bytes;
  }

  static final class TooLarge extends RuntimeException {
    // The name of a method that is too large.
    final String method;

    TooLarge(String method) {
      super(null, null, false, false);
      this.method = method;
    }
  }
}
