package ie.gaus.rocksteady.internal.compiler;

import ie.gaus.rocksteady.internal.runtime.GuestException;
import java.util.regex.*;

/** Token cursor shared by JavaScript parsing and speculative TypeScript parsing. */
abstract class Lexer {
  // Strictness when the parser consumes a token, not when the lexer scans it. The lexer scans the
  // lookahead token after a directive or a strict function's closing brace under the wrong mode.
  abstract boolean strictSyntax();

  abstract boolean moduleGoal();

  int lastEnd;
  // Keep instruction offsets in the compiled source, but exclude synthetic prefixes in errors.
  int sourceStart;

  private static final class Numbers {
    static final Pattern LITERAL =
        Pattern.compile(
            "(?:0[xX][0-9a-fA-F](?:_?[0-9a-fA-F])*+|0[bB][01](?:_?[01])*+|0[oO][0-7](?:_?[0-7])*+|0|[1-9](?:_?[0-9])*+)n|0[xX][0-9a-fA-F](?:_?[0-9a-fA-F])*+|0[bB][01](?:_?[01])*+|0[oO][0-7](?:_?[0-7])*+|(?:[0-9](?:_?[0-9])*+(?:\\.(?:[0-9](?:_?[0-9])*+)?)?|\\.[0-9](?:_?[0-9])*+)(?:[Ee][+-]?[0-9](?:_?[0-9])*+)?");
  }

  private Matcher numeric;
  // Slots for the spellings of names that the lexer reuses. A power of two. Large enough that the
  // common names of a program seldom replace each other.
  private static final int NAMES = 256;
  private final String[] names;
  final String source;
  int end, pos, depth;
  String token;

  Lexer(String source) {
    this.source = source;
    names = source.length() >= 1024 ? new String[NAMES] : null;
  }

  GuestException syntax(String message) {
    return new GuestException(
            "SyntaxError", message + " at offset " + Math.max(0, pos - sourceStart))
        .syntaxAt(pos);
  }

  // Use only for a recognized production with a definite lexical or early error.
  // General token expectations and implementation limits stay unattributed.
  GuestException early(String rule) {
    return new GuestException(
            "SyntaxError",
            rule + " at offset " + Math.max(0, pos - sourceStart),
            GuestException.Origin.EARLY)
        .syntaxAt(pos);
  }

  boolean lineBefore, leadingHtmlComment;
  String decoded;
  // The current token is a legacy octal or non-octal decimal number, or a string with a legacy
  // octal or \8 \9 escape. Strict code rejects it when the parser consumes it.
  boolean legacyNumber, legacyEscape;
  int probing;
  // While above zero, the lexer gives this placeholder for an ASCII name, and does not copy the
  // spelling. A lookahead that only counts brackets sets it.
  int skipNames;
  static final String SKIPPED = "name";

  static boolean terminator(char c) {
    return c == '\r' || c == '\n' || c == 0x2028 || c == 0x2029;
  }

  private int hex(int count) {
    int value = 0;
    for (int i = 0; i < count; i++) {
      if (end >= source.length()) throw syntax("Incomplete escape");
      char digit = source.charAt(end++);
      int n = Character.digit(digit, 16);
      if (n < 0 || digit > 127) throw early("Invalid hexadecimal digit");
      value = value * 16 + n;
    }
    return value;
  }

  String scanString(char quote) {
    return scanString(quote, false);
  }

