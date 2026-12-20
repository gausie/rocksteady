package ie.gaus.rocksteady.internal.regexp;

import static ie.gaus.rocksteady.internal.regexp.RegExp.syntax;

import ie.gaus.rocksteady.internal.unicode.UnicodeProperties;
import java.util.*;

final class RegExpCompiler {
  // Legacy ignoreCase folds one UTF-16 unit and never maps non-ASCII to ASCII.
  private static final class LegacyCase {
    static final Map<Character, StringBuilder> variants = new HashMap<>();

    static {
      for (int n = 128; n <= Character.MAX_VALUE; n++) {
        char c = (char) n, upper = Character.toUpperCase(c);
        if (upper >= 128 && upper != c && String.valueOf(c).toUpperCase(Locale.ROOT).length() == 1)
          variants.computeIfAbsent(upper, k -> new StringBuilder().append(upper)).append(c);
      }
    }
  }

  // Java capture names have a smaller alphabet than ECMAScript identifiers.
  private static boolean folded(StringBuilder out, int cp, boolean unicode) {
    if (unicode) {
      String values = UnicodeSets.equivalents(cp);
      if (values == null) return false;
      out.append('[').append(values).append(']');
      return true;
    }
    var variants = LegacyCase.variants.get(Character.toUpperCase((char) cp));
    if (variants == null || variants.indexOf(String.valueOf((char) cp)) < 0) return false;
    out.append('[').append(variants).append(']');
    return true;
  }

