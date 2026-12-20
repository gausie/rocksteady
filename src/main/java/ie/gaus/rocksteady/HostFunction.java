package ie.gaus.rocksteady;

/** A Java callback invoked with JavaScript arguments. */
@FunctionalInterface
public interface HostFunction {
  Object invoke(Object... args);
}
