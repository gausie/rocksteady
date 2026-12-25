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

  /// An instruction. The strict flag is true for an op in [#MODAL] that is in strict code. Thus the
  /// helper of the op does not find the mode from the frame. A class heritage or a computed key in
  /// sloppy code is strict code, so the flag can change in one function.
  public record Instruction(
      Op op, int dest, int left, int right, Object data, int offset, boolean strict) {
    public Instruction(Op op, int dest, int left, int right, Object data, int offset) {
      this(op, dest, left, right, data, offset, false);
    }
  }

  /// The ops that do a different thing at run time in strict code.
  public static final Set<Op> MODAL =
      EnumSet.of(Op.PUT, Op.SET, Op.DELETE, Op.GET_RESOLVED, Op.CALL, Op.EVAL);

  public record Binding(boolean constant, Code function) {}

  /// The form of the parameters of a function. Simple parameters are plain names. If the parameters
  /// are not simple, each parameter has a synthetic name. The parameter scope of the body then
  /// binds the patterns and the default values. Rest is true if the last parameter gets the
  /// remaining arguments. Length is the length of the function: the number of parameters before the
  /// first default value or rest parameter.
  public record ParameterShape(boolean simple, int length, boolean rest) {
    public static final ParameterShape NONE = new ParameterShape(true, 0, false);
  }

  // blockFunctions names the functions in blocks of sloppy script or eval code that may also get
  // a var binding when the code starts. Function code has them in vars.
  public record Code(
      List<String> params,
      ParameterShape shape,
      boolean generator,
      boolean async,
      boolean usesArguments,
      boolean arrow,
      boolean classInitializer,
      boolean strict,
      Set<String> vars,
      Set<String> blockFunctions,
      int registers,
      List<Instruction> instructions,
      SourceSpan span,
      CompiledBody methods) {
    public Code(
        List<String> params,
        ParameterShape shape,
        boolean generator,
        boolean async,
        boolean usesArguments,
        boolean arrow,
        boolean classInitializer,
        boolean strict,
        Set<String> vars,
        Set<String> blockFunctions,
        int registers,
        List<Instruction> instructions,
        SourceSpan span) {
      this(
          params,
          shape,
          generator,
          async,
          usesArguments,
          arrow,
          classInitializer,
          strict,
          vars,
          blockFunctions,
          registers,
          instructions,
          span,
          new CompiledBody());
    }

    /// Whether a call changes a primitive or missing this value to an object. This is true for
    /// sloppy code that has its own this value.
    public boolean boxesThis() {
      return !strict && !arrow;
    }

    /// Whether a call keeps its arguments for the legacy fn.arguments. A method of sloppy code also
    /// keeps them, but nothing reads them. Thus the result depends only on the code.
    public boolean keepsArguments() {
      return !strict && !arrow && !generator && !async;
    }

    /**
     * Whether calls get a mapped arguments object: sloppy code with simple parameters. Its callee
     * property is then the function itself.
     */
    public boolean mappedArguments() {
      return usesArguments && !strict && !arrow && shape.simple();
    }

    /** Whether a call's arguments object can alias its parameters. */
    public boolean mapsParameters() {
      return !params.isEmpty() && mappedArguments();
    }

    /// The register of the first parameter, or -1 if the parameters are not in registers. Local
    /// lowering puts a LOCALS instruction first when it moves the parameters to registers.
    public int parameterBase() {
      Instruction first = instructions.getFirst();
      return first.op() == Op.LOCALS ? first.left() : -1;
    }

    Code withSpan(SourceSpan span) {
      return new Code(
          params,
          shape,
          generator,
          async,
          usesArguments,
          arrow,
          classInitializer,
          strict,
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
