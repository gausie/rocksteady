package ie.gaus.rocksteady;

/// Controls when the engine specializes functions into numeric JVM code.
///
/// All guest code runs as generated JVM bytecode. Functions that only do arithmetic on numbers can
/// additionally be compiled to code working on primitive `double` values. Specialized code is
/// guarded: if a later call does not match its assumptions, the call falls back to the general code
/// with identical results. The mode changes performance, never behaviour.
///
/// @see Realm.Builder#execution
public enum ExecutionMode {
  /// Never specialize. Every function uses the general code.
  BASELINE,
  /// Specialize a function once it has been called with numeric arguments a number of times. This
  /// is the default.
  TIERED,
  /// Try to specialize eligible functions on their first call.
  EAGER
}
