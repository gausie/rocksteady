package ie.gaus.rocksteady;

/// Sets what a realm counts as one step of the step budget.
///
/// Each level counts the same steps in each [ExecutionMode]. Thus, if a script uses all its steps,
/// it stops at the same point in each mode. Built-in functions add steps for their work at each
/// level. For example, a sort adds steps for its comparisons, and a regular expression adds steps
/// for its match attempts.
///
/// The engine compiles different code for each level. Realms with the same level share compiled
/// code. If one host uses the two levels, the engine compiles the code that runs frequently two
/// times.
///
/// @see Realm.Builder#stepCounting
public enum StepCounting {
  /// Counts one step for each loop iteration and one step for each call of a JavaScript function.
  /// Code that makes no calls and has no loops takes no steps. This is the default. It is faster
  /// than [#EXACT], and a budget in these steps also stops a script that runs for too long. The
  /// realm finds a thread interrupt within 8,192 steps.
  COARSE,
  /// Counts one step for each instruction of the compiled script, and one more step when a function
  /// returns. Use this level if the host must have a step count that follows the size of the work
  /// closely. Code that counts in this level is slower.
  EXACT
}
