package scriptajav;


final class Symbol {
  final String description;
  boolean registered;

  Symbol(String description) {
    this.description = description;
  }

  public String toString() {
    return "Symbol(" + (description == null ? "" : description) + ")";
  }
}
