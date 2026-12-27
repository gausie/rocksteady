package ie.gaus.rocksteady.internal.objects;

/// The kinds of property site that generated code links through [PropertySites#link]. The name of
/// an `invokedynamic` site is the prefix of its kind, then its pc. The link step reads the kind
/// once, so the site that it links has no test of the kind.
public enum SiteKind {
  /// A framed read that takes its operands from the frame.
  READ("read"),
  /// A framed assignment that takes its operands from the frame.
  WRITE("write"),
  /// A frameless read at a string key.
  NAMED("frameless"),
  /// A frameless read at a string key, whose value is the callee of a call on the same receiver.
  METHOD("framelessMethod"),
  /// A frameless read at a key that is not known to be a string or a number.
  COMPUTED("framelessAt"),
  /// A frameless read at a number key.
  INDEX("index"),
  /// A frameless assignment at a string key.
  ASSIGN("framelessPut"),
  /// A frameless assignment at a key that is not known to be a string or a number.
  ASSIGN_AT("framelessPutAt"),
  /// A frameless assignment at a number key.
  PUT_INDEX("putIndex");

  private final String prefix;

  SiteKind(String prefix) {
    this.prefix = prefix;
  }

  /// The name of the site of this kind at a pc.
  ///
  /// @param pc the position of the instruction
  /// @return the name for the `invokedynamic` instruction
  public String site(int pc) {
    return prefix + pc;
  }

  // The pc of a site from its name: the digits at the end.
  static int pc(String name) {
    int end = name.length();
    while (end > 0 && Character.isDigit(name.charAt(end - 1))) end--;
    return Integer.parseInt(name, end, name.length(), 10);
  }

  // The kind of a site from its name. The pc is the digits at the end.
  static SiteKind of(String name) {
    int end = name.length();
    while (end > 0 && Character.isDigit(name.charAt(end - 1))) end--;
    String prefix = name.substring(0, end);
    for (SiteKind kind : values()) if (kind.prefix.equals(prefix)) return kind;
    throw new IllegalArgumentException("no property site kind for " + name);
  }
}
