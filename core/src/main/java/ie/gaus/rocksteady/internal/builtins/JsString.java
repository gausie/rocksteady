package ie.gaus.rocksteady.internal.builtins;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.runtime.Values.arg;
import static ie.gaus.rocksteady.internal.runtime.Values.integer;
import static ie.gaus.rocksteady.internal.runtime.Values.number;
import static ie.gaus.rocksteady.internal.runtime.Values.relative;
import static ie.gaus.rocksteady.internal.runtime.Values.string;
import static ie.gaus.rocksteady.internal.runtime.Values.typeOf;

import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.objects.PropertyAttributes;
import ie.gaus.rocksteady.internal.regexp.RegExp;
import ie.gaus.rocksteady.internal.runtime.Cursor;
import ie.gaus.rocksteady.internal.runtime.Functions.Builtin;
import ie.gaus.rocksteady.internal.runtime.GuestException;
import ie.gaus.rocksteady.internal.runtime.Limits;
import ie.gaus.rocksteady.internal.runtime.OptionalLibraries;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import ie.gaus.rocksteady.internal.unicode.UnicodeProperties;
import java.text.Normalizer;
import java.util.*;

public final class JsString {
  // Unicode 17 pairs added after Java 25's Unicode data (casefold17.tsv).
  private static String supplement(String text, boolean upper) {
    if (text.indexOf('\ua7ce') < 0
        && text.indexOf('\ua7cf') < 0
        && text.indexOf('\ua7d2') < 0
        && text.indexOf('\ua7d3') < 0
        && text.indexOf('\ua7d4') < 0
        && text.indexOf('\ua7d5') < 0
        && text.indexOf('\ud81b') < 0) return text;
    StringBuilder result = new StringBuilder(text.length());
    for (int i = 0; i < text.length(); ) {
      int cp = text.codePointAt(i);
      i += Character.charCount(cp);
      if (cp >= 0x16ea0 && cp <= 0x16eb8 && !upper) cp += 27;
      else if (cp >= 0x16ebb && cp <= 0x16ed3 && upper) cp -= 27;
      else if ((cp & ~1) == 0xa7ce || (cp & ~1) == 0xa7d2 || (cp & ~1) == 0xa7d4)
        cp = upper ? cp & ~1 : cp | 1;
      result.appendCodePoint(cp);
    }
    return result.toString();
  }

  static String upper(String text, Locale locale) {
    return supplement(text.toUpperCase(locale), true);
  }

  // Unicode Final_Sigma ignores Case_Ignorable characters, including astral marks.
  static String lower(String text, Locale locale) {
    text = supplement(text, false);
    int sigma = text.indexOf('Σ');
    if (sigma < 0) return text.toLowerCase(locale);
    BitSet ignored = UnicodeProperties.lookup("Case_Ignorable").characters();
    BitSet cased = UnicodeProperties.lookup("Cased").characters();
    StringBuilder mapped = new StringBuilder(text);
    for (; sigma >= 0; sigma = text.indexOf('Σ', sigma + 1)) {
      boolean before = false, after = false;
      for (int i = sigma; i > 0; ) {
        int cp = text.codePointBefore(i);
        if (!ignored.get(cp)) {
          before = cased.get(cp);
          break;
        }
        i -= Character.charCount(cp);
      }
      for (int i = sigma + 1; i < text.length(); ) {
        int cp = text.codePointAt(i);
        if (!ignored.get(cp)) {
          after = cased.get(cp);
          break;
        }
        i += Character.charCount(cp);
      }
      mapped.setCharAt(sigma, before && !after ? 'ς' : 'σ');
    }
    return mapped.toString().toLowerCase(locale);
  }

  // Even without Intl, canonically equivalent strings must compare equal.
  private static int compareCanonical(String left, String right) {
    if (left.equals(right)) return 0;
    if (asciiOnly(left) && asciiOnly(right)) return left.compareTo(right);
    return Normalizer.normalize(left, Normalizer.Form.NFC)
        .compareTo(Normalizer.normalize(right, Normalizer.Form.NFC));
  }

  private static boolean asciiOnly(String value) {
    for (int i = 0; i < value.length(); i++) if (value.charAt(i) >= 128) return false;
    return true;
  }

  // Lithuanian uppercasing removes dot above after a soft-dotted starter.
  private static String withoutLithuanianDots(String s) {
    BitSet soft = UnicodeProperties.lookup("Soft_Dotted").characters();
    StringBuilder out = new StringBuilder();
    boolean afterSoft = false;
    for (int i = 0; i < s.length(); ) {
      int cp = s.codePointAt(i);
      i += Character.charCount(cp);
      if (cp != 0x307 || !afterSoft) out.appendCodePoint(cp);
      if (soft.get(cp)) afterSoft = true;
      else if (afterSoft) {
        String mark = Character.toString(cp);
        // Canonical ordering distinguishes intervening marks with class
        // other than 0 or 230 from starters and other above accents.
        afterSoft =
            !Normalizer.isNormalized("\u0307" + mark, Normalizer.Form.NFD)
                || !Normalizer.isNormalized(mark + "\u0307", Normalizer.Form.NFD);
      }
    }
    return out.toString();
  }

