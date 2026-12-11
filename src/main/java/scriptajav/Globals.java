package scriptajav;

import static scriptajav.Engine.*;

import java.math.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.*;
import scriptajav.Engine.Error;

final class Globals {
  private static final Pattern FLOAT =
      Pattern.compile(
          "[+-]?(?:Infinity|(?:[0-9]++(?:[.][0-9]*+)?|[.][0-9]++)(?:[Ee][+-]?[0-9]++)?)");

  static String precision(double n, Object precision) {
    if (precision == UNDEFINED) return display(n);
    int p = integer(precision);
    if (!Double.isFinite(n)) return display(n);
    if (p < 1 || p > 100) throw new Error("RangeError", "Invalid precision");
    BigDecimal rounded =
        new BigDecimal(Math.abs(n)).round(new MathContext(p, RoundingMode.HALF_UP));
    int exponent = rounded.signum() == 0 ? 0 : rounded.precision() - rounded.scale() - 1;
    if (exponent < -6 || exponent >= p) return formatDecimal(n, (double) (p - 1), true);
    return (n < 0 ? "-" : "") + rounded.setScale(p - 1 - exponent).toPlainString();
  }

  static String formatDecimal(double n, Object fraction, boolean exponential) {
    int digits = fraction == UNDEFINED ? 0 : integer(fraction);
    if (exponential && !Double.isFinite(n)) return display(n);
    if (digits < 0 || digits > 100) throw new Error("RangeError", "Invalid fraction digits");
    if (!exponential && (!Double.isFinite(n) || Math.abs(n) >= 1e21)) return display(n);
    String sign = n < 0 ? "-" : "";
    BigDecimal exact = new BigDecimal(Math.abs(n));
    if (!exponential) return sign + exact.setScale(digits, RoundingMode.HALF_UP).toPlainString();
    BigDecimal rounded =
        fraction == UNDEFINED
            ? new BigDecimal(display(Math.abs(n))).stripTrailingZeros()
            : exact.round(new MathContext(digits + 1, RoundingMode.HALF_UP));
    int exponent = rounded.signum() == 0 ? 0 : rounded.precision() - rounded.scale() - 1;
    BigDecimal coefficient = rounded.movePointLeft(exponent);
    if (fraction != UNDEFINED) coefficient = coefficient.setScale(digits);
    return sign + coefficient.toPlainString() + "e" + (exponent < 0 ? "" : "+") + exponent;
  }

  static void numbers(Realm r, Obj num) {
    r.method(
        num,
        "parseFloat",
        1,
        (self, args) -> {
          String s = StringMethods.trim(string(arg(args, 0)), true, false);
          Matcher m = FLOAT.matcher(s);
          return m.lookingAt() ? Double.parseDouble(m.group()) : Double.NaN;
        });
    r.method(
        num,
        "parseInt",
        2,
        (self, args) -> {
          String s = StringMethods.trim(string(arg(args, 0)), true, false);
          int radix = Realm.int32(number(arg(args, 1)));
          if (radix != 0 && (radix < 2 || radix > 36)) return Double.NaN;
          boolean negative = s.startsWith("-");
          int start = negative || s.startsWith("+") ? 1 : 0;
          if ((radix == 0 || radix == 16) && s.regionMatches(true, start, "0x", 0, 2)) {
            radix = 16;
            start += 2;
          }
          if (radix == 0) radix = 10;
          int i = start;
          while (i < s.length() && s.charAt(i) < 128 && Character.digit(s.charAt(i), radix) >= 0) {
            r.tick();
            i++;
          }
          if (i == start) return Double.NaN;
          while (start < i - 1 && s.charAt(start) == '0') start++;
          double n =
              i - start > 1100
                  ? Double.POSITIVE_INFINITY
                  : new BigInteger(s.substring(start, i), radix).doubleValue();
          return negative ? -n : n;
        });
    r.install("parseFloat", num.get("parseFloat"));
    r.install("parseInt", num.get("parseInt"));
  }

