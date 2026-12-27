package ie.gaus.rocksteady.internal.bytecode;

import static ie.gaus.rocksteady.internal.bytecode.BytecodeLinkage.*;
import static java.lang.constant.ConstantDescs.*;

import ie.gaus.rocksteady.internal.ir.Instructions;
import ie.gaus.rocksteady.internal.ir.Instructions.Code;
import ie.gaus.rocksteady.internal.ir.Instructions.Op;
import ie.gaus.rocksteady.internal.objects.SiteKind;
import ie.gaus.rocksteady.internal.runtime.Frame;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import java.lang.classfile.*;
import java.lang.classfile.constantpool.MethodRefEntry;
import java.lang.classfile.instruction.SwitchCase;
import java.lang.constant.*;
import java.lang.invoke.*;
import java.util.*;
import java.util.function.ObjIntConsumer;

/**
 * Link each operation to a runtime method once. A table at method entry supports resumption after
 * suspension, guest calls, control transfers and exception handling.
 */
public final class BaselineCompiler {
  private static final MethodTypeDesc ENTRY = MethodTypeDesc.of(CD_void, REALM, FRAME, CD_int);
  // The type of a property site, which reads its operands from the frame.
  private static final MethodTypeDesc SITE = MethodTypeDesc.of(CD_void, REALM, FRAME);
  // No guest literals, closures, or realm objects are retained in this cache.
  private static final SequencedMap<List<Op>, MethodHandle> cache =
      new LinkedHashMap<>(256, .75f, true);
  private final MethodHandle[] chunks;

  private BitSet tailCalls;

  public boolean tailCall(int pc) {
    return tailCalls != null && tailCalls.get(pc);
  }

