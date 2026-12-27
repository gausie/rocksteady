package ie.gaus.rocksteady.internal.ir;

/// The operator of an `ADD`, `LESS`, `BINARY`, `UNARY` or `UPDATE` instruction. The tiers switch on
/// the constant, so they do not compare the source text of the operator on each run.
public enum Operator {
  ADD,
  SUBTRACT,
  MULTIPLY,
  DIVIDE,
  REMAINDER,
  POWER,
  AND,
  OR,
  XOR,
  SHIFT_LEFT,
  SHIFT_RIGHT,
  SHIFT_RIGHT_UNSIGNED,
  LESS,
  LESS_EQUAL,
  GREATER,
  GREATER_EQUAL,
  LOOSE_EQUALS,
  LOOSE_NOT_EQUALS,
  STRICT_EQUALS,
  STRICT_NOT_EQUALS,
  IN,
  INSTANCEOF,
  // Unary operators. STRING is the conversion of a template substitution.
  NEGATE,
  PLUS,
  BIT_NOT,
  NOT,
  TYPEOF,
  VOID,
  STRING,
  // Update operators.
  INCREMENT,
  DECREMENT;

  /// The binary operator with the given token.
  ///
  /// @param token the source text of the operator
  /// @return the operator
  public static Operator binary(String token) {
    return switch (token) {
      case "+" -> ADD;
      case "-" -> SUBTRACT;
      case "*" -> MULTIPLY;
      case "/" -> DIVIDE;
      case "%" -> REMAINDER;
      case "**" -> POWER;
      case "&" -> AND;
      case "|" -> OR;
      case "^" -> XOR;
      case "<<" -> SHIFT_LEFT;
      case ">>" -> SHIFT_RIGHT;
      case ">>>" -> SHIFT_RIGHT_UNSIGNED;
      case "<" -> LESS;
      case "<=" -> LESS_EQUAL;
      case ">" -> GREATER;
      case ">=" -> GREATER_EQUAL;
      case "==" -> LOOSE_EQUALS;
      case "!=" -> LOOSE_NOT_EQUALS;
      case "===" -> STRICT_EQUALS;
      case "!==" -> STRICT_NOT_EQUALS;
      case "in" -> IN;
      case "instanceof" -> INSTANCEOF;
      default -> throw new AssertionError(token);
    };
  }

  /// The unary operator with the given token.
  ///
  /// @param token the source text of the operator
  /// @return the operator
  public static Operator unary(String token) {
    return switch (token) {
      case "-" -> NEGATE;
      case "+" -> PLUS;
      case "~" -> BIT_NOT;
      case "!" -> NOT;
      case "typeof" -> TYPEOF;
      case "void" -> VOID;
      default -> throw new AssertionError(token);
    };
  }

  /// The update operator with the given token.
  ///
  /// @param token the source text of the operator
  /// @return the operator
  public static Operator update(String token) {
    return switch (token) {
      case "++" -> INCREMENT;
      case "--" -> DECREMENT;
      default -> throw new AssertionError(token);
    };
  }
}