  private static final String RESERVED = ";/?:@&=+$,#";
  private static final String HEX = "0123456789ABCDEF";

  private static Error malformed() {
    return new Error("URIError", "Malformed URI");
  }

  private static void hex(StringBuilder out, int value, int digits) {
    for (int j = digits - 1; j >= 0; j--) out.append(HEX.charAt((value >> 4 * j) & 15));
  }

  private static int read(String text, int i, int n) {
    if (i + n > text.length()) return -1;
    int value = 0;
    for (int j = 0; j < n; j++) {
      char c = text.charAt(i + j);
      int d = Character.digit(c, 16);
      if (d < 0 || c > 127) return -1;
      value = value * 16 + d;
    }
    return value;
  }

  private static int octet(String s, int i) {
    if (i >= s.length() || s.charAt(i) != '%') throw malformed();
    int b = read(s, i + 1, 2);
    if (b < 0) throw malformed();
    return b;
  }

  static String uri(Realm r, String op, String text) {
    boolean escape = op.equals("escape"),
        unescape = op.equals("unescape"),
        component = op.endsWith("Component");
    boolean decode = op.startsWith("decode");
    StringBuilder out = new StringBuilder();
    for (int i = 0; i < text.length(); i++) {
      if ((i & 255) == 0) r.tick();
      if (out.length() > 16777216) throw new Error("RangeError", "URI length limit");
      char c = text.charAt(i);
      if (unescape) {
        if (c == '%') {
          boolean u = text.startsWith("u", i + 1);
          int n = read(text, i + (u ? 2 : 1), u ? 4 : 2);
          if (n >= 0) {
            out.append((char) n);
            i += u ? 5 : 2;
            continue;
          }
        }
        out.append(c);
      } else if (decode) {
        if (c != '%') {
          out.append(c);
          continue;
        }
        int first = octet(text, i);
        if (first < 128) {
          if (!component && RESERVED.indexOf(first) >= 0) out.append(text, i, i + 3);
          else out.append((char) first);
          i += 2;
          continue;
        }
        if (first < 194 || first > 244) throw malformed();
        int count = first < 224 ? 2 : first < 240 ? 3 : 4, cp = first & (127 >> count);
        for (int j = 1; j < count; j++) {
          int b = octet(text, i + j * 3);
          if ((b & 192) != 128) throw malformed();
          cp = cp * 64 + (b & 63);
        }
        if (cp < (count == 2 ? 128 : count == 3 ? 2048 : 65536)
            || cp > 0x10ffff
            || cp >= 0xd800 && cp <= 0xdfff) throw malformed();
        out.appendCodePoint(cp);
        i += count * 3 - 1;
      } else if (c < 128 && Character.isLetterOrDigit(c)
          || (escape ? "@*_+-./" : "-_.!~*'()").indexOf(c) >= 0
          || !escape && !component && RESERVED.indexOf(c) >= 0) out.append(c);
      else if (escape) {
        out.append(c < 256 ? "%" : "%u");
        hex(out, c, c < 256 ? 2 : 4);
      } else {
        int cp = text.codePointAt(i);
        if (cp >= 0xd800 && cp <= 0xdfff) throw malformed();
        if (cp < 128) {
          out.append('%');
          hex(out, cp, 2);
          continue;
        }
        if (cp > 65535) i++;
        for (byte b : Character.toString(cp).getBytes(StandardCharsets.UTF_8)) {
          out.append('%');
          hex(out, b, 2);
        }
      }
    }
    return out.toString();
  }

  static void install(Realm r) {
    for (String name :
        List.of(
            "escape",
            "unescape",
            "encodeURI",
            "decodeURI",
            "encodeURIComponent",
            "decodeURIComponent"))
      r.install(name, new Builtin(r, name, 1, (s, a) -> uri(r, name, string(arg(a, 0)))));
  }
}
