package rocksteady.internal.bytecode;

import static java.lang.constant.ConstantDescs.*;
import static rocksteady.internal.bytecode.BytecodeLinkage.*;

import java.lang.classfile.*;
import java.lang.classfile.instruction.SwitchCase;
import java.lang.constant.*;
import java.lang.invoke.*;
import java.util.*;
import rocksteady.internal.compiler.Instructions;
import rocksteady.internal.compiler.Instructions.Code;
import rocksteady.internal.compiler.Instructions.Op;
import rocksteady.internal.runtime.Frame;
import rocksteady.internal.runtime.RuntimeRealm;

/**
 * Link each operation to a runtime method once. A table at method entry supports resumption after
 * suspension, guest calls, control transfers and exception handling.
 */
public final class BaselineCompiler {
  private static final int WIDTH = 128;
  private static final MethodTypeDesc ENTRY = MethodTypeDesc.of(CD_void, REALM, FRAME, CD_int);
  private static final boolean CACHES = !Boolean.getBoolean("rocksteady.generic");
  // No guest literals, closures, or realm objects are retained in this cache.
  private static final SequencedMap<List<Op>, MethodHandle> cache =
      new LinkedHashMap<>(256, .75f, true);
  private final MethodHandle[] chunks;

  private final BitSet numericCalls = new BitSet();
  private BitSet tailCalls;

  public boolean tailCall(int pc) {
    return tailCalls != null && tailCalls.get(pc);
  }

  // Follow the result through the moves and forward jumps at conditional
  // and logical expression joins. No other observable work may follow.
  private static boolean returnsCall(List<Instructions.Instruction> code, int pc, int result) {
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

  public boolean numericCall(int pc) {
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

  public BaselineCompiler(Code code) {
    if (code.instructions().stream().anyMatch(i -> i.op() == Op.CALL)) infer(code);
    var ins = code.instructions();
    chunks = new MethodHandle[Math.ceilDiv(ins.size(), WIDTH)];
    for (int k = 0; k < chunks.length; k++) {
      int start = k * WIDTH;
      var ops =
          ins.subList(start, Math.min(start + WIDTH, ins.size())).stream()
              .map(Instructions.Instruction::op)
              .toList();
      synchronized (cache) {
        chunks[k] = cache.computeIfAbsent(ops, BaselineCompiler::generate);
        if (cache.size() > 2048) cache.pollFirstEntry();
      }
    }
  }

  public void run(RuntimeRealm realm, Frame frame) {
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
        DiskCodeCache.load(
            () -> "baseline/3/" + CACHES + "/" + ops,
            () ->
                ClassFile.of()
                    .build(
                        BODY,
                        c ->
                            c.withMethodBody(
                                ENTRY_NAME,
                                ENTRY,
                                ClassFile.ACC_STATIC,
                                out -> {
                                  List<SwitchCase> cases = new ArrayList<>();
                                  for (int k = 0; k < ops.size(); k++)
                                    cases.add(SwitchCase.of(k, out.newLabel()));
                                  out.iload(2).tableswitch(cases.getFirst().target(), cases);
                                  for (int k = 0; k < ops.size(); k++) {
                                    Op op = ops.get(k);

                                    out.labelBinding(cases.get(k).target()).aload(0).aload(1);
                                    if (CACHES && op == Op.PROPERTY)
                                      out.invokedynamic(
                                          DynamicCallSiteDesc.of(
                                              LINK,
                                              "read" + k,
                                              MethodTypeDesc.of(CD_void, REALM, FRAME)));
                                    else out.invokevirtual(REALM, operation(op), OP);
                                    if (k + 1 == ops.size()) {
                                      out.return_();
                                      continue;
                                    }
                                    switch (op) {
                                      // Accessors and guest calls can push a new frame. Direct
                                      // reads and synchronous calls can stay in this JVM method.
                                      case CALL, CONSTRUCT, EVAL, PROPERTY, PUT -> {
                                        (op == Op.CALL ? LEAVE_AFTER_CALL : HAS_CHILD)
                                            .emit(out.aload(1))
                                            .ifeq(cases.get(k + 1).target());
                                        out.return_();
                                      }
                                      case RETURN,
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
                                          out.return_();
                                      default -> {}
                                    }
                                  }
                                })));
    try {
      var lookup = MethodHandles.lookup().defineHiddenClass(bytes, true);
      return lookup.findStatic(
          lookup.lookupClass(),
          ENTRY_NAME,
          MethodType.methodType(void.class, RuntimeRealm.class, Frame.class, int.class));
    } catch (ReflectiveOperationException e) {
      throw new AssertionError(e);
    }
  }
}
