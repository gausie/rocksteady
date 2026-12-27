package ie.gaus.rocksteady;

/// A type of [Finding] in a [DiagnosticReport]. Each kind tells why the engine runs a part of a
/// script more slowly than it can.
///
/// A realm records only the events of its own code. All realms share the generated code and the
/// caches of its sites. Thus a site that a different realm filled can give fewer findings.
///
/// @see Diagnostics#only(java.util.Set)
public enum DiagnosticKind {
  /// Specialized code found a value of a type that it did not expect. The engine then removes the
  /// speculation and compiles the function again.
  SPECULATION_FAILED,
  /// Optimized code gave an instruction to baseline code, because the optimizer does not compile
  /// that instruction.
  OPTIMIZED_EXIT,
  /// A call without a frame made a frame part of the way through the function, because an
  /// instruction needs a frame.
  FRAME_HANDOVER,
  /// The function keeps its generic code, because the engine stopped its speculations.
  KEPT_GENERIC,
  /// The function stays in baseline code. The optimizer does not compile it.
  KEPT_IN_BASELINE,
  /// A property site found a small number of different object shapes.
  POLYMORPHIC_PROPERTY,
  /// A property site found too many different object shapes for its cache.
  MEGAMORPHIC_PROPERTY,
  /// An element read or write did not use the fast path for array elements.
  ELEMENT_DECLINED,
  /// A call site called a small number of different functions.
  POLYMORPHIC_CALL,
  /// A call site called too many different functions for its cache.
  MEGAMORPHIC_CALL,
  /// The optimized code of the function has no entry that takes numbers without a box.
  NO_TYPED_ENTRY,
  /// A call gave a number in a box, because the callee has no entry that takes numbers.
  BOXED_CALL,
  /// The variables of the function stay in a scope object on the heap, not in registers.
  HEAP_SCOPE,
  /// A name lookup did not find its binding in the cache of its site.
  NAME_CACHE_MISS
}
