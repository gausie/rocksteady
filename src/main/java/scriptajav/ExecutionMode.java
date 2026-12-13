package scriptajav;


/** Controls when eligible functions are specialized to numeric JVM code. */
public enum ExecutionMode {
  BASELINE,
  TIERED,
  EAGER
}