  static String translate(RegExp regexp, String source, boolean unicode, boolean ignoreCase) {
    StringBuilder out = new StringBuilder();
    Map<String, List<String>> aliases = !source.contains("(?<") ? Map.of() : new HashMap<>();
    int captures = -1, literalDash = -1, opened = 0;
    boolean cls = false;
    int modes = (regexp.flag('m') ? 1 : 0) | (regexp.flag('s') ? 2 : 0) | (ignoreCase ? 4 : 0);
    ArrayDeque<Integer> scopes = null;
    for (int i = 0; i < source.length(); i++) {
      char c = source.charAt(i);
      if (!cls) {
        if (c == '(') {
          if (scopes == null) scopes = new ArrayDeque<>();
          scopes.push(modes);
          if (source.startsWith("(?", i)) {
            boolean adding = true;
            for (int j = i + 2; j < source.length(); j++) {
              char flag = source.charAt(j);
              if (flag == '-') {
                adding = false;
                continue;
              }
              int bit =
                  switch (flag) {
                    case 'm' -> 1;
                    case 's' -> 2;
                    case 'i' -> 4;
                    default -> 0;
                  };
              if (bit == 0) break;
              modes = adding ? modes | bit : modes & ~bit;
            }
          }
        } else if (c == ')' && scopes != null && !scopes.isEmpty()) modes = scopes.pop();
        else if (c == '.') {
          out.append((modes & 2) != 0 ? "(?s:.)" : "[^\\r\\n\\x{2028}\\x{2029}]");
          continue;
        } else if (c == '$') {
          out.append((modes & 1) != 0 ? "(?=\\z|[\\r\\n\\x{2028}\\x{2029}])" : "\\z");
          continue;
        } else if (c == '^') {
          out.append((modes & 1) != 0 ? "(?:\\A|(?<=[\\r\\n\\x{2028}\\x{2029}]))" : "\\A");
          continue;
        }
        ignoreCase = (modes & 4) != 0;
      }
      if (!cls
          && c == '('
          && (!source.startsWith("(?", i)
              || source.startsWith("(?<", i)
                  && !source.startsWith("(?<=", i)
                  && !source.startsWith("(?<!", i))) opened++;
      if (c == '[' && regexp.flag('v')) {
        i = new UnicodeSets(source, i, ignoreCase).appendClass(out);
        continue;
      }
      if (c == 92 && i + 1 < source.length()) {
        char next = source.charAt(++i);
        int digits = next == 'x' ? 2 : next == 'u' ? 4 : 0;
        if (digits != 0 && i + digits < source.length()) {
          int value = 0;
          for (int j = 1; j <= digits; j++) {
            int h = Character.digit(source.charAt(i + j), 16);
            if (h < 0) {
              value = -1;
              break;
            }
            value = value * 16 + h;
          }
          if (value >= 0 && (!unicode && Character.isSurrogate((char) value))) {
            out.append("\\x{").append(Integer.toHexString(value)).append('}');
            i += digits;
            continue;
          }
          if (value >= 128
              && ignoreCase
              && (!cls || source.charAt(i - 2) != '-' && !source.startsWith("-", i + digits + 1))
              && folded(out, value, unicode)) {
            i += digits;
            continue;
          }
        }
        if (unicode && next == 'c' && i + 1 < source.length()) {
          out.append("\\x{").append(Integer.toHexString(source.charAt(++i) % 32)).append('}');
          continue;
        }
        if (unicode && !cls && next == 'Z') {
          out.append("(?=\\z|(?:\\r\\n?|\\n|[\\x{2028}\\x{2029}])\\z)");
          continue;
        }
        if (unicode && ignoreCase) {
          if (next == 'w' || next == 'W') {
            out.append(next == 'w' ? "[\\wſK]" : "[^\\wſK]");
            continue;
          }
          if (!cls && (next == 'b' || next == 'B')) {
            String boundary = "(?:(?<=[\\wſK])(?![\\wſK])|(?<![\\wſK])(?=[\\wſK]))";
            out.append(next == 'b' ? boundary : "(?!" + boundary + ")");
            continue;
          }
        }
        if (cls
            && unicode
            && "wWdDsS".indexOf(next) >= 0
            && ((i > 2
                    && source.charAt(i - 2) == '-'
                    && source.charAt(i - 3) != '['
                    && source.charAt(i - 3) != '-')
                || (i + 2 < source.length()
                    && source.charAt(i + 1) == '-'
                    && source.charAt(i + 2) != ']'
                    && source.charAt(i + 2) != '-'))) throw syntax();
        if (cls
            && !unicode
            && "sSwWdD".indexOf(next) >= 0
            && i + 1 < source.length()
            && source.charAt(i + 1) == '-') {
          // In legacy classes a set escape cannot be a range endpoint.
          literalDash = i + 1;
        }
        if (next == 's' || next == 'S') {
          out.append(next == 's' ? "[" : "[^")
              .append(
                  "\\x09-\\x0d\\x20\\xa0\\x{1680}\\x{2000}-\\x{200a}\\x{2028}\\x{2029}\\x{202f}\\x{205f}\\x{3000}\\x{feff}]");
          continue;
        }
        if (cls && next == 'b') {
          out.append("\\x08");
          continue;
        }
        if (next >= '0' && next <= '9' && (!unicode || next == '0')) {
          if (!cls && next != '0') {
            if (captures < 0) captures = RegExpSyntax.structure(source, false, false);
            int n = next - '0';
            for (int j = i + 1; j < source.length() && n <= captures; j++) {
              char d = source.charAt(j);
              if (d < '0' || d > '9') break;
              n = n * 10 + d - '0';
            }
            if (n <= captures) {
              // A forward reference succeeds with an empty match.
              if (n > opened) {
                while (i + 1 < source.length()
                    && source.charAt(i + 1) >= '0'
                    && source.charAt(i + 1) <= '9') i++;
                out.append("(?:)");
              } else out.append(c).append(next);
              continue;
            }
          }
          if (next >= '8') {
            out.append(next);
            continue;
          }
          int value = next - '0';
          for (int j = 0; j < 2 && value < 32 && i + 1 < source.length(); j++) {
            char d = source.charAt(i + 1);
            if (d < '0' || d > '7') break;
            value = value * 8 + d - '0';
            i++;
          }
          out.append("\\x{").append(Integer.toHexString(value)).append('}');
          continue;
        }
        if (!unicode) {
          if (next == 'c') {
            char control = i + 1 < source.length() ? source.charAt(i + 1) : 0;
            if (control >= 'A' && control <= 'Z'
                || control >= 'a' && control <= 'z'
                || cls && (control == '_' || control >= '0' && control <= '9')) {
              out.append("\\x{").append(Integer.toHexString(control % 32)).append('}');
              i++;
            } else out.append("\\\\c");
            continue;
          }
          if (next == 'x' || next == 'u') {
            int count = next == 'x' ? 2 : 4;
            boolean valid = i + count < source.length();
            for (int j = 1; valid && j <= count; j++)
              valid = Character.digit(source.charAt(i + j), 16) >= 0;
            if (!valid) {
              out.append(next);
              continue;
            }
          } else if ("dDwWbfnrtv".indexOf(next) < 0
              && !(next == 'B' && !cls)
              && !(next == 'k' && !cls && source.contains("(?<"))
              && Character.isLetter(next)) {
            out.append(next);
            continue;
          }
        }
        if (next == 'v') {
          out.append("\\x0b");
          continue;
        }
        if (!cls && next == 'k' && source.startsWith("<", i + 1)) {
          int end = source.indexOf('>', i + 2);
          if (end >= 0 && source.contains("(?<")) {
            String name = RegExpSyntax.groupName(source, i + 2, end);
            List<String> choices = aliases.get(name);
            if (choices == null) out.append("(?:)");
            else {
              if (choices.size() > 1) out.append("(?:");
              for (int j = 0; j < choices.size(); j++) {
                if (j != 0) out.append('|');
                out.append((char) 92).append("k<").append(choices.get(j)).append('>');
              }
              if (choices.size() > 1) out.append(')');
            }
            i = end;
            continue;
          }
        }
        if (unicode
            && (next == 'p' || next == 'P' || next == 'u')
            && source.startsWith("{", i + 1)) {
          int end = source.indexOf('}', i + 1);
          if (end < 0) throw syntax();
          String value = source.substring(i + 2, end);
          if (next == 'u') out.append((char) 92).append("x{").append(value).append('}');
          else {
            UnicodeProperties prop = UnicodeProperties.lookup(value);
            if (regexp.flag('v') && (prop == null || ignoreCase))
              UnicodeSets.property(value, next == 'P', ignoreCase).appendTo(out);
            else {
              if (prop == null) throw syntax();
              if (ignoreCase && next == 'P') {
                var set = UnicodeSets.property(value, true, false);
                set.fold();
                set.appendTo(out);
              } else prop.appendTo(out, next == 'P');
            }
          }
          i = end;
          continue;
        }
        out.append(c).append(next);
      } else if (!cls
          && source.startsWith("(?<", i)
          && !source.startsWith("(?<=", i)
          && !source.startsWith("(?<!", i)) {
        int end = source.indexOf('>', i + 3);
        String name = RegExpSyntax.groupName(source, i + 3, end);
        String alias = "G" + regexp.groupNames.size();
        aliases.computeIfAbsent(name, key -> new ArrayList<>()).add(alias);
        regexp.groupNames.put(alias, name);
        out.append("(?<").append(alias).append('>');
        i = end;
      } else if (c == '[' && !cls && source.startsWith("[]", i)) {
        out.append("(?!)");
        i++;
      } else if (c == '[' && !cls && source.startsWith("[^]", i)) {
        out.append("(?s:.)");
        i += 2;
      } else {
        if (!unicode
            && !cls
            && c == '{'
            && !RegExpSyntax.COUNT.matcher(source).region(i, source.length()).lookingAt())
          out.append((char) 92);
        if (cls
            && !unicode
            && c == '-'
            && (i == literalDash
                || i + 2 < source.length()
                    && source.charAt(i + 1) == 92
                    && "sSwWdD".indexOf(source.charAt(i + 2)) >= 0)) out.append((char) 92);
        if (c == '[' && cls) out.append((char) 92);
        if (c == '[') cls = true;
        if (c == ']') cls = false;
        if (!unicode && Character.isSurrogate(c)) {
          out.append("\\x{").append(Integer.toHexString(c)).append('}');
          continue;
        }
        if (ignoreCase && c >= 128) {
          int cp = unicode ? source.codePointAt(i) : c;
          int size = Character.charCount(cp);
          if ((!cls || source.charAt(i - 1) != '-' && !source.startsWith("-", i + size))
              && folded(out, cp, unicode)) {
            i += size - 1;
            continue;
          }
        }
        out.append(c);
      }
    }
    return out.toString();
  }
}