  // Follow the result through the moves and forward jumps at conditional
  // and logical expression joins. No other observable work may follow.
  static boolean returnsCall(List<Instructions.Instruction> code, int pc, int result) {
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

  // A call whose result its function returns, where the callee can replace the caller's frame.
  // Only strict code has tail calls; a sloppy function stays on the stack for fn.caller.
  static boolean tailPosition(Code code, int pc) {
    var ops = code.instructions();
    return !code.async()
        && !code.generator()
        && ops.get(pc).strict()
        && returnsCall(ops, pc + 1, ops.get(pc).dest());
  }

  private void tailCalls(Code code) {
    var ops = code.instructions();
    for (int pc = 0; pc < ops.size(); pc++) {
      var op = ops.get(pc).op();
      // A direct eval call whose callee is not the eval function is an ordinary call.
      if ((op == Op.CALL || op == Op.EVAL) && tailPosition(code, pc)) {
        if (tailCalls == null) tailCalls = new BitSet();
        tailCalls.set(pc);
      }
    }
  }

  public BaselineCompiler(Code code) {
    tailCalls(code);
    var ins = code.instructions();
    chunks = new MethodHandle[Math.ceilDiv(ins.size(), TierPolicy.BASELINE_CHUNK)];
    for (int k = 0; k < chunks.length; k++) {
      int start = k * TierPolicy.BASELINE_CHUNK;
      var ops =
          ins.subList(start, Math.min(start + TierPolicy.BASELINE_CHUNK, ins.size())).stream()
              .map(Instructions.Instruction::op)
              .toList();
      synchronized (cache) {
        chunks[k] = cache.computeIfAbsent(ops, BaselineCompiler::generate);
        if (cache.size() > TierPolicy.BASELINE_CACHE) cache.pollFirstEntry();
      }
    }
  }

  // Gives the hidden class of each chunk with the pc of its first instruction. Other bodies can
  // share a chunk. Only a report of the diagnostic mode calls this.
  void owners(ObjIntConsumer<Class<?>> each) {
    var lookup = MethodHandles.lookup();
    for (int k = 0; k < chunks.length; k++)
      each.accept(
          lookup.revealDirect(chunks[k]).getDeclaringClass(), k * TierPolicy.BASELINE_CHUNK);
  }

  public void run(RuntimeRealm realm, Frame frame) {
    try {
      chunks[frame.pc / TierPolicy.BASELINE_CHUNK].invokeExact(
          realm, frame, frame.pc % TierPolicy.BASELINE_CHUNK);
    } catch (RuntimeException | Error e) {
      throw e;
    } catch (Throwable e) {
      throw new AssertionError(e);
    }
  }

  private static MethodHandle generate(List<Op> ops) {
    byte[] bytes =
        DiskCodeCache.load(
            () -> "baseline/4/" + TierPolicy.SPECIALIZED + "/" + ops,
            () ->
                ClassFile.of()
                    .build(
                        BODY,
                        c ->
                            c.withMethodBody(
                                ENTRY_NAME, ENTRY, ClassFile.ACC_STATIC, out -> emit(out, ops))));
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

  private static void emit(CodeBuilder out, List<Op> ops) {
    // Pool entries belong to this class. Resolve each runtime method once per chunk.
    var targets = new EnumMap<Op, MethodRefEntry>(Op.class);
    List<SwitchCase> cases = new ArrayList<>(ops.size());
    for (int k = 0; k < ops.size(); k++) cases.add(SwitchCase.of(k, out.newLabel()));
    Label dispatch = out.newLabel(), exit = out.newLabel();
    // The chunk is shared by position-independent operations, so find its first pc from the
    // entry. A jump to a pc in the chunk then continues here and not in the trampoline.
    out.aload(1).getfield(FRAME, "pc", CD_int).iload(2).isub().istore(3);
    out.labelBinding(dispatch).iload(2).tableswitch(0, ops.size() - 1, exit, cases);
    for (int k = 0; k < ops.size(); k++) {
      Op op = ops.get(k);

      out.labelBinding(cases.get(k).target()).aload(0).aload(1);
      if (TierPolicy.SPECIALIZED && op == Op.PROPERTY)
        out.invokedynamic(DynamicCallSiteDesc.of(LINK, SiteKind.READ.site(k), SITE));
      else if (TierPolicy.SPECIALIZED && op == Op.PUT)
        out.invokedynamic(DynamicCallSiteDesc.of(LINK, SiteKind.WRITE.site(k), SITE));
      else {
        var target = targets.get(op);
        if (target == null) {
          var helper = operation(op);
          target = out.constantPool().methodRefEntry(helper.owner(), helper.name(), helper.type());
          targets.put(op, target);
        }
        out.invokestatic(target);
      }
      switch (op) {
        // Accessors and guest calls can push a new frame. Direct
        // reads and synchronous calls can stay in this JVM method.
        case CALL, CONSTRUCT, EVAL, PROPERTY, PUT -> {
          if (k + 1 == ops.size()) out.return_();
          else HAS_CHILD.emit(out.aload(1)).ifeq(cases.get(k + 1).target()).return_();
        }
        case RETURN, YIELD, THROW, COMPLETE, RESUME -> out.return_();
        // A forward jump continues at once. A back edge to an earlier chunk goes through the
        // trampoline, which counts it. The realm counts a back edge in this chunk, and optimized
        // code can then take over at the loop header.
        case NEXT, EXIT_LOOP, JUMP, OPTIONAL, PRESENT, TRUE, FALSE -> {
          out.aload(1).getfield(FRAME, "pc", CD_int).iload(3).isub().istore(2);
          // An iterator step calls the guest through a nested trampoline. Do not run past a
          // frame that it pushes.
          if (op == Op.NEXT) HAS_CHILD.emit(out.aload(1)).ifne(exit);
          out.iload(2).iflt(exit);
          out.iload(2).loadConstant(k).if_icmpgt(dispatch);
          LOOP.emit(out.aload(0).aload(1)).ifne(dispatch).return_();
        }
        default -> {
          if (k + 1 == ops.size()) out.return_();
        }
      }
    }
    out.labelBinding(exit).return_();
  }
}
