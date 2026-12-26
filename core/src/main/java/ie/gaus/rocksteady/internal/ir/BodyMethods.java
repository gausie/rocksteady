package ie.gaus.rocksteady.internal.ir;

/// The JVM methods that the bytecode tiers keep for one code body (see
/// [Instructions.Code#methods]). This package does not know the bytecode tiers, so the bytecode
/// tiers extend this class. The compiler gives each body its object when it makes the body.
public abstract class BodyMethods {
  /// Makes the methods of a body.
  protected BodyMethods() {}
}