  String scanString(char quote, boolean tagged) {
    boolean invalid = false;
    var out = new StringBuilder();
    end++;
    while (end < source.length()) {
      char c = source.charAt(end++);
      if (c == quote) return invalid ? null : out.toString();
      if (quote == 96) {
        if (c == '$' && source.startsWith("{", end)) {
          end++;
          return invalid ? null : out.toString();
        }
        if (c == 13) {
          if (end < source.length() && source.charAt(end) == 10) end++;
          out.append((char) 10);
          continue;
        }
        if (c == 10) {
          out.append(c);
          continue;
        }
      }
      if (c == '\r' || c == '\n') break;
      if (c != '\\') {
        out.append(c);
        continue;
      }
      if (end == source.length()) break;
      char escape = source.charAt(end++);
      if (terminator(escape)) {
        if (escape == '\r' && end < source.length() && source.charAt(end) == '\n') end++;
        continue;
      }
      int resume = end;
      try {
        switch (escape) {
          case 'b' -> out.append('\b');
          case 't' -> out.append('\t');
          case 'n' -> out.append('\n');
          case 'v' -> out.append((char) 11);
          case 'f' -> out.append('\f');
          case 'r' -> out.append('\r');
          case 'x' -> out.append((char) hex(2));
          case 'u' -> {
            if (!source.startsWith("{", end)) {
              out.append((char) hex(4));
              break;
            }
            end++;
            int start = end, cp = 0;
            while (end < source.length() && source.charAt(end) != '}') {
              cp = cp * 16 + hex(1);
              if (cp > Character.MAX_CODE_POINT) throw early("Invalid Unicode code point");
            }
            if (end == start || end == source.length()) throw early("Incomplete Unicode escape");
            end++;
            out.appendCodePoint(cp);
          }
          default -> {
            if (escape >= '0' && escape <= '9') {
              boolean decimal = end < source.length() && Character.isDigit(source.charAt(end));
              if (escape != '0' || decimal) {
                if (quote == 96) throw early("Legacy numeric escape");
                legacyEscape = true;
              }
              if (escape < '8') {
                int octal = escape - '0';
                for (int i = 1; i < 3 && octal < 32 && end < source.length(); i++) {
                  char next = source.charAt(end);
                  if (next < '0' || next > '7') break;
                  octal = octal * 8 + next - '0';
                  end++;
                }
                out.append((char) octal);
                break;
              }
            }
            out.append(escape);
          }
        }
      } catch (GuestException error) {
        if (!tagged) throw error;
        invalid = true;
        end = resume;
      }
    }
    throw early("Unterminated string");
  }

  public static boolean idStart(int c) {
    // Unicode 17 DerivedCoreProperties.txt ID_Start delta from Java 25.
    return c == '$'
        || c == '_'
        || c != 0x2e2f
            && (Character.isUnicodeIdentifierStart(c)
                || c >= 0x88f
                    && (c == 0x88f
                        || c == 0xc5c
                        || c == 0xcdc
                        || c >= 0xa7ce && c <= 0xa7cf
                        || c == 0xa7d2
                        || c == 0xa7d4
                        || c == 0xa7f1
                        || c >= 0x10940 && c <= 0x10959
                        || c >= 0x10ec5 && c <= 0x10ec7
                        || c >= 0x11db0 && c <= 0x11ddb
                        || c >= 0x16ea0 && c <= 0x16eb8
                        || c >= 0x16ebb && c <= 0x16ed3
                        || c >= 0x16ff2 && c <= 0x16ff6
                        || c >= 0x187f8 && c <= 0x187ff
                        || c >= 0x18d09 && c <= 0x18d1e
                        || c >= 0x18d80 && c <= 0x18df2
                        || c >= 0x1e6c0 && c <= 0x1e6de
                        || c >= 0x1e6e0 && c <= 0x1e6e2
                        || c >= 0x1e6e4 && c <= 0x1e6e5
                        || c >= 0x1e6e7 && c <= 0x1e6ed
                        || c >= 0x1e6f0 && c <= 0x1e6f4
                        || c >= 0x1e6fe && c <= 0x1e6ff
                        || c >= 0x2b73a && c <= 0x2b73f
                        || c >= 0x2cea2 && c <= 0x2cead
                        || c >= 0x323b0 && c <= 0x33479));
  }

