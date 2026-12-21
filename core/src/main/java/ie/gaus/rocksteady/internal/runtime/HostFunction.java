package ie.gaus.rocksteady.internal.runtime;

/** A callable with no object identity, used by the engine's own harnesses and numeric callbacks. */
@FunctionalInterface
public interface HostFunction {
  Object invoke(Object... args);
}
