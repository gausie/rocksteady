package ie.gaus.rocksteady.internal.builtins;

import ie.gaus.rocksteady.internal.runtime.GuestException;
import ie.gaus.rocksteady.internal.runtime.Limits;
import java.util.*;

/** One JSON grammar for guest objects and host data. The caller chooses storage and limits. */
abstract class JsonReader<C> {
  static GuestException syntax() {
    return new GuestException("SyntaxError", "Invalid JSON");
  }

  static GuestException limit() {
    return new GuestException("RangeError", "JSON size or depth limit");
  }

  final String text;
  int pos;

  JsonReader(String text) {
    this.text = text;
  }

  abstract void step();

  abstract C container(boolean array);

  abstract void put(C parent, String key, Object value);

  void record(C parent, String key, Object value, int start) {}

  final void ws() {
    while (pos < text.length() && " \r\n\t".indexOf(text.charAt(pos)) >= 0) pos++;
  }

  private boolean take(char c) {
    if (pos >= text.length() || text.charAt(pos) != c) return false;
    pos++;
    return true;
  }

  private String quoted() {
    if (!take('"')) throw syntax();
    // Most strings have no escapes and can be cut straight from the text.
    for (int end = pos; end < text.length(); end++) {
      char c = text.charAt(end);
      if (c == '"') {
        String plain = text.substring(pos, end);
        pos = end + 1;
        return plain;
      }
      if (c < 32 || c == 92) break;
    }
    StringBuilder b = new StringBuilder();
    while (pos < text.length()) {
      char c = text.charAt(pos++);
      if (c == '"') return b.toString();
      if (c < 32) throw syntax();
      if (c != 92) b.append(c);
      else {
        if (pos == text.length()) throw syntax();
        char escape = text.charAt(pos++);
        switch (escape) {
          case '"', 92, '/' -> b.append(escape);
          case 'b' -> b.append((char) 8);
          case 't' -> b.append((char) 9);
          case 'r' -> b.append((char) 13);
          case 'n' -> b.append((char) 10);
          case 'f' -> b.append((char) 12);
          case 'u' -> {
            int v = 0;
            for (int i = 0; i < 4; i++) {
              if (pos == text.length() || !HexFormat.isHexDigit(text.charAt(pos))) throw syntax();
              v = v * 16 + Character.digit(text.charAt(pos++), 16);
            }
            b.append((char) v);
          }
          default -> throw syntax();
        }
      }
    }
    throw syntax();
  }

  private int digits() {
    int from = pos;
    while (pos < text.length() && text.charAt(pos) >= '0' && text.charAt(pos) <= '9') pos++;
    return pos - from;
  }

  // -?(0|[1-9][0-9]*)(.[0-9]+)?([Ee][+-]?[0-9]+)?
  private Double number() {
    int start = pos;
    boolean negative = take('-');
    int whole = pos;
    int count = digits();
    if (count == 0 || count > 1 && text.charAt(whole) == '0') throw syntax();
    boolean integer = true;
    if (take('.')) {
      integer = false;
      if (digits() == 0) throw syntax();
    }
    if (pos < text.length() && (text.charAt(pos) == 'e' || text.charAt(pos) == 'E')) {
      integer = false;
      pos++;
      if (!take('+')) take('-');
      if (digits() == 0) throw syntax();
    }
    if (integer && count <= 15) {
      long value = 0;
      for (int i = whole; i < pos; i++) value = value * 10 + text.charAt(i) - '0';
      return negative ? -(double) value : (double) value;
    }
    return Double.parseDouble(text.substring(start, pos));
  }

  final Object parseValue(int depth, C holder, String key, boolean save) {
    step();
    if (depth > Limits.JSON_DEPTH) throw limit();
    ws();
    if (pos == text.length()) throw syntax();
    int start = pos;
    Object result;
    char ch = text.charAt(pos);
    if (ch == '{' || ch == '[') {
      pos++;
      boolean array = ch == '[';
      char close = array ? ']' : '}';
      C obj = container(array);
      ws();
      int index = 0;
      if (!take(close)) {
        do {
          ws();
          String k = array ? Integer.toString(index++) : quoted();
          if (!array) {
            ws();
            if (!take(':')) throw syntax();
          }
          put(obj, k, parseValue(depth + 1, obj, k, save));
          ws();
          if (take(close)) break;
          if (!take(',')) throw syntax();
        } while (true);
      }
      result = obj;
    } else if (ch == '"') result = quoted();
    else if (text.startsWith("true", pos)) {
      pos += 4;
      result = true;
    } else if (text.startsWith("false", pos)) {
      pos += 5;
      result = false;
    } else if (text.startsWith("null", pos)) {
      pos += 4;
      result = null;
    } else result = number();
    if (save) record(holder, key, result, start);
    return result;
  }
}
