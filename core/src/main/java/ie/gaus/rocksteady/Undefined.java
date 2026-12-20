package ie.gaus.rocksteady;

/// The JavaScript `undefined` value.
///
/// JavaScript has two empty values. `undefined` is represented by [#INSTANCE], also available as
/// [Engine#UNDEFINED]. JavaScript `null` is represented by Java `null`.
public enum Undefined {
  /// The only instance.
  INSTANCE;

  /// Returns `"undefined"`.
  ///
  /// @return `"undefined"`
  @Override
  public String toString() {
    return "undefined";
  }
}