  private static GuestException range() {
    return new GuestException("RangeError", "Invalid string length");
  }

  private static boolean space(char c) {
    return c >= '\t' && c <= '\r'
        || c == '\ufeff'
        || c == '\u2028'
        || c == '\u2029'
        || Character.getType(c) == Character.SPACE_SEPARATOR;
  }

  // The part of substr after the conversion of the arguments, which a call site also runs with
  // the numbers unboxed.
  public static String substr(String s, double first, double second) {
    int start = relative(first, s.length());
    return s.substring(start, start + Math.clamp(integer(second), 0, s.length() - start));
  }

  public static String trim(String s, boolean left, boolean right) {
    int start = 0, end = s.length();
    if (left) while (start < end && space(s.charAt(start))) start++;
    if (right) while (end > start && space(s.charAt(end - 1))) end--;
    return s.substring(start, end);
  }

  static void install(RuntimeRealm r, Builtin ctor) {
    JsObject p = r.stringPrototype;
    for (String name :
        List.of(
            "anchor",
            "big",
            "blink",
            "bold",
            "fixed",
            "fontcolor",
            "fontsize",
            "italics",
            "link",
            "small",
            "strike",
            "sub",
            "sup")) {
      String tag =
          switch (name) {
            case "anchor", "link" -> "a";
            case "bold" -> "b";
            case "italics" -> "i";
            case "fixed" -> "tt";
            case "fontcolor", "fontsize" -> "font";
            default -> name;
          };
      String attribute =
          switch (name) {
            case "anchor" -> "name";
            case "link" -> "href";
            case "fontcolor" -> "color";
            case "fontsize" -> "size";
            default -> null;
          };
      r.method(
          p,
          name,
          attribute == null ? 0 : 1,
          (self, args) -> {
            if (self == null || self == UNDEFINED)
              throw new GuestException("TypeError", "Missing string receiver");
            String text = string(self);
            String attr =
                attribute == null
                    ? ""
                    : " " + attribute + "=\"" + string(arg(args, 0)).replace("\"", "&quot;") + "\"";
            if ((long) text.length() + attr.length() + 2 * tag.length() + 5 > Limits.MAX_STRING)
              throw range();
            return "<" + tag + attr + ">" + text + "</" + tag + ">";
          });
    }
    for (String name :
        List.of(
            "localeCompare",
            "trim",
            "trimStart",
            "trimEnd",
            "concat",
            "lastIndexOf",
            "repeat",
            "split",
            "replace",
            "replaceAll",
            "substr",
            "normalize",
            "isWellFormed",
            "toWellFormed",
            "toLocaleLowerCase",
            "toLocaleUpperCase")) {
      int length =
          switch (name) {
            case "split", "replace", "replaceAll", "substr" -> 2;
            case "localeCompare", "concat", "lastIndexOf", "repeat" -> 1;
            default -> 0;
          };
      r.method(
          p,
          name,
          length,
          (self, args) -> {
            if (self == null || self == UNDEFINED)
              throw new GuestException("TypeError", "Missing string receiver");
            Object first = arg(args, 0), second = arg(args, 1);
            if (name.equals("replaceAll") && RegExp.isRegExp(r, first)) {
              Object flags = r.read((JsObject) first, "flags");
              if (flags == UNDEFINED || flags == null || !string(flags).contains("g"))
                throw new GuestException("TypeError", "Expected global RegExp");
            }
            if (first instanceof JsObject obj
                && (name.equals("split") || name.startsWith("replace"))) {
              Object fn = r.read(obj, name.equals("split") ? r.splitKey : r.replaceKey);
              if (fn != null && fn != UNDEFINED) return r.invokeCallback(fn, first, self, second);
            }
            String s = self == p ? "" : string(self);
            int n = s.length();
            return switch (name) {
              case "localeCompare" ->
                  OptionalLibraries.INTL != null
                      ? r.international().compare(s, string(first), args)
                      : (double) compareCanonical(s, string(first));
              case "trim", "trimStart", "trimEnd" ->
                  trim(s, !name.equals("trimEnd"), !name.equals("trimStart"));
              case "concat" -> {
                StringBuilder b = new StringBuilder(s);
                for (Object v : args) {
                  b.append(string(v));
                  if (b.length() > Limits.MAX_STRING) throw range();
                }
                yield b.toString();
              }
              case "repeat" -> {
                double d = number(first);
                if (d <= -1 || Double.isInfinite(d) || n * (long) (int) d > Limits.MAX_STRING)
                  throw range();
                yield n == 0 ? "" : s.repeat((int) d);
              }
              case "lastIndexOf" -> {
                String needle = string(first);
                double pos = number(second);
                yield (double)
                    s.lastIndexOf(needle, Double.isNaN(pos) ? n : Math.clamp((int) pos, 0, n));
              }
              case "substr" -> substr(s, number(first), second == UNDEFINED ? n : number(second));
              case "split" -> split(r, s, first, second);
              case "replace", "replaceAll" ->
                  replace(r, s, string(first), second, name.equals("replaceAll"));
              case "normalize" -> {
                String form = first == UNDEFINED ? "NFC" : string(first);
                try {
                  yield Normalizer.normalize(s, Normalizer.Form.valueOf(form));
                } catch (IllegalArgumentException e) {
                  throw new GuestException("RangeError", "Invalid normalization form");
                }
              }
              case "toLocaleLowerCase", "toLocaleUpperCase" -> {
                if (OptionalLibraries.INTL == null)
                  yield name.equals("toLocaleLowerCase")
                      ? lower(s, Locale.ROOT)
                      : upper(s, Locale.ROOT);
                List<String> tags = r.international().tags(first);
                Locale locale =
                    tags.isEmpty() ? Locale.getDefault() : Locale.forLanguageTag(tags.getFirst());
                if (locale.getLanguage().equals("lt")
                    && name.equals("toLocaleUpperCase")
                    && s.indexOf(0x307) >= 0)
                  yield withoutLithuanianDots(s).toUpperCase(Locale.ROOT);
                yield name.equals("toLocaleLowerCase") ? lower(s, locale) : upper(s, locale);
              }
              default -> {
                StringBuilder b = null;
                for (int i = 0; i < n; i++) {
                  char c = s.charAt(i);
                  if (!Character.isSurrogate(c)) continue;
                  if (Character.isSupplementaryCodePoint(s.codePointAt(i))) {
                    i++;
                    continue;
                  }
                  if (name.equals("isWellFormed")) yield false;
                  if (b == null) b = new StringBuilder(s);
                  b.setCharAt(i, '\ufffd');
                }
                yield name.equals("isWellFormed") ? true : b == null ? s : b.toString();
              }
            };
          });
    }
    for (String side : List.of("Left", "Right")) {
      p.properties.put("trim" + side, p.get(side.equals("Left") ? "trimStart" : "trimEnd"));
      p.setAttributes("trim" + side, PropertyAttributes.METHOD);
    }
    r.method(
        ctor,
        "raw",
        1,
        (s, a) -> {
          JsObject raw = r.box(r.read(r.box(arg(a, 0)), "raw"));
          long n = r.lengthOf(raw);
          StringBuilder b = new StringBuilder();
          for (int i = 0; i < n; i++) {
            r.tick();
            if (i > 0 && i < a.length) b.append(string(a[i]));
            b.append(string(r.read(raw, Integer.toString(i))));
            if (b.length() > Limits.MAX_STRING) throw range();
          }
          return b.toString();
        });
    p.properties.put(
        r.iteratorKey,
        new Builtin(
            r,
            "[Symbol.iterator]",
            0,
            (s, a) -> {
              if (s == null || s == UNDEFINED)
                throw new GuestException("TypeError", "Missing string receiver");
              var cursor = new Cursor(r, string(s), false);
              return IntrinsicIterators.textIterator(
                  r, false, () -> r.iteration(cursor.step(false), cursor.done));
            }));
    p.setAttributes(r.iteratorKey, PropertyAttributes.METHOD);
  }

