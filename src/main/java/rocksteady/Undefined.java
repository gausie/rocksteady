package rocksteady;

/** The singleton value used for JavaScript undefined, distinct from Java null. */
public enum Undefined {
  INSTANCE;

  public String toString() {
    return "undefined";
  }
}
