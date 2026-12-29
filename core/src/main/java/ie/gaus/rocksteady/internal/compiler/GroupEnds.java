package ie.gaus.rocksteady.internal.compiler;

import ie.gaus.rocksteady.internal.bytecode.TierPolicy;
import java.util.Arrays;

/**
 * The bracket groups that a lookahead scanned. The offset of the opening token maps to the end of
 * the closing token and to the nesting below the group. This is a map with open addressing, because
 * a large source has one entry for each group.
 *
 * <p>The map also scans a group by its characters. This scan does not make tokens, so it is much
 * faster than the token scan of the parser. It stops at text that only the token scan can read.
 */
final class GroupEnds {
  private int[] keys;
  private long[] values;
  private int size;
  // The start and the stop of the last character scan that failed. A scan from an offset between
  // them usually gets to the same stop, so the token scan reads such a group at once.
  private int failedFrom = -1, failedAt = -1;
  // The open groups of a character scan: the offset and the deepest nesting below, in pairs.
  private int[] open = new int[32];

  GroupEnds(int sourceLength) {
    // A group has at least two characters, so most sources need no growth from this size.
    int capacity = Integer.highestOneBit(Math.max(16, sourceLength / 32)) * 2;
    keys = new int[capacity];
    values = new long[capacity];
    Arrays.fill(keys, -1);
  }

  static int end(long value) {
    return (int) value;
  }

  static int nesting(long value) {
    return (int) (value >>> 32);
  }

  /** The value for the offset, or -1 if the map has none. */
  long get(int offset) {
    int mask = keys.length - 1;
    for (int slot = mix(offset) & mask; ; slot = (slot + 1) & mask) {
      int key = keys[slot];
      if (key == offset) return values[slot];
      if (key < 0) return -1;
    }
  }

  void put(int offset, int end, int nesting) {
    if (2 * (size + 1) > keys.length) grow();
    long value = (long) nesting << 32 | end;
    int mask = keys.length - 1;
    for (int slot = mix(offset) & mask; ; slot = (slot + 1) & mask) {
      if (keys[slot] == offset) {
        values[slot] = value;
        return;
      }
      if (keys[slot] < 0) {
        keys[slot] = offset;
        values[slot] = value;
        size++;
        return;
      }
    }
  }

  private void grow() {
    int[] oldKeys = keys;
    long[] oldValues = values;
    keys = new int[oldKeys.length * 2];
    values = new long[oldKeys.length * 2];
    Arrays.fill(keys, -1);
    size = 0;
    for (int i = 0; i < oldKeys.length; i++)
      if (oldKeys[i] >= 0) put(oldKeys[i], end(oldValues[i]), nesting(oldValues[i]));
  }

  // Offsets of nearby groups differ in their low bits only.
  private static int mix(int offset) {
    int h = offset * 0x9E3779B1;
    return h ^ h >>> 16;
  }

  /**
   * Whether a slash after this word starts a regular expression. The word is from offset from to
   * offset to. Words that can also be names, such as of, yield and await, give a division.
   */
  static boolean regexAfter(String source, int from, int to) {
    return switch (to - from) {
      case 2 -> source.startsWith("in", from) || source.startsWith("do", from);
      case 3 -> source.startsWith("new", from);
      case 4 ->
          source.startsWith("void", from)
              || source.startsWith("case", from)
              || source.startsWith("else", from);
      case 5 -> source.startsWith("throw", from);
      case 6 ->
          source.startsWith("return", from)
              || source.startsWith("typeof", from)
              || source.startsWith("delete", from);
      case 7 -> source.startsWith("extends", from);
      case 10 -> source.startsWith("instanceof", from);
      default -> false;
    };
  }

  // The class of each ASCII character for the character scan. STOP is text that only the token
  // scan reads: templates, escapes, private names, characters that are not valid and HTML comments.
  private static final byte STOP = 0,
      SPACE = 1,
      OPERATOR = 2,
      WORD = 3,
      DIGIT = 4,
      OPEN = 5,
      CLOSE = 6,
      QUOTE = 7,
      SLASH = 8,
      DOT = 9,
      SIGN = 10,
      QUESTION = 11,
      LESS = 12;
  private static final byte[] CLASS = new byte[128];

  static {
    for (char c : " \t\n\r\u000b\f".toCharArray()) CLASS[c] = SPACE;
    for (char c : "!%&*,:;=>@^|~".toCharArray()) CLASS[c] = OPERATOR;
    for (char c = 0; c < 128; c++) if (Lexer.asciiStart(c)) CLASS[c] = WORD;
    for (char c = '0'; c <= '9'; c++) CLASS[c] = DIGIT;
    CLASS['('] = CLASS['['] = CLASS['{'] = OPEN;
    CLASS[')'] = CLASS[']'] = CLASS['}'] = CLOSE;
    CLASS['"'] = CLASS['\''] = QUOTE;
    CLASS['/'] = SLASH;
    CLASS['.'] = DOT;
    CLASS['+'] = CLASS['-'] = SIGN;
    CLASS['?'] = QUESTION;
    CLASS['<'] = LESS;
  }

  // What the last token of a character scan was. It decides if a slash starts a regular
  // expression. A name can be a keyword, so the scan reads its spelling only at a slash.
  private static final int AFTER_OPERATOR = 0, AFTER_VALUE = 1, AFTER_NAME = 2, AFTER_NUMBER = 3;

  // The characters of an ASCII name or number, so that a scan tests a character only once.
  private static final boolean[] NAME_PART = new boolean[128];

  static {
    for (char c = 0; c < 128; c++) NAME_PART[c] = CLASS[c] == WORD || CLASS[c] == DIGIT;
  }

