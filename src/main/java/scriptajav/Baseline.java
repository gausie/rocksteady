package scriptajav;

import static java.lang.constant.ConstantDescs.*;
import static scriptajav.Compiler.*;

import java.lang.classfile.*;
import java.lang.classfile.instruction.SwitchCase;
import java.lang.constant.*;
import java.lang.invoke.*;
import java.util.*;

/**
 * Link each operation to a runtime method once. A table at method entry supports resumption after
 * suspension, guest calls, control transfers and exception handling.
 */
final class Baseline {
  private static final int WIDTH = 128;
  private static final ClassDesc REALM = Engine.Realm.class.describeConstable().orElseThrow();
  private static final ClassDesc FRAME = Engine.Frame.class.describeConstable().orElseThrow();
  private static final MethodTypeDesc OP = MethodTypeDesc.of(CD_void, FRAME);
  private static final MethodTypeDesc ENTRY = MethodTypeDesc.of(CD_void, REALM, FRAME, CD_int);
  private static final DirectMethodHandleDesc LINK =
      MethodHandleDesc.ofMethod(
          DirectMethodHandleDesc.Kind.STATIC,
          Engine.class.describeConstable().orElseThrow(),
          "linkRead",
          MethodTypeDesc.of(CD_CallSite, CD_MethodHandles_Lookup, CD_String, CD_MethodType));
  private static final boolean CACHES = !Boolean.getBoolean("scriptajav.generic");
  // No guest literals, closures, or realm objects are retained in this cache.
  private static final SequencedMap<List<Op>, MethodHandle> cache =
      new LinkedHashMap<>(256, .75f, true);
  private final MethodHandle[] chunks;

  private final BitSet numericCalls = new BitSet();
  private BitSet tailCalls;

  boolean tailCall(int pc) {
    return tailCalls != null && tailCalls.get(pc);
  }

  // Follow the result through the moves and forward jumps at conditional
  // and logical expression joins. No other observable work may follow.
  private static boolean returnsCall(List<Compiler.Instruction> code, int pc, int result) {
    while (pc < code.size()) {
      var next = code.get(pc);
      switch (next.op()) {
        case RETURN -> {
          return next.left() == result;
        }
        case MOVE -> {
          if (next.left() != result) return false;
          result = next.dest();
          pc++;
        }
        case JUMP -> {
          int target = (int) next.data();
          if (target <= pc) return false;
          pc = target;
        }
        default -> {
          return false;
        }
      }
    }
    return false;
  }

  boolean numericCall(int pc) {
    return numericCalls.get(pc);
  }

  // Forward facts for straight-line expressions. Calls and joins invalidate
  // local knowledge. Runtime argument guards cover dynamic global values.
  private void infer(Code code) {
    BitSet numbers = new BitSet();
    Set<String> names = new HashSet<>();
    int pc = 0;
    for (var i : code.instructions()) {
      int d = i.dest(), a = i.left();
      switch (i.op()) {
        case VALUE -> numbers.set(d, i.data() instanceof Double);
        case MOVE, READ_LOCAL, WRITE_LOCAL -> numbers.set(d, numbers.get(a));
        case GET -> numbers.set(d, names.contains((String) i.data()));
        case INIT, SET -> {
          if (numbers.get(a)) names.add((String) i.data());
          else names.remove((String) i.data());
        }
        case ADD, BINARY ->
            numbers.set(
                d,
                numbers.get(a)
                    && numbers.get(i.right())
                    && Set.of("+", "-", "*", "/", "%").contains(i.data()));
        case CALL -> {
          if (!code.async() && !code.generator() && returnsCall(code.instructions(), pc + 1, d)) {
            if (tailCalls == null) tailCalls = new BitSet();
            tailCalls.set(pc);
          }
          var args = (List<?>) i.data();
          if (!args.isEmpty()
              && args.size() <= 2
              && args.stream().allMatch(k -> numbers.get((int) k))) numericCalls.set(pc);
          numbers.clear();
          names.clear();
        }
        case RESULT, LOCALS, FUNCTION -> {}
        default -> {
          numbers.clear();
          names.clear();
        }
      }
      pc++;
    }
  }

  Baseline(Code code) {
    if (code.instructions().stream().anyMatch(i -> i.op() == Op.CALL)) infer(code);
    var ins = code.instructions();
    chunks = new MethodHandle[Math.ceilDiv(ins.size(), WIDTH)];
    for (int k = 0; k < chunks.length; k++) {
      int start = k * WIDTH;
      var ops =
          ins.subList(start, Math.min(start + WIDTH, ins.size())).stream()
              .map(Compiler.Instruction::op)
              .toList();
      synchronized (cache) {
        chunks[k] = cache.computeIfAbsent(ops, Baseline::generate);
        if (cache.size() > 2048) cache.pollFirstEntry();
      }
    }
  }

  void run(Engine.Realm realm, Engine.Frame frame) {
    try {
      chunks[frame.pc / WIDTH].invokeExact(realm, frame, frame.pc % WIDTH);
    } catch (RuntimeException | Error e) {
      throw e;
    } catch (Throwable e) {
      throw new AssertionError(e);
    }
  }

  private static MethodHandle generate(List<Op> ops) {
    byte[] bytes =
        ClassCache.load(
            () -> "baseline/" + CACHES + "/" + ops,
            () ->
                ClassFile.of()
                    .build(
                        ClassDesc.of("scriptajav.Body"),
                        c ->
                            c.withMethodBody(
                                "run",
                                ENTRY,
                                ClassFile.ACC_STATIC,
                                out -> {
                                  List<SwitchCase> cases = new ArrayList<>();
                                  for (int k = 0; k < ops.size(); k++)
                                    cases.add(SwitchCase.of(k, out.newLabel()));
                                  out.iload(2).tableswitch(cases.getFirst().target(), cases);
                                  for (int k = 0; k < ops.size(); k++) {
                                    Op op = ops.get(k);
                                    String name =
                                        switch (op) {
                                          case SETTER -> "GETTER";
                                          case CALL, CONSTRUCT -> "EVAL";
                                          default -> op.name();
                                        };
                                    out.labelBinding(cases.get(k).target()).aload(0).aload(1);
                                    if (CACHES && op == Op.PROPERTY)
                                      out.invokedynamic(
                                          DynamicCallSiteDesc.of(
                                              LINK,
                                              "read" + k,
                                              MethodTypeDesc.of(CD_void, REALM, FRAME)));
                                    else out.invokevirtual(REALM, "op" + name, OP);
                                    // Only straight-line operations can fall through to the next
                                    // instruction.
                                    boolean stop =
                                        switch (op) {
                                          case CALL,
                                              CONSTRUCT,
                                              EVAL,
                                              PROPERTY,
                                              PUT,
                                              RETURN,
                                              YIELD,
                                              THROW,
                                              COMPLETE,
                                              RESUME,
                                              EXIT_LOOP,
                                              NEXT_KEY,
                                              JUMP,
                                              OPTIONAL,
                                              PRESENT,
                                              TRUE,
                                              FALSE ->
                                              true;
                                          default -> false;
                                        };
                                    if (stop || k + 1 == ops.size()) out.return_();
                                  }
                                })));
    try {
      var lookup = MethodHandles.lookup().defineHiddenClass(bytes, true);
      return lookup.findStatic(
          lookup.lookupClass(),
          "run",
          MethodType.methodType(void.class, Engine.Realm.class, Engine.Frame.class, int.class));
    } catch (ReflectiveOperationException e) {
      throw new AssertionError(e);
    }
  }
}
