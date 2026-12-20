package ie.gaus.rocksteady.internal.builtins;

import ie.gaus.rocksteady.internal.runtime.GuestException;
import java.util.*;
import java.util.regex.*;

/** One JSON grammar for guest objects and host data. The caller chooses storage and limits. */
abstract class JsonReader<C> {
  static GuestException syntax() {
    return new GuestException("SyntaxError", "Invalid JSON");
  }

  static GuestException limit() {
    return new GuestException("RangeError", "JSON size or depth limit");
  }

  private static final Pattern NUMBER =
      Pattern.compile("-?(?:0|[1-9][0-9]*+)(?:[.][0-9]++)?(?:[Ee][+-]?[0-9]++)?");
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

  final Object parseValue(int depth, C holder, String key, boolean save) {
    step();
    if (depth > 256) throw limit();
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
    } else {
      Matcher m = NUMBER.matcher(text).region(pos, text.length());
      if (!m.lookingAt()) throw syntax();
      pos = m.end();
      result = Double.parseDouble(m.group());
    }
    if (save) record(holder, key, result, start);
    return result;
  }
}