  private static boolean wordPart(char c) {
    return c < 128 && NAME_PART[c];
  }

  /**
   * Scans the group that opens at offset start by its characters, and keeps the groups that it
   * closes. The scan agrees with the token scan of the parser on each group that it closes.
   *
   * @param room the levels of nesting that the group can have below it
   * @return the value for the group, or -1 if the token scan must read it
   */
  long scan(String source, int start, int room) {
    if (start > failedFrom && start <= failedAt) return -1;
    int stop = scanFrom(source, start, room);
    if (stop >= 0) {
      failedFrom = start;
      failedAt = stop;
      return -1;
    }
    return get(start);
  }

  // Returns -1 when the group closes, or the offset where the token scan must continue.
  private int scanFrom(String source, int start, int room) {
    int n = source.length(), i = start, sp = 0;
    int[] open = this.open;
    int last = AFTER_OPERATOR, from = 0, to = 0, digits = -1;
    boolean dot = false, afterDot = false;
    while (true) {
      if (i >= n) return i;
      char c = source.charAt(i);
      if (c >= 128) return i;
      switch (CLASS[c]) {
        case SPACE -> {
          i++;
          continue;
        }
        case WORD -> {
          from = i++;
          while (i < n && wordPart(source.charAt(i))) i++;
          to = i;
          last = AFTER_NAME;
          afterDot = dot;
        }
        case DIGIT -> {
          i++;
          while (i < n && wordPart(source.charAt(i))) i++;
          last = AFTER_NUMBER;
          digits = i;
        }
        case OPERATOR -> {
          i++;
          last = AFTER_OPERATOR;
        }
        case DOT -> {
          // A dot right after digits is part of the number, as in 1.5 or 1./2.
          if (last == AFTER_NUMBER && i == digits) {
            i++;
            continue;
          }
          last = AFTER_OPERATOR;
          if (source.startsWith("..", i + 1)) i += 3;
          else {
            i++;
            dot = true;
            continue;
          }
        }
        case SIGN -> {
          char next = i + 1 < n ? source.charAt(i + 1) : 0;
          if (c == '-' && next == '-' && i + 2 < n && source.charAt(i + 2) == '>') return i;
          // A postfix update is the usual case of ++ or --.
          if (next == c) {
            i += 2;
            last = AFTER_VALUE;
          } else {
            i++;
            last = AFTER_OPERATOR;
          }
        }
        case QUESTION -> {
          last = AFTER_OPERATOR;
          if (source.startsWith(".", i + 1) && !(i + 2 < n && Lexer.digit(source.charAt(i + 2)))) {
            i += 2;
            dot = true;
            continue;
          }
          i++;
        }
        case LESS -> {
          if (source.startsWith("<!--", i)) return i;
          i++;
          last = AFTER_OPERATOR;
        }
        case QUOTE -> {
          int k = i + 1;
          while (true) {
            if (k >= n) return i;
            char d = source.charAt(k++);
            if (d == c) break;
            if (d == '\\') {
              if (k >= n) return i;
              if (source.charAt(k++) == '\r' && k < n && source.charAt(k) == '\n') k++;
            } else if (d == '\n' || d == '\r') return i;
          }
          i = k;
          last = AFTER_VALUE;
        }
        case SLASH -> {
          char next = i + 1 < n ? source.charAt(i + 1) : 0;
          if (next == '/') {
            i += 2;
            while (i < n && !Lexer.terminator(source.charAt(i))) i++;
            continue;
          }
          if (next == '*') {
            int close = source.indexOf("*/", i + 2);
            if (close < 0) return i;
            i = close + 2;
            continue;
          }
          if (last == AFTER_OPERATOR
              || last == AFTER_NAME && !afterDot && regexAfter(source, from, to)) {
            int k = i + 1;
            boolean bracket = false;
            while (true) {
              if (k >= n) return i;
              char d = source.charAt(k++);
              if (d == '\\') {
                if (k >= n || Lexer.terminator(source.charAt(k))) return i;
                k++;
              } else if (Lexer.terminator(d)) return i;
              else if (d == '[') bracket = true;
              else if (d == ']') bracket = false;
              else if (d == '/' && !bracket) break;
            }
            // A flag with an escape or a non-ASCII letter stops the scan at the next character.
            while (k < n && wordPart(source.charAt(k))) k++;
            i = k;
            last = AFTER_VALUE;
          } else {
            i++;
            last = AFTER_OPERATOR;
          }
        }
        case OPEN -> {
          if (sp > 0) {
            long known = get(i);
            if (known >= 0) {
              int below = nesting(known) + 1;
              if (sp / 2 - 1 + below > room) return i;
              if (open[sp - 1] < below) open[sp - 1] = below;
              i = end(known);
              last = AFTER_VALUE;
              dot = false;
              continue;
            }
          }
          if (sp / 2 > room) return i;
          if (sp == open.length) open = this.open = Arrays.copyOf(open, sp * 2);
          open[sp++] = i++;
          open[sp++] = 0;
          last = AFTER_OPERATOR;
        }
        case CLOSE -> {
          int at = open[sp - 2], below = open[sp - 1];
          char o = source.charAt(at);
          if (c != (o == '(' ? ')' : o == '[' ? ']' : '}')) return i;
          sp -= 2;
          i++;
          // A small group costs less to scan again than to keep.
          if (sp == 0 || i - at >= TierPolicy.KEPT_GROUP) put(at, i, below);
          if (sp == 0) return -1;
          if (open[sp - 1] < below + 1) open[sp - 1] = below + 1;
          last = AFTER_VALUE;
        }
        default -> {
          return i;
        }
      }
      dot = false;
    }
  }
}
