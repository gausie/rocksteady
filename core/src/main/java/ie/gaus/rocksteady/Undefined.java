package ie.gaus.rocksteady;

/// The type of the JavaScript `undefined` value.
///
/// JavaScript has two empty values. [Engine#UNDEFINED] represents `undefined`. It is the only
/// instance of this class. Java `null` represents JavaScript `null`.
public final class Undefined {
  static final Undefined INSTANCE = new Undefined();

  private Undefined() {}

  /// Returns `"undefined"`.
  ///
  /// @return `"undefined"`
  @Override
  public String toString() {
    return "undefined";
  }
}