  public static boolean idPart(int c) {
    return idStart(c)
        || c != 0x2e2f
            && Character.isUnicodeIdentifierPart(c)
            && !Character.isIdentifierIgnorable(c)
        || c >= 0x1acf
            && (c >= 0x1acf && c <= 0x1add
                || c >= 0x1ae0 && c <= 0x1aeb
                || c >= 0x200c && c <= 0x200d
                || c >= 0x10efa && c <= 0x10efb
                || c >= 0x11b60 && c <= 0x11b67
                || c >= 0x11de0 && c <= 0x11de9
                || c == 0x1e6e3
                || c == 0x1e6e6
                || c >= 0x1e6ee && c <= 0x1e6ef
                || c == 0x1e6f5);
  }

  static boolean identifier(String text) {
    return !text.isEmpty() && idStart(text.codePointAt(0));
  }

  private String scanId() {
    boolean first = true;
    var result = new StringBuilder();
    if (source.charAt(end) == '#') {
      result.append('#');
      end++;
    }
    while (end < source.length()) {
      int cp = source.codePointAt(end);
      if (cp == '\\') {
        end++;
        if (end >= source.length() || source.charAt(end++) != 'u')
          throw early("Invalid identifier escape");
        if (end < source.length() && source.charAt(end) == '{') {
          end++;
          cp = 0;
          int start = end;
          while (end < source.length() && source.charAt(end) != '}') {
            cp = cp * 16 + hex(1);
            if (cp > 0x10ffff) throw early("Invalid identifier escape");
          }
          if (start == end || end >= source.length()) throw early("Invalid identifier escape");
          end++;
        } else cp = hex(4);
        if (first ? !idStart(cp) : !idPart(cp)) throw early("Invalid escaped identifier");
      } else {
        if (first ? !idStart(cp) : !idPart(cp)) break;
        end += Character.charCount(cp);
      }
      first = false;
      result.appendCodePoint(cp);
    }
    if (first) throw early("Missing private identifier after #");
    return result.toString();
  }

  static boolean digit(char c) {
    return c >= '0' && c <= '9';
  }

  static boolean asciiStart(char c) {
    return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c == '_' || c == '$';
  }

  // The class of each ASCII character, so that the lexer tests a character only once.
  private static final byte NAME = 1, DIGIT = 2, SPACE = 4;
  private static final byte[] ASCII = new byte[128];

  static {
    for (char c = 0; c < 128; c++) {
      if (asciiStart(c)) ASCII[c] = NAME;
      else if (digit(c)) ASCII[c] = DIGIT;
      else if (c == ' ' || c == '\n' || c == '\r' || c == '\t' || c == 11 || c == '\f')
        ASCII[c] = SPACE;
    }
  }

  // Reuse common identifiers locally. A collision just replaces a spelling.
  private String asciiName() {
    // Locals and not fields in the loop, so that the JIT keeps them in registers.
    String text = source;
    int start = pos, stop = start + 1, n = text.length();
    while (stop < n) {
      char c = text.charAt(stop);
      if (c > 127 || (ASCII[c] & (NAME | DIGIT)) == 0) {
        if (c == '\\' || c > 127 && idPart(text.codePointAt(stop))) {
          end = start;
          return scanId();
        }
        break;
      }
      stop++;
    }
    end = stop;
    if (skipNames > 0) return SKIPPED;
    int length = stop - start;
    // Minified code has many names of one character.
    if (length == 1) return LETTERS[text.charAt(start)];
    if (names == null || length > 64) return text.substring(start, stop);
    int slot = ((text.charAt(start) * 31 + text.charAt(stop - 1)) * 31 + length) & (NAMES - 1);
    String prior = names[slot];
    if (prior != null && prior.length() == length && spelled(prior, text, start)) return prior;
    return names[slot] = text.substring(start, stop);
  }

  private static final String[] LETTERS = new String[128];

  static {
    for (char c = 0; c < 128; c++) if (asciiStart(c)) LETTERS[c] = String.valueOf(c).intern();
  }

