package ie.gaus.rocksteady;

/// Controls how the engine compiles functions to JVM code.
///
/// When a function is called for the first time, the engine compiles it to one JVM method. This
/// method has its operations inline, and calls between compiled functions go directly. The engine
/// can then compile the function again, specialized for the types that it saw. For example, the
/// specialized code can keep numbers as primitive `double` values.
///
/// Specialized code has guards. If a value does not agree with the assumptions of the code, the
/// activation continues in general code from the same point, with the same results. The mode
/// changes performance, but it does not change behaviour. The results, the step counts and the
/// point where a script uses all its steps are the same in each mode, at each [StepCounting] level.
/// Only the instruction at which the realm finds a thread interrupt can be different, as [Realm]
/// describes.
///
/// @see Realm.Builder#execution
public enum ExecutionMode {
  /// Do not compile whole functions. Each instruction runs through the general code for that
  /// instruction. This mode is mainly for comparison and tests.
  BASELINE,
  /// Compile each function on its first call. Specialize it after a number of calls. This is the
  /// default.
  TIERED,
  /// Specialize the functions that are eligible on their first call.
  EAGER
}
