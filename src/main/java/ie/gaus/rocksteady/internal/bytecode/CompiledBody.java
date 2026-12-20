package ie.gaus.rocksteady.internal.bytecode;

import ie.gaus.rocksteady.internal.compiler.Instructions.Code;
import ie.gaus.rocksteady.internal.compiler.Instructions.Op;
import java.util.List;

/** JVM methods shared by all activations of one code body, including runs in other realms. */
public final class CompiledBody {
  private volatile BaselineCompiler baseline;
  volatile NumericCompiler.Template numeric;

  // Feedback follows the body even when a loop creates a fresh closure on each visit.
  // Save only the unbound form of x => x.method(name) or x => x.method("constant").
  public record StringTest(String property, String argument, boolean literal) {}

  private volatile int stringSamples;
  private volatile StringTest stringTest;

  public StringTest stringTest() {
    return stringTest;
  }

  public void observeStringTest(Code code) {
    if (stringSamples >= 64) return;
    synchronized (this) {
      if (++stringSamples != 64) return;
    }
    var ops = code.instructions();
    if (ops.size() != 6
        || code.params().size() != 1
        || code.usesArguments()
        || code.legacyForTests()) return;
    var entry = ops.get(0);
    var receiver = ops.get(1);
    var property = ops.get(2);
    var arg = ops.get(3);
    var call = ops.get(4);
    var result = ops.get(5);
    if (entry.op() == Op.LOCALS
        && receiver.op() == Op.MOVE
        && receiver.left() == entry.left()
        && property.op() == Op.PROPERTY
        && property.data() instanceof String method
        && property.left() == receiver.dest()
        && property.right() == 0
        && (arg.op() == Op.GET || arg.op() == Op.VALUE)
        && arg.data() instanceof String key
        && call.op() == Op.CALL
        && call.left() == property.dest()
        && call.right() == receiver.dest()
        && call.data().equals(List.of(arg.dest()))
        && result.op() == Op.RETURN
        && result.left() == call.dest())
      stringTest = new StringTest(method, key, arg.op() == Op.VALUE);
  }

  public static BaselineCompiler baseline(Code code) {
    var methods = code.methods();
    var ready = methods.baseline;
    if (ready != null) return ready;
    synchronized (methods) {
      if (methods.baseline == null) methods.baseline = new BaselineCompiler(code);
      return methods.baseline;
    }
  }
}
