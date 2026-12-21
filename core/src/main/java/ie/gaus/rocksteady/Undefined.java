package ie.gaus.rocksteady;

/// The type of the JavaScript `undefined` value.
///
/// JavaScript has two empty values. `undefined` is represented by [Engine#UNDEFINED], the only
/// instance of this class. JavaScript `null` is represented by Java `null`.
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
