package ie.gaus.rocksteady.internal.bytecode;

import java.util.Map;

/// What the optimizer decides about the entries of a body, for the diagnostic mode. The diagnostic
/// mode turns these causes into text for a person.
///
/// @param frameless why calls of the body have no entry without a frame, or null if they have one
/// @param typed why the body has no entry that takes numbers without a box, or null if it has one
/// @param parameter the parameter that the typed cause names, or null
/// @param mixedReturn true if the body has a typed entry, and returns a number on some paths and a
///   different value on others
/// @param handovers why the entry without a frame makes the frame, by pc
public record Explanation(
    Refusal frameless,
    Typed typed,
    String parameter,
    boolean mixedReturn,
    Map<Integer, Handover> handovers) {
  /// Makes an explanation and keeps a copy of the map.
  ///
  /// @param frameless why calls have no entry without a frame, or null
  /// @param typed why the body has no typed entry, or null
  /// @param parameter the parameter that the typed cause names, or null
  /// @param mixedReturn true if only some returns give a number
  /// @param handovers why the entry without a frame makes the frame, by pc
  public Explanation {
    handovers = Map.copyOf(handovers);
  }

  /// Why a body has no entry without a frame.
  public enum Refusal {
    /// The engine makes no specialized code.
    NO_SPECIALIZATION,
    /// The variables of the body are in a scope on the heap.
    HEAP_SCOPE,
    /// The arguments object of the body maps its parameters.
    MAPPED_ARGUMENTS,
    /// The body is async.
    ASYNC,
    /// The body is a generator.
    GENERATOR,
    /// The body has more parameters than the entry takes.
    PARAMETERS,
    /// Some parameters are not in registers.
    PARAMETER_STORAGE,
    /// The layout removed the entry to keep the class small.
    CLASS_SIZE
  }

  /// Why a body has no typed entry.
  public enum Typed {
    /// The entry takes its arguments in an array.
    COLLECTS,
    /// A parameter is a boolean at the entry.
    BOOLEAN_PARAMETER,
    /// A parameter is a number at the entry, but the framed entry keeps it in a box.
    BOXED_PARAMETER,
    /// A register that is not a parameter is a number at the entry.
    NUMBER_LOCAL,
    /// No parameter is a number, and not all returns give a number.
    NOTHING,
    /// The layout removed the entry to keep the class small.
    CLASS_SIZE
  }

  /// Why the entry without a frame makes the frame at an instruction.
  public enum Cause {
    /// The instruction is in a try statement.
    IN_TRY,
    /// The instruction is a try statement.
    TRY,
    /// The instruction changes the scope.
    SCOPE,
    /// Optimized code gives the instruction to baseline code.
    EXIT,
    /// The instruction uses the arguments object.
    ARGUMENTS,
    /// An arrow function reads its receiver from its scope.
    ARROW_THIS,
    /// The key of a property access is of an unusual kind.
    KEY,
    /// The call is not a direct call.
    CALL,
    /// The construction is not a direct call.
    CONSTRUCT,
    /// The instruction is of a kind that needs a frame.
    OTHER,
    /// The fast path of the instruction did not apply.
    DECLINED,
    /// The entry runs only a part of the body, to keep its class small.
    PART
  }

  /// Why the entry without a frame makes the frame at an instruction.
  ///
  /// @param cause the cause
  /// @param at the instruction that needs the frame. This is a different instruction if no path
  ///   returns without a frame, and the entry makes the frame at once.
  /// @param entry true if no path returns without a frame
  public record Handover(Cause cause, int at, boolean entry) {}
}
