package ie.gaus.rocksteady;

/// Controls how the engine compiles functions to JVM code.
///
/// Every function that is not a generator or async function is compiled to one JVM method when it
/// is first called, with operations inlined and calls between compiled functions made directly.
/// Code can also be specialized on the types it has seen, for example keeping numbers as primitive
/// `double` values. Specialized code is guarded: if a value does not match its assumptions, the
/// activation continues in general code from the same point with identical results. The mode
/// changes performance, never behaviour: results, step counts and the point where a budget runs out
/// are the same. Only the instruction at which an interrupted thread is noticed can differ, as
/// [Realm] describes.
///
/// @see Realm.Builder#execution
public enum ExecutionMode {
  /// Never compile or specialize whole functions. Every instruction runs through the general
  /// per-instruction code. Mainly useful for comparison and testing.
  BASELINE,
  /// Compile each function on its first call and specialize it once it has been called a number of
  /// times. This is the default.
  TIERED,
  /// Specialize eligible functions on their first call.
  EAGER
}
