package ie.gaus.rocksteady.internal.objects;

public final class Symbol {
  public final String description;
  public boolean registered;

  public Symbol(String description) {
    this.description = description;
  }

  public String toString() {
    return "Symbol(" + (description == null ? "" : description) + ")";
  }
}
