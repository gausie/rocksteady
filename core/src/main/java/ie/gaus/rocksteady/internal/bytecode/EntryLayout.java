package ie.gaus.rocksteady.internal.bytecode;

import static ie.gaus.rocksteady.internal.bytecode.BytecodeLinkage.*;
import static ie.gaus.rocksteady.internal.bytecode.BytecodeLinkage.Optimized.*;

import ie.gaus.rocksteady.internal.ir.Instructions.Code;
import ie.gaus.rocksteady.internal.runtime.HandoverStats;
import java.lang.classfile.*;
import java.lang.classfile.attribute.CodeAttribute;
import java.lang.classfile.attribute.LineNumberInfo;
import java.lang.constant.ConstantDescs;
import java.util.*;

/// The methods of an optimized class: the framed entry, in parts or as one method, and the
/// frameless entries, in parts or not. The layout builds the class, and makes it smaller each time
/// a method is too large for the JVM or the JIT. It keeps what it finds on the body, so that a
/// later build of the body starts from there (see LayoutMemo).
final class EntryLayout {
  private final Code code;
  private final Body body;
  private final TypeFlow flow;
  private final boolean exact;
  private FramelessPlan frameless;
  private StoragePlan plan;
  // Whether the framed entry tries the property sites before its helpers. They make the method
  // larger, so a body that is too large with them does not use them.
  private boolean framedSites = TierPolicy.SPECIALIZED;
  // The parts of the framed entry, or null if it is one method.
  private SplitPlan split;
  private int partBytes = TierPolicy.PART_BYTES;
  // The size of each instruction's framed code, for the frameless plan of the measurement, or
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
  // Whether cold paths of the frameless entries share methods. A shared method that is too large
  // costs less to undo than the frameless entry.
  private boolean groupedColdPaths = true;

  EntryLayout(
      Code code,
      Body body,
      TypeFlow flow,
      FramelessPlan frameless,
      StoragePlan plan,
      boolean exact) {
    this.code = code;
    this.body = body;
    this.flow = flow;
    this.frameless = frameless;
    this.plan = plan;
    this.exact = exact;
  }

  // The frameless plan of the class that generate made.
  FramelessPlan frameless() {
    return frameless;
  }

  // The storage plan of that class.
  StoragePlan plan() {
    return plan;
  }

  // Whether that class has its framed entry in parts.
  boolean framedInParts() {
    return split != null;
  }

