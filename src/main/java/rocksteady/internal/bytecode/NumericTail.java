package rocksteady.internal.bytecode;

import static rocksteady.internal.runtime.Values.EMPTY;

import java.lang.invoke.MethodHandle;
import java.util.BitSet;
import rocksteady.internal.compiler.Instructions.Code;
import rocksteady.internal.compiler.Instructions.Op;
import rocksteady.internal.runtime.Frame;
import rocksteady.internal.runtime.RuntimeRealm;

/** Specialize the pure expression after the last native call. The active frame owns the result. */
public final class NumericTail {
  private static final NumericTail NONE = new NumericTail(-1, -1, null, null);

  private final int start;
  private final int condition;
  private final int[] inputs;
  private final MethodHandle entry;

  private NumericTail(int start, int condition, int[] inputs, MethodHandle entry) {
    this.start = start;
    this.condition = condition;
    this.inputs = inputs;
    this.entry = entry;
  }

  public static Object run(RuntimeRealm realm, Frame frame) {
    var methods = frame.code.methods();
    var tail = methods.nativeTail;
    if (tail == null) methods.nativeTail = tail = compile(frame.code);
    if (frame.pc != tail.start) return EMPTY;
    for (int slot : tail.inputs) {
      Object value = frame.regs[slot];
      if (slot == tail.condition ? !(value instanceof Boolean) : !(value instanceof Double))
        return EMPTY;
    }
    try {
      return tail.entry.invokeExact(realm, frame.regs);
    } catch (RuntimeException | Error e) {
      throw e;
    } catch (Throwable e) {
      throw new AssertionError(e);
    }
  }

  // Keep this template independent of the installed callback and its declared types.
  // Every input register is checked again, even when another realm shares the same code.
  private static NumericTail compile(Code code) {
    var ops = code.instructions();
    if (code.async()
        || code.generator()
        || code.registers() > 256
        || ops.size() > 512
        || ops.getFirst().op() != Op.LOCALS) return NONE;
    int start = ops.size();
    while (start > 0 && ops.get(start - 1).op() != Op.CALL) start--;
    if (start == 0 || start + 1 >= ops.size()) return NONE;
    int result = ops.get(start - 1).dest();
    BitSet reads = new BitSet(), writes = new BitSet();
    boolean useful = false;
    int condition = -1;
    for (int pc = start; pc < ops.size(); pc++) {
      var i = ops.get(pc);
      switch (i.op()) {
        case VALUE -> writes.set(i.dest());
        case MOVE, READ_LOCAL -> {
          reads.set(i.left());
          writes.set(i.dest());
        }
        case ADD, LESS, BINARY -> {
          useful = true;
          reads.set(i.left());
          reads.set(i.right());
          writes.set(i.dest());
        }
        case TRUE, FALSE -> {
          useful = true;
          reads.set(i.left());
          if (i.left() == result) condition = result;
        }
        case JUMP -> {}
        case RETURN -> reads.set(i.left());
        default -> {
          return NONE;
        }
      }
    }
    // A slot written inside the expression must be defined on every path before it is read.
    reads.andNot(writes);
    if (!useful || !reads.get(result)) return NONE;
    boolean[] bool = new boolean[code.registers()];
    if (condition >= 0) bool[condition] = true;
    if (!NumericCompiler.eligible(code, bool, -1, 0, start, reads)) return NONE;
    int[] inputs = reads.stream().toArray();
    var emitter = new NumericEmitter(code, bool, -1, false, false, start, inputs);
    return new NumericTail(start, condition, inputs, emitter.method());
  }
}