  // Whether the text at start has the spelling of the name. A loop is faster than startsWith for
  // the short names of most code.
  private static boolean spelled(String name, String text, int start) {
    for (int i = name.length() - 1; i >= 0; i--)
      if (name.charAt(i) != text.charAt(start + i)) return false;
    return true;
  }

  private String numberLiteral() {
    while (end < source.length() && digit(source.charAt(end))) end++;
    int digits = end - pos;
    boolean leadingZero = digits > 1 && source.charAt(pos) == '0';
    boolean octal = leadingZero;
    for (int i = pos + 1; octal && i < end; i++) octal = source.charAt(i) <= '7';
    if (end < source.length()) {
      char c = source.charAt(end);
      // A legacy octal integer ends at its digits: `07.5` is two literals and `07.x` a member.
      if (c == '.' && !octal || c == '_' || asciiStart(c)) {
        if (numeric == null) numeric = Numbers.LITERAL.matcher(source);
        if (!numeric.region(pos, source.length()).lookingAt()) throw syntax("Invalid number");
        end = numeric.end();
      }
    }
    String literal = source.substring(pos, end);
    boolean separator = literal.indexOf('_') >= 0;
    if (separator) {
      if (literal.startsWith("0_")) throw early("Invalid numeric separator");
      literal = literal.replace("_", "");
    }
    if (end < source.length()
        && (idStart(source.codePointAt(end))
            || source.charAt(end) == '\\'
            || Character.isDigit(source.charAt(end))))
      throw early("Identifier or digit immediately after number");
    // Legacy forms take no separators in any mode, and an octal one no fraction or exponent.
    if (leadingZero && (separator || octal && end - pos != digits))
      throw early("Invalid leading zero");
    legacyNumber = leadingZero;
    return literal;
  }

  // The radix-prefixed spelling of a legacy octal literal, or the literal unchanged.
  static String octal(String literal) {
    if (literal.length() < 2 || literal.charAt(0) != '0' || !digit(literal.charAt(1)))
      return literal;
    for (int i = 1; i < literal.length(); i++) if (literal.charAt(i) > '7') return literal;
    return "0o" + literal.substring(1);
  }

  private String punctuator(char c) {
    char next = pos + 1 < source.length() ? source.charAt(pos + 1) : 0;
    return switch (c) {
      case '(' -> "(";
      case ')' -> ")";
      case '[' -> "[";
      case ']' -> "]";
      case '{' -> "{";
      case '}' -> "}";
      case ';' -> ";";
      case ':' -> ":";
      case ',' -> ",";
      case '@' -> "@";
      case '~' -> "~";
      case '.' -> next == '.' && source.startsWith("...", pos) ? "..." : ".";
      case '+' -> next == '+' ? "++" : next == '=' ? "+=" : "+";
      case '-' -> next == '-' ? "--" : next == '=' ? "-=" : "-";
      case '*' ->
          next == '*' ? (source.startsWith("**=", pos) ? "**=" : "**") : next == '=' ? "*=" : "*";
      case '/' -> next == '=' ? "/=" : "/";
      case '%' -> next == '=' ? "%=" : "%";
      case '^' -> next == '=' ? "^=" : "^";
      case '!' -> next == '=' ? (source.startsWith("!==", pos) ? "!==" : "!=") : "!";
      case '=' ->
          next == '=' ? (source.startsWith("===", pos) ? "===" : "==") : next == '>' ? "=>" : "=";
      case '<' ->
          next == '<' ? (source.startsWith("<<=", pos) ? "<<=" : "<<") : next == '=' ? "<=" : "<";
      case '>' -> {
        if (next != '>') yield next == '=' ? ">=" : ">";
        if (source.startsWith(">>>", pos)) yield source.startsWith(">>>=", pos) ? ">>>=" : ">>>";
        yield source.startsWith(">>=", pos) ? ">>=" : ">>";
      }
      case '&' ->
          next == '&' ? (source.startsWith("&&=", pos) ? "&&=" : "&&") : next == '=' ? "&=" : "&";
      case '|' ->
          next == '|' ? (source.startsWith("||=", pos) ? "||=" : "||") : next == '=' ? "|=" : "|";
      case '?' -> {
        if (next == '?') yield source.startsWith("??=", pos) ? "??=" : "??";
        if (next == '.' && (pos + 2 == source.length() || !digit(source.charAt(pos + 2))))
          yield "?.";
        yield "?";
      }
      default -> throw syntax("Unexpected character");
    };
  }

