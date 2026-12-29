package ie.gaus.rocksteady.internal.regexp;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/// A set of characters that one atom of a pattern matches. The matcher tests one code unit, or one
/// code point in Unicode mode.
abstract class CharClass {
  abstract boolean test(int c);

  // The answers for ASCII, one bit each, so that the common case needs no virtual call.
  private long low, high;
  private boolean prepared;

  /// Keeps the answers for ASCII. Call it before has.
  final CharClass prepare() {
    if (!prepared) {
      for (int c = 0; c < 128; c++)
        if (test(c)) {
          if (c < 64) low |= 1L << c;
          else high |= 1L << c;
        }
      prepared = true;
    }
    return this;
  }

  final boolean has(int c) {
    if (c < 64) return (low >>> c & 1) != 0;
    if (c < 128) return (high >>> c & 1) != 0;
    return test(c);
  }

  /// The characters that any of the sets match.
  static CharClass union(List<CharClass> sets) {
    CharClass[] all = sets.toArray(new CharClass[0]);
    return new CharClass() {
      @Override
      boolean test(int c) {
        for (CharClass set : all) if (set.test(c)) return true;
        return false;
      }
    }.prepare();
  }

  /// A set for the common atoms that the engine can test without java.util.regex, or null.
  static CharClass known(String raw, boolean unicode, boolean insensitive, boolean dotAll) {
    if (raw.equals(".")) return dotAll ? ALL : DOT;
    int c = raw.codePointAt(0);
    if (raw.length() == Character.charCount(c) && c != '\\') {
      if (Character.isSurrogate(raw.charAt(0))) return null;
      // A letter or a character outside ASCII can have other cases.
      if (insensitive && (c >= 128 || Character.isLetter(c))) return null;
      return new Single(c);
    }
    if (raw.length() != 2 || c != '\\') return null;
    char e = raw.charAt(1);
    return switch (e) {
      case 'd' -> DIGIT;
      case 'D' -> new Not(DIGIT);
      // With u and i, \w also matches U+017F and U+212A.
      case 'w' -> unicode && insensitive ? null : WORD;
      case 'W' -> unicode && insensitive ? null : new Not(WORD);
      case 's' -> SPACE;
      case 'S' -> new Not(SPACE);
      case 'n' -> new Single('\n');
      case 'r' -> new Single('\r');
      case 't' -> new Single('\t');
      case 'f' -> new Single('\f');
      case 'v' -> new Single(0x0b);
      case '0' -> new Single(0);
      default -> "^$\\.*+?()[]{}|/-".indexOf(e) >= 0 ? new Single(e) : null;
    };
  }

  static final class Single extends CharClass {
    final int c;

    Single(int c) {
      this.c = c;
    }

    @Override
    boolean test(int c) {
      return c == this.c;
    }
  }

  private static final class Not extends CharClass {
    final CharClass set;

    Not(CharClass set) {
      this.set = set;
    }

    @Override
    boolean test(int c) {
      return !set.test(c);
    }
  }

  private static final CharClass ALL =
      new CharClass() {
        @Override
        boolean test(int c) {
          return true;
        }
      };

  private static final CharClass DOT =
      new CharClass() {
        @Override
        boolean test(int c) {
          return c > 0x2029 || c != '\n' && c != '\r' && c != 0x2028 && c != 0x2029;
        }
      };

  private static final CharClass DIGIT =
      new CharClass() {
        @Override
        boolean test(int c) {
          return c >= '0' && c <= '9';
        }
      };

  private static final CharClass WORD =
      new CharClass() {
        @Override
        boolean test(int c) {
          return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '_';
        }
      };

  // The WhiteSpace and LineTerminator characters of ECMAScript.
  private static final CharClass SPACE =
      new CharClass() {
        @Override
        boolean test(int c) {
          if (c < 128) return c == ' ' || c >= 0x09 && c <= 0x0d;
          return c == 0xa0
              || c == 0x1680
              || c >= 0x2000 && c <= 0x200a
              || c == 0x2028
              || c == 0x2029
              || c == 0x202f
              || c == 0x205f
              || c == 0x3000
              || c == 0xfeff;
        }
      };

  /// Any other atom. java.util.regex decides each character once. The class keeps all answers for
  /// the first 256 characters, and the recent answers for other characters. A realm uses one thread
  /// at a time, so the shared matcher is safe.
  static final class Lookup extends CharClass implements CharSequence {
    private final byte[] known = new byte[256];
    // For other characters: the character, shifted left, plus one for a match. -1 if empty.
    private int[] recent;
    private final Matcher matcher;
    private final char[] units = new char[2];
    private int length;

    Lookup(Pattern pattern) {
      matcher = pattern.matcher("");
    }

    @Override
    boolean test(int c) {
      if (c < known.length) {
        byte b = known[c];
        if (b == 0) known[c] = b = decide(c) ? (byte) 1 : (byte) 2;
        return b == 1;
      }
      if (recent == null) {
        recent = new int[64];
        java.util.Arrays.fill(recent, -1);
      }
      int slot = c & 63, entry = recent[slot];
      if (entry >>> 1 == c) return (entry & 1) != 0;
      boolean match = decide(c);
      recent[slot] = c << 1 | (match ? 1 : 0);
      return match;
    }

    private boolean decide(int c) {
      length = Character.toChars(c, units, 0);
      return matcher.reset(this).matches();
    }

    @Override
    public int length() {
      return length;
    }

    @Override
    public char charAt(int index) {
      return units[index];
    }

    @Override
    public CharSequence subSequence(int start, int end) {
      return new String(units, start, end - start);
    }

    @Override
    public String toString() {
      return new String(units, 0, length);
    }
  }
}
