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

  /// The compiled form of a script or a function. blockFunctions names the functions in blocks of
  /// sloppy script or eval code that may also get a var binding when the code starts. Function code
  /// has them in vars.
  ///
  /// A function body can wait for its register lowering until it is first read (see
  /// [LocalLowering.Pending]). Thus this is a class and not a record: the lowered instructions
  /// replace the pending body in the field, so that each later read costs no more than before. The
  /// accessors, equals, hashCode and toString are those of a record with these components.
  public static final class Code {
    private final List<String> params;
    private final ParameterShape shape;
    private final boolean generator, async, usesArguments, arrow, classInitializer, strict;
    private final Set<String> vars, blockFunctions;
    private final SourceSpan span;
    private final CompiledBody methods;
    // The body that waits for its lowering, or null if the instructions were final at once.
    private final LocalLowering.Pending pending;
    // The pending body, or the instructions after the lowering. The field is not volatile, because
    // baseline code reads it often. A race is safe: the lowering runs once under the lock of the
    // pending body, and both values are immutable lists with final fields. A thread that still
    // reads the pending body gets the same lowered body from it.
    private List<Instruction> instructions;
    // -1 until the lowering. Volatile, so that a thread that reads a count also sees the lowered
    // instructions.
    private volatile int registers;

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
        SourceSpan span,
        CompiledBody methods) {
      this.params = params;
      this.shape = shape;
      this.generator = generator;
      this.async = async;
      this.usesArguments = usesArguments;
      this.arrow = arrow;
      this.classInitializer = classInitializer;
      this.strict = strict;
      this.vars = vars;
      this.blockFunctions = blockFunctions;
      this.instructions = instructions;
      pending = instructions instanceof LocalLowering.Pending body ? body : null;
      this.registers = pending != null ? -1 : registers;
      this.span = span;
      this.methods = methods;
    }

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

    public List<String> params() {
      return params;
    }

    public ParameterShape shape() {
      return shape;
    }

    public boolean generator() {
      return generator;
    }

    public boolean async() {
      return async;
    }

    public boolean usesArguments() {
      return usesArguments;
    }

    public boolean arrow() {
      return arrow;
    }

    public boolean classInitializer() {
      return classInitializer;
    }

    public boolean strict() {
      return strict;
    }

    public Set<String> vars() {
      return vars;
    }

    public Set<String> blockFunctions() {
      return blockFunctions;
    }

    public SourceSpan span() {
      return span;
    }

    public CompiledBody methods() {
      return methods;
    }

    /// The instructions of the body, after the register lowering.
    ///
    /// @return the instructions
    public List<Instruction> instructions() {
      var body = instructions;
      return body instanceof LocalLowering.Pending ? lowered().body() : body;
    }

    /// The registers that a frame of the body has, after the register lowering.
    ///
    /// @return the number of registers
    public int registers() {
      int count = registers;
      return count >= 0 ? count : lowered().registers();
    }

    private LocalLowering.Pending.Lowered lowered() {
      var lowered = pending.lowered();
      instructions = lowered.body();
      registers = lowered.registers();
      return lowered;
    }

    // The body if its lowering waited for its first use, or null.
    LocalLowering.Pending pending() {
      return pending;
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
      Instruction first = instructions().getFirst();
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
          pending != null ? -1 : registers,
          pending != null ? pending : instructions,
          span,
          methods);
    }

    private List<Object> components() {
      return Arrays.asList(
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
          registers(),
          instructions(),
          span,
          methods);
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof Code code && components().equals(code.components());
    }

    @Override
    public int hashCode() {
      return components().hashCode();
    }

    @Override
    public String toString() {
      return ("Code[params=%s, shape=%s, generator=%s, async=%s, usesArguments=%s, arrow=%s, "
              + "classInitializer=%s, strict=%s, vars=%s, blockFunctions=%s, registers=%s, "
              + "instructions=%s, span=%s, methods=%s]")
          .formatted(components().toArray());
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
