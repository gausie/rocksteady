package ie.gaus.rocksteady.internal.compiler;

import ie.gaus.rocksteady.internal.bytecode.CompiledBody;
import java.util.*;

/** Register instructions and immutable code metadata shared by both bytecode compilers. */
public final class Instructions {
  public enum Op {
    TEMPLATE,
    IMPORT,
    SUPER,
    NEW_TARGET,
    REGEXP,
    REBIND,
    PULL,
    APPEND,
    SPREAD,
    ITER,
    STEP,
    REST,
    ITER_READY,
    CLOSE,
    PROPERTY_KEY,
    COERCE,
    COPY,
    VALUE,
    GET,
    RESOLVE,
    SET,
    INIT,
    LOCALS,
    RESET_LOCALS,
    READ_LOCAL,
    WRITE_LOCAL,
    ENTER,
    LEAVE,
    CLASS,
    FUNCTION,
    NAME,
    CALL,
    EVAL,
    CONSTRUCT,
    TRY,
    THROW,
    RESOURCE,
    DISPOSE,
    COMPLETE,
    RESUME,
    YIELD,
    RETURN,
    RESULT,
    SAVE_ENV,
    EXIT_LOOP,
    KEYS,
    NEXT,
    DELETE,
    JUMP,
    OPTIONAL,
    PRESENT,
    TRUE,
    MOVE,
    TYPE_NAME,
    FALSE,
    ADD,
    LESS,
    PRIVATE_IN,
    BINARY,
    UPDATE,
    UNARY,
    ARRAY,
    OBJECT,
    GETTER,
    SETTER,
    DEFINE,
    PUT,
    THIS,
    PROTO,
    PROPERTY,
    // Copies a function in a block of sloppy code to its var binding (Annex B.3.3).
    HOIST,
    // Reads a name through a reference that RESOLVE made, or through one it makes when left is
    // negative. Right picks the result: the value, its typeof, or the this value of a call.
    GET_RESOLVED
  }

  // What GET_RESOLVED gives in its right operand.
  public static final int RESOLVED_VALUE = 0, RESOLVED_TYPE = 1, RESOLVED_THIS = 2;

  public record Handler(int catcher, String name, int cleanup, int end) {}

  public record Instruction(Op op, int dest, int left, int right, Object data, int offset) {}

  public record Binding(boolean constant, Code function) {}

  // strictPcs lists the instructions of sloppy code that a class inside it makes strict.
  // blockFunctions names the functions in blocks of sloppy script or eval code that may also get
  // a var binding when the code starts. Function code has them in vars.
  public record Code(
      List<String> params,
      boolean generator,
      boolean async,
      boolean usesArguments,
      boolean arrow,
      boolean classInitializer,
      boolean strict,
      BitSet strictPcs,
      Set<String> vars,
      Set<String> blockFunctions,
      int registers,
      List<Instruction> instructions,
      SourceSpan span,
      CompiledBody methods) {
    public Code(
        List<String> params,
        boolean generator,
        boolean async,
        boolean usesArguments,
        boolean arrow,
        boolean classInitializer,
        boolean strict,
        BitSet strictPcs,
        Set<String> vars,
        Set<String> blockFunctions,
        int registers,
        List<Instruction> instructions,
        SourceSpan span) {
      this(
          params,
          generator,
          async,
          usesArguments,
          arrow,
          classInitializer,
          strict,
          strictPcs,
          vars,
          blockFunctions,
          registers,
          instructions,
          span,
          new CompiledBody());
    }

    /**
     * Whether calls get a mapped arguments object: sloppy code with simple parameters. Its callee
     * property is then the function itself.
     */
    public boolean mappedArguments() {
      return usesArguments
          && !strict
          && !arrow
          && (params.isEmpty()
              || !params.getFirst().startsWith("@") && !params.getFirst().startsWith("..."));
    }

    /** Whether a call's arguments object can alias its parameters. */
    public boolean mapsParameters() {
      return !params.isEmpty() && mappedArguments();
    }

    Code withSpan(SourceSpan span) {
      return new Code(
          params,
          generator,
          async,
          usesArguments,
          arrow,
          classInitializer,
          strict,
          strictPcs,
          vars,
          blockFunctions,
          registers,
          instructions,
          span,
          methods);
    }
  }

  public record SourceSpan(SourceText file, int start, int end) {
    public String source() {
      return file.text;
    }

    public String text() {
      return source().substring(start, end);
    }

    @Override
    public String toString() {
      return start + ".." + end;
    }
  }
}