  int afterSpaces() {
    int i = end;
    while (i < source.length() && (source.charAt(i) == ' ' || source.charAt(i) == '\t')) i++;
    return i;
  }

  String advance() {
    if ((legacyNumber || legacyEscape) && probing == 0 && strictSyntax())
      throw early(legacyNumber ? "Invalid leading zero" : "Legacy numeric escape");
    lastEnd = end;
    String old = token;
    lineBefore = false;
    decoded = null;
    legacyNumber = legacyEscape = false;
    while (true) {
      pos = end;
      if (end == source.length()) {
        token = "";
        return old;
      }
      char c = source.charAt(end);
      if (c < 128) {
        byte kind = ASCII[c];
        if (kind == SPACE) {
          lineBefore |= c == '\n' || c == '\r';
          end++;
          continue;
        }
        if (kind == NAME) {
          token = asciiName();
          return old;
        }
      }
      if (digit(c) || c == '.' && pos + 1 < source.length() && digit(source.charAt(pos + 1))) {
        token = numberLiteral();
        return old;
      }
      if (c == 96) {
        token = "`";
        end++;
        return old;
      }
      if (c == '\'' || c == '"') {
        decoded = scanString(c);
        token = source.substring(pos, end);
        return old;
      }
      if (c == ' '
          || c == 0xfeff
          || c > 127 && Character.isSpaceChar(c)
          || c == '\n'
          || c == '\r'
          || c == '\t'
          || c == 11
          || c == '\f') {
        lineBefore |= terminator(c);
        end++;
        continue;
      }
      boolean html =
          c == '<' && source.startsWith("<!--", end)
              || c == '-' && (lineBefore || lastEnd == 0) && source.startsWith("-->", end);
      if (html) {
        if (moduleGoal()) throw early("HTML comment in module");
        if (lastEnd == 0) leadingHtmlComment = true;
      }
      if (html || c == '/' && source.startsWith("//", end) || end == 0 && source.startsWith("#!")) {
        end += 2;
        while (end < source.length() && !terminator(source.charAt(end))) end++;
        continue;
      }
      if (c == '/' && source.startsWith("/*", end)) {
        int stop = source.indexOf("*/", end + 2);
        if (stop < 0) throw early("Unterminated comment");
        while (end < stop) lineBefore |= terminator(source.charAt(end++));
        end += 2;
        continue;
      }
      if (c == '#' || c == '\\' || c > 127 && idStart(source.codePointAt(end))) {
        token = scanId();
        return old;
      }
      if (c == 0x2e2f || c == 0x180e) throw early("Invalid source character");
      token = punctuator(c);
      end += token.length();
      return old;
    }
  }

  // Type-only syntax consumes original tokens and never emits instructions.
  // Speculation must restore positions, decoded strings and line breaks.
  boolean probe(java.util.function.BooleanSupplier test) {
    int start = pos, stop = end, nesting = depth, priorEnd = lastEnd, skipping = skipNames;
    String t = token, value = decoded;
    boolean line = lineBefore, number = legacyNumber, escape = legacyEscape;
    probing++;
    try {
      return test.getAsBoolean();
    } catch (GuestException ignored) {
      return false;
    } finally {
      probing--;
      legacyNumber = number;
      legacyEscape = escape;
      pos = start;
      end = stop;
      lastEnd = priorEnd;
      token = t;
      decoded = value;
      lineBefore = line;
      depth = nesting;
      skipNames = skipping;
    }
  }
}