  private static JsObject split(RuntimeRealm r, String s, Object delimiter, Object limit) {
    long max =
        limit == UNDEFINED
            ? 4294967295L
            : Integer.toUnsignedLong(RuntimeRealm.int32(number(limit)));
    String sep = string(delimiter);
    JsObject out = r.array(0);
    if (max == 0) return out;
    if (delimiter == UNDEFINED) {
      out.write("0", s);
      return out;
    }
    int i = 0, start = 0;
    while (i < max) {
      r.tick();
      if (sep.isEmpty()) {
        if (i >= s.length()) break;
        r.createIndex(out, i, s.substring(i, i + 1));
        i++;
        continue;
      }
      int end = s.indexOf(sep, start);
      r.createIndex(out, i++, end < 0 ? s.substring(start) : s.substring(start, end));
      if (end < 0) break;
      start = end + sep.length();
    }
    return out;
  }

  private static String replace(
      RuntimeRealm r, String s, String needle, Object replacement, boolean all) {
    String text = typeOf(replacement).equals("function") ? null : string(replacement);
    int start = 0, search = 0;
    StringBuilder b = new StringBuilder();
    while (search <= s.length()) {
      r.tick();
      int i = s.indexOf(needle, search);
      if (i < 0) break;
      b.append(s, start, i);
      start = i + needle.length();
      if (text == null)
        b.append(string(r.invokeCallback(replacement, UNDEFINED, needle, (double) i, s)));
      else
        for (int j = 0; j < text.length(); j++) {
          if (b.length() > Limits.MAX_STRING) throw range();
          char c = text.charAt(j);
          if (c != '$' || j + 1 == text.length()) {
            b.append(c);
            continue;
          }
          switch (text.charAt(++j)) {
            case '$' -> b.append('$');
            case '&' -> b.append(needle);
            case 96 -> b.append(s, 0, i);
            case 39 -> b.append(s, start, s.length());
            default -> {
              j--;
              b.append('$');
            }
          }
        }
      if (b.length() > Limits.MAX_STRING) throw range();
      if (!all) break;
      search = i + Math.max(1, needle.length());
    }
    return b.append(s, start, s.length()).toString();
  }
}
