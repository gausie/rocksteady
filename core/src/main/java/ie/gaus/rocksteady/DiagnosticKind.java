package ie.gaus.rocksteady;

/// A type of [Finding] in a [DiagnosticReport]. Each kind tells why the engine runs a part of a
/// script more slowly than it can.
///
/// The engine first runs a function without optimization. When the function runs frequently, the
/// engine optimizes it. It optimizes for the types of values that it saw, for example numbers.
///
/// A realm records only the events of its own code. All realms share the optimized code and what it
/// remembers about objects and functions. Thus code that a different realm ran first can give fewer
/// findings.
///
/// @see Diagnostics#only(java.util.Set)
public enum DiagnosticKind {
  /// A value of a new type reached code that the engine optimized for numbers. For example, a
  /// string reached a parameter that was always a number before. The engine then optimizes the
  /// function again without that assumption.
  SPECULATION_FAILED,
  /// The engine cannot optimize an expression, so the function continues in slower code from that
  /// expression.
  OPTIMIZED_EXIT,
  /// A call to the function changes to slower code part of the way through the function, or each
  /// call runs slower code. The reason tells which statement or expression causes it.
  FRAME_HANDOVER,
  /// Values of new types reached the function frequently. Thus the engine optimized it for all
  /// types of values, not only for the types that it saw.
  KEPT_GENERIC,
  /// The engine does not optimize the function, for example because it is too large.
  KEPT_IN_BASELINE,
  /// A property read or write sees objects of a small number of different shapes. Objects have
  /// different shapes when they have different properties, or the same properties in a different
  /// order.
  POLYMORPHIC_PROPERTY,
  /// A property read or write sees objects of many different shapes. This is much slower than a
  /// read or write that sees objects of one shape.
  MEGAMORPHIC_PROPERTY,
  /// A read or write of an array element is slow. For example, the array has holes or the index is
  /// past the end of the array.
  ELEMENT_DECLINED,
  /// A call calls a small number of different functions.
  POLYMORPHIC_CALL,
  /// A call calls many different functions, so the engine no longer optimizes it.
  MEGAMORPHIC_CALL,
  /// Calls cannot pass numbers to the function, or get numbers from it, directly. Each call then
  /// allocates an object for each number.
  NO_TYPED_ENTRY,
  /// A call passes numbers to a function that cannot take them directly. Each call then allocates
  /// an object for each number.
  BOXED_CALL,
  /// The engine keeps the variables of the function in an object, for example because a closure can
  /// see them. Access to the variables and calls to the function are slower.
  HEAP_SCOPE,
  /// A lookup of a variable is slow, for example because of a `with` statement, or because the
  /// variables of the program changed.
  NAME_CACHE_MISS
}
