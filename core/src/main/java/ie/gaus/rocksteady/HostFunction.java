package ie.gaus.rocksteady;

/// A Java function callable from JavaScript, registered with [Realm#export] or [Realm#namespace].
///
/// Arguments arrive in the Java representation described in the [package
/// documentation][ie.gaus.rocksteady]. All JavaScript numbers arrive as [Double]. A missing
/// argument is simply absent from the array; it is not padded with `undefined`.
///
/// For typed arguments, access to the realm or registering classes, use
/// [ie.gaus.rocksteady.nativeapi.NativeModule] instead.
@FunctionalInterface
public interface HostFunction {
  /// Runs the function on the realm's thread.
  ///
  /// @param args the arguments passed by the script
  /// @return the result, which must be a value JavaScript can represent; return [Engine#UNDEFINED]
  ///   for no result. Any [Number] is converted to a JavaScript number.
  Object invoke(Object... args);
}