  // A frameless entry that is too large must not keep the framed entry in baseline. Without the
  // typed entry, and then with a frameless entry that only hands over, the class is smaller. The
  // layout splits a framed entry that is too large into parts. The parts become smaller each time
  // a part is too large.
  byte[] generate() {
    var methods = CompiledBody.of(code);
    var memo = methods.layout();
    if (memo.split()) {
      if (memo.framelessLimit() < Integer.MAX_VALUE && frameless.reducible())
        reduceFrameless(memo.framelessLimit());
      int[] known = memo.sizes();
      if (known != null && known.length == body.n) {
        sizes = known;
        unowned = memo.unowned();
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
          var known = methods.layout();
          methods.layout(
              estimated
                  ? known.split(framelessLimit, known.sizes(), known.unowned())
                  : known.split(framelessLimit, sizes, unowned));
          if (HandoverStats.ON)
            HandoverStats.count(
                "body split in " + split.parts() + " parts: " + CompiledBody.describe(code));
        }
        return built;
      } catch (TooLarge e) {
        if (!reduce(e.kinds)) throw e;
      }
    }
  }

  // Makes the entries smaller if some of their methods are too large. All changes for one build
  // happen at once, so the layout plans the parts for the frameless plan that the next build uses.
  private boolean reduce(Set<Kind> kinds) {
    if (kinds.contains(Kind.COLD) && groupedColdPaths) {
      groupedColdPaths = false;
      if (kinds.size() == 1) return true;
      kinds = EnumSet.copyOf(kinds);
      kinds.remove(Kind.COLD);
    }
    // Sizes from an earlier build can give a part that is too large. Measure them again first.
    if (parts != null && framelessEstimated && kinds.contains(Kind.FRAMELESS_PART)) {
      var methods = CompiledBody.of(code);
      methods.layout(methods.layout().withFramelessSizes(null));
      return true;
    }
    boolean typed = kinds.contains(Kind.TYPED),
        framed = kinds.contains(Kind.FRAMED),
        part = kinds.contains(Kind.FRAMED_PART),
        other = kinds.contains(Kind.FRAMELESS);
    if (framed && split != null || other && !frameless.reducible()) return false;
    // Parts as small as policy allows that are still too large do not get the property sites.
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
  // code of each instruction. The layout measures a range too large for one method in halves.
  private boolean measure(StoragePlan whole, int lo, int hi, int[] sizes, int[] other) {
    if (hi - lo <= 0) return true;
    byte[] built = null;
    // Line numbers are 16 bits.
    if (hi - lo < 65000)
      try {
        var emitter =
            new FramedEmitter(body, flow, whole, frameless, framedSites, lo, hi, true, true);
        // Only the size of the code counts, so the class needs no stack maps, which take much of
        // the time of a build.
        built =
            ClassFile.of(ClassFile.StackMapsOption.DROP_STACK_MAPS)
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

  // The layout splits a frameless entry too large for the JIT to compile quickly into parts. The
  // size of each instruction's code comes from the class with the entry as one method, and later
  // builds of the body use the same sizes. If that class is too large for the JVM, a class with
  // only the entry gives the sizes.
  private byte[] build() {
    parts = null;
    var methods = CompiledBody.of(code);
    int[] known = methods.layout().framelessSizes();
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
        methods.layout(methods.layout().withFramelessSizes(sizes));
        if (sizes != null) parts = FramelessParts.of(body, flow, plan, frameless, sizes);
      }
      if (parts != null) bytes = bytes != null ? withParts(bytes) : emit();
      else if (failed != null) throw failed;
    }
    if (parts != null && HandoverStats.ON)
      HandoverStats.count(
          "frameless entry in " + parts.parts() + " parts: " + CompiledBody.describe(code));
    // HotSpot does not JIT very large methods, which would be slower than baseline chunks.
    var large = EnumSet.noneOf(Kind.class);
    for (var method : ClassFile.of().parse(bytes).methods())
      if (((CodeAttribute) method.code().orElseThrow()).codeLength() > TierPolicy.MAX_METHOD_BYTES)
        large.addAll(Kind.of(method.methodName().stringValue()));
    if (!large.isEmpty()) throw new TooLarge(large);
    return bytes;
  }

  private static CodeAttribute framelessCode(byte[] bytes) {
    if (bytes == null) return null;
    for (var method : ClassFile.of().parse(bytes).methods())
      if (method.methodName().equalsString(CallProtocol.FRAMELESS_NAME))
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
                                      .startsWith(CallProtocol.FRAMELESS_NAME)
                                  || m.methodName()
                                      .stringValue()
                                      .startsWith(CallProtocol.TYPED_STUB)))
                  .andThen(ClassTransform.endHandler(this::framelessEntries)));
    } catch (IllegalArgumentException e) {
      throw new TooLarge(EnumSet.of(Kind.FRAMELESS));
    }
  }

  private void framelessEntries(ClassBuilder c) {
    if (frameless.frameless != null)
      new FramelessEmitter(body, flow, plan, frameless, false, parts, groupedColdPaths).emit(c);
    if (frameless.typedEntry)
      new FramelessEmitter(body, flow, plan, frameless, true, parts, groupedColdPaths).emit(c);
  }

  private byte[] framelessAlone() {
    try {
      return ClassFile.of()
          .build(
              OPTIMIZED,
              c ->
                  new FramelessEmitter(body, flow, plan, frameless, false, null, groupedColdPaths)
                      .emit(c));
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
      var kinds = EnumSet.noneOf(Kind.class);
      // A frameless entry in parts is seldom the cause.
      if (frameless.reducible() && (parts == null || split != null)) kinds.add(Kind.FRAMELESS);
      if (split == null) kinds.add(Kind.FRAMED);
      else if (kinds.isEmpty()) kinds.add(Kind.FRAMED_PART);
      throw new TooLarge(kinds);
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

  // The methods of the class, as far as the layout can make them smaller. A part of a frameless
  // entry is FRAMELESS_PART and also the kind of its entry.
  enum Kind {
    FRAMED,
    FRAMED_PART,
    FRAMELESS,
    TYPED,
    FRAMELESS_PART,
    // A method that holds cold paths of a frameless entry.
    COLD;

    static Set<Kind> of(String method) {
      if (method.contains(CallProtocol.COLD_MARK)) return EnumSet.of(COLD);
      Kind entry =
          method.startsWith(CallProtocol.TYPED_NAME) || method.startsWith(CallProtocol.TYPED_STUB)
              ? TYPED
              : method.equals(ENTRY_NAME)
                  ? FRAMED
                  : method.startsWith(FramedEmitter.PART_NAME) ? FRAMED_PART : FRAMELESS;
      return method.contains(CallProtocol.PART_MARK)
          ? EnumSet.of(entry, FRAMELESS_PART)
          : EnumSet.of(entry);
    }
  }

  static final class TooLarge extends RuntimeException {
    // The methods that are too large.
    final Set<Kind> kinds;

    TooLarge(Set<Kind> kinds) {
      super(null, null, false, false);
      this.kinds = kinds;
    }
  }

  /// What the builds of a body found about the layout of its entries. A later build of the body,
  /// for example a respeculation, starts from it and skips the builds that are too large.
  ///
  /// @param split whether a build split the framed entry
  /// @param framelessLimit the limit of the frameless plan of that build (see FramelessPlan)
  /// @param sizes the size of the framed code of each instruction in that build, or null
  /// @param unowned the size of the framed code that no instruction owns
  /// @param framelessSizes the size of the code of each instruction in the frameless entry of the
  ///   last build, then the size of the code that no instruction owns, or null
  record LayoutMemo(
      boolean split, int framelessLimit, int[] sizes, int unowned, int[] framelessSizes) {
    static final LayoutMemo NONE = new LayoutMemo(false, Integer.MAX_VALUE, null, 0, null);

    LayoutMemo split(int framelessLimit, int[] sizes, int unowned) {
      return new LayoutMemo(true, framelessLimit, sizes, unowned, framelessSizes);
    }

    LayoutMemo withFramelessSizes(int[] framelessSizes) {
      return new LayoutMemo(split, framelessLimit, sizes, unowned, framelessSizes);
    }
  }
}
