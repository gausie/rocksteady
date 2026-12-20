package ie.gaus.rocksteady.internal.builtins;

import static ie.gaus.rocksteady.internal.runtime.Values.arg;
import static ie.gaus.rocksteady.internal.runtime.Values.number;
import static ie.gaus.rocksteady.internal.runtime.Values.string;

import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.runtime.Functions.Builtin;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import java.math.*;
import java.util.*;
import java.util.regex.*;

public final class GlobalFunctions {
  private static final Pattern FLOAT =
      Pattern.compile(
          "[+-]?(?:Infinity|(?:[0-9]++(?:[.][0-9]*+)?|[.][0-9]++)(?:[Ee][+-]?[0-9]++)?)");

  static void numbers(RuntimeRealm r, JsObject num) {
    r.method(
        num,
        "parseFloat",
        1,
        (self, args) -> {
          String s = JsString.trim(string(arg(args, 0)), true, false);
          Matcher m = FLOAT.matcher(s);
          return m.lookingAt() ? Double.parseDouble(m.group()) : Double.NaN;
        });
    r.method(
        num,
        "parseInt",
        2,
        (self, args) -> {
          String s = JsString.trim(string(arg(args, 0)), true, false);
          int radix = RuntimeRealm.int32(number(arg(args, 1)));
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

  public static void install(RuntimeRealm r) {
    for (String name :
        List.of(
            "escape",
            "unescape",
            "encodeURI",
            "decodeURI",
            "encodeURIComponent",
            "decodeURIComponent"))
      r.install(name, new Builtin(r, name, 1, (s, a) -> UriCodec.uri(r, name, string(arg(a, 0)))));
  }
}
