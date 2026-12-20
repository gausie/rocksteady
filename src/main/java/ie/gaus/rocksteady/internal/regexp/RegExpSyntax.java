package ie.gaus.rocksteady.internal.regexp;

import ie.gaus.rocksteady.internal.compiler.ScriptCompiler;
import ie.gaus.rocksteady.internal.runtime.GuestException;
import ie.gaus.rocksteady.internal.unicode.UnicodeProperties;
import java.util.*;

/**
 * ECMAScript checks that precede lowering to java.util.regex.Pattern. Java accepts several
 * non-standard aliases, inline flags and property names.
 */
final class RegExpSyntax {
  private static final Set<String> CATEGORY =
      words(
          "C Other Cc Control cntrl Cf Format Cn Unassigned Co Private_Use Cs Surrogate L Letter LC"
              + " Cased_Letter Ll Lowercase_Letter Lm Modifier_Letter Lo Other_Letter Lt"
              + " Titlecase_Letter Lu Uppercase_Letter M Mark Combining_Mark Mc Spacing_Mark Me"
              + " Enclosing_Mark Mn Nonspacing_Mark N Number Nd Decimal_Number digit Nl"
              + " Letter_Number No Other_Number P Punctuation punct Pc Connector_Punctuation Pd"
              + " Dash_Punctuation Pe Close_Punctuation Pf Final_Punctuation Pi Initial_Punctuation"
              + " Po Other_Punctuation Ps Open_Punctuation S Symbol Sc Currency_Symbol Sk"
              + " Modifier_Symbol Sm Math_Symbol So Other_Symbol Z Separator Zl Line_Separator Zp"
              + " Paragraph_Separator Zs Space_Separator");
  private static final Set<String> BINARY =
      words(
          "ASCII ASCII_Hex_Digit AHex Alphabetic Alpha Any Assigned Bidi_Control Bidi_C"
              + " Bidi_Mirrored Bidi_M Case_Ignorable CI Cased Changes_When_Casefolded CWCF"
              + " Changes_When_Casemapped CWCM Changes_When_Lowercased CWL"
              + " Changes_When_NFKC_Casefolded CWKCF Changes_When_Titlecased CWT"
              + " Changes_When_Uppercased CWU Dash Default_Ignorable_Code_Point DI Deprecated Dep"
              + " Diacritic Dia Emoji Emoji_Component EComp Emoji_Modifier EMod Emoji_Modifier_Base"
              + " EBase Emoji_Presentation EPres Extended_Pictographic ExtPict Extender Ext"
              + " Grapheme_Base Gr_Base Grapheme_Extend Gr_Ext Hex_Digit Hex IDS_Binary_Operator"
              + " IDSB IDS_Trinary_Operator IDST ID_Continue IDC ID_Start IDS Ideographic Ideo"
              + " Join_Control Join_C Logical_Order_Exception LOE Lowercase Lower Math"
              + " Noncharacter_Code_Point NChar Pattern_Syntax Pat_Syn Pattern_White_Space Pat_WS"
              + " Quotation_Mark QMark Radical Regional_Indicator RI Sentence_Terminal STerm"
              + " Soft_Dotted SD Terminal_Punctuation Term Unified_Ideograph UIdeo Uppercase Upper"
              + " Variation_Selector VS White_Space WSpace space XID_Continue XIDC XID_Start XIDS");
  private static final Set<String> STRINGS =
      words(
          "Basic_Emoji Emoji_Keycap_Sequence RGI_Emoji_Modifier_Sequence RGI_Emoji_Flag_Sequence"
              + " RGI_Emoji_Tag_Sequence RGI_Emoji_ZWJ_Sequence RGI_Emoji");

  private static Set<String> words(String values) {
    return Set.of(values.split(" "));
  }

  private static void reject(String message) {
    throw new GuestException("SyntaxError", message, GuestException.Origin.EARLY);
  }

  static void property(String value, boolean sets, boolean negated) {
    int eq = value.indexOf('=');
    if (eq < 0) {
      if (STRINGS.contains(value)) {
        if (!sets || negated) reject("Invalid string property complement or flag");
      } else if (!CATEGORY.contains(value) && !BINARY.contains(value))
        reject("Unknown Unicode property");
      return;
    }
    String name = value.substring(0, eq), v = value.substring(eq + 1);
    switch (name) {
      case "gc", "General_Category" -> {
        if (!CATEGORY.contains(v)) reject("Invalid Unicode general category");
      }
      case "sc", "scx", "Script", "Script_Extensions" -> {
        if (!v.matches("[A-Z][A-Za-z0-9]*(_[A-Za-z0-9]+)*")) reject("Invalid script spelling");
        if (UnicodeProperties.lookup(value) == null
            && !Set.of("Hrkt", "Katakana_Or_Hiragana").contains(v))
          reject("Unknown Unicode script");
      }
      default -> reject("Unicode property does not accept a value");
    }
  }

  private static int escapeEnd(String s, int i) {
    if (s.startsWith("{", i + 1)) {
      int start = i + 2;
      int value = 0;
      for (int j = start; j < s.length(); j++) {
        if (s.charAt(j) == '}' && j > start) return j;
        int d = Character.digit(s.charAt(j), 16);
        if (d < 0 || s.charAt(j) > 127 || (value = value * 16 + d) > 0x10ffff)
          reject("Invalid Unicode escape");
      }
      reject("Incomplete Unicode escape");
    }
    int end = i + (s.charAt(i) == 'u' ? 4 : 2);
    for (int j = i + 1; j <= end; j++)
      if (j >= s.length() || s.charAt(j) > 127 || Character.digit(s.charAt(j), 16) < 0)
        reject("Invalid hexadecimal escape");
    return end;
  }

  static String groupName(String s, int from, int end) {
    if (end <= from) reject("Incomplete capture name");
    StringBuilder decoded = new StringBuilder();
    for (int i = from; i < end; i++) {
      char c = s.charAt(i);
      if (c != 92) {
        decoded.append(c);
        continue;
      }
      if (++i >= end || s.charAt(i) != 'u') reject("Invalid capture escape");
      int last = escapeEnd(s, i);
      boolean braced = s.charAt(i + 1) == '{';
      if (last >= end) reject("Incomplete capture escape");
      int cp = Integer.parseInt(s, i + (braced ? 2 : 1), last + (braced ? 0 : 1), 16);
      decoded.appendCodePoint(cp);
      i = last;
    }
    for (int j = 0; j < decoded.length(); ) {
      int cp = decoded.codePointAt(j);
      if (!(j == 0 ? ScriptCompiler.idStart(cp) : ScriptCompiler.idPart(cp)))
        reject("Invalid capture name");
      j += Character.charCount(cp);
    }
    return decoded.toString();
  }

  static final java.util.regex.Pattern COUNT =
      java.util.regex.Pattern.compile("[{]([0-9]++)(?:,([0-9]*+))?[}]");

  private static boolean digits(char c) {
    return c >= '0' && c <= '9';
  }

  // A name can be reused on mutually exclusive paths, never twice on a single path.
  private static final class Branch {
    final Set<String> current = new HashSet<>();
    final Set<String> previous = new HashSet<>();

    void add(String name) {
      if (!current.add(name)) reject("Duplicate group name");
    }

    void alternate() {
      previous.addAll(current);
      current.clear();
    }

    void merge(Branch child) {
      child.alternate();
      for (String name : child.previous) add(name);
    }
  }

  // Check the grammar before lowering. A Java Pattern failure by itself is
  // insufficient evidence of a JavaScript early error.
  static int structure(String s, boolean unicode, boolean sets) {
    ArrayDeque<Boolean> assertions = new ArrayDeque<>();
    Set<String> names = new HashSet<>();
    List<Integer> references = new ArrayList<>();
    boolean atom = false;
    int captures = 0, maxReference = 0, cls = 0;
    boolean named = s.contains("(?<");
    ArrayDeque<Branch> branches = named ? new ArrayDeque<>() : null;
    if (named) branches.push(new Branch());
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c == 92) {
        if (++i == s.length()) reject("Unterminated escape");
        char esc = s.charAt(i);
        atom =
            cls > 0
                || esc != 'b' && esc != 'B' && (!unicode || esc != 'A' && esc != 'z' && esc != 'Z');
        if (esc == 'k' && cls == 0) {
          references.add(i);
          continue;
        }
        if (!unicode) continue;
        if (esc == 'u' || esc == 'x') {
          i = escapeEnd(s, i);
          continue;
        }
        if (esc == 'p' || esc == 'P' || sets && esc == 'q') {
          if (!s.startsWith("{", i + 1)) reject("Missing character property");
          int end = s.indexOf('}', i + 2);
          if (end < 0) reject("Incomplete property");
          if (cls > 0 && !sets) {
            if (end + 2 < s.length() && s.charAt(end + 1) == '-' && s.charAt(end + 2) != ']')
              reject("Property escape starts range");
            if (i >= 3
                && s.charAt(i - 2) == '-'
                && s.charAt(i - 3) != '['
                && !s.startsWith("[^", i - 4)
                && s.charAt(i - 3) != 92) reject("Property escape ends range");
          }
          i = end;
          continue;
        }
        if (digits(esc)) {
          if (esc == '0') {
            if (i + 1 < s.length() && digits(s.charAt(i + 1))) reject("Legacy decimal escape");
          } else {
            if (cls > 0) reject("Decimal escape in class");
            int n = esc - '0';
            while (i + 1 < s.length() && digits(s.charAt(i + 1)))
              n = Math.min(100000, n * 10 + s.charAt(++i) - '0');
            maxReference = Math.max(maxReference, n);
          }
          continue;
        }
        if (esc == 'c') {
          if (++i >= s.length() || s.charAt(i) > 127 || !Character.isLetter(s.charAt(i)))
            reject("Invalid control escape");
          continue;
        }
        if (cls > 0 && !sets && "wWdDsS".indexOf(esc) >= 0) {
          if (i + 2 < s.length() && s.charAt(i + 1) == '-' && s.charAt(i + 2) != ']')
            reject("Class escape starts range");
          if (i >= 3
              && s.charAt(i - 2) == '-'
              && s.charAt(i - 3) != '['
              && !s.startsWith("[^", i - 4)
              && s.charAt(i - 3) != 92) reject("Class escape ends range");
        }
        if ("bfnrtvdswDSW^$.*+?()[]{}|/".indexOf(esc) < 0
            && esc != 92
            && !(cls == 0 && "BAzZ".indexOf(esc) >= 0)
            && !(cls > 0 && (sets || esc == '-'))) reject("Invalid Unicode identity escape");
        continue;
      }
      if (c == '[' && (cls == 0 || sets)) {
        cls++;
        continue;
      }
      if (cls > 0) {
        if (c == ']') cls--;
        atom = true;
        continue;
      }
      if (c == '(') {
        boolean assertion = false;
        if (!s.startsWith("?", i + 1)) captures++;
        else if (s.startsWith("(?<=", i) || s.startsWith("(?<!", i)) {
          assertion = true;
          i += 3;
        } else if (s.startsWith("(?=", i) || s.startsWith("(?!", i)) {
          assertion = unicode;
          i += 2;
        } else if (s.startsWith("(?<", i)) {
          int end = s.indexOf('>', i + 3);
          String name = groupName(s, i + 3, end);
          names.add(name);
          branches.peek().add(name);
          captures++;
          i = end;
        } else {
          int colon = s.indexOf(':', i + 2);
          if (colon < 0) reject("Invalid group prefix");
          i = colon;
        }
        if (named) branches.push(new Branch());
        assertions.push(assertion);
        atom = false;
        continue;
      }
      if (c == ')') {
        if (assertions.isEmpty()) reject("Unmatched closing parenthesis");
        if (named) {
          Branch child = branches.pop();
          branches.peek().merge(child);
        }
        atom = !assertions.pop();
        continue;
      }
      if (c == '{') {
        var count = COUNT.matcher(s).region(i, s.length());
        if (!count.lookingAt()) {
          if (unicode) reject("Invalid quantifier");
          atom = true;
          continue;
        }
        String lo = count.group(1), hi = count.group(2);
        if (hi != null && !hi.isEmpty()) {
          lo = lo.replaceFirst("^0+", "");
          hi = hi.replaceFirst("^0+", "");
          if (lo.length() > hi.length() || lo.length() == hi.length() && lo.compareTo(hi) > 0)
            reject("Reversed quantifier bounds");
        }
        i = count.end() - 1;
      }
      if (c == '*' || c == '+' || c == '?' || c == '{') {
        if (!atom) reject("Invalid quantifier target");
        if (s.startsWith("?", i + 1)) i++;
        atom = false;
        continue;
      }
      if (unicode && (c == '}' || c == ']')) reject("Unexpected pattern delimiter");
      if (named && c == '|') branches.peek().alternate();
      atom = c != '|' && c != '$' && c != '^';
    }
    if (!assertions.isEmpty() || cls > 0) reject("Unclosed regular expression group or class");
    if (maxReference > captures) reject("Unknown capture index");
    if (unicode || !names.isEmpty())
      for (int i : references) {
        if (!s.startsWith("<", i + 1)) reject("Incomplete named reference");
        String name = groupName(s, i + 2, s.indexOf('>', i + 2));
        if (!names.contains(name)) reject("Unknown named reference");
      }
    return captures;
  }

  static void validate(String source, String flags) {
    boolean sets = flags.contains("v"), unicode = sets || flags.contains("u");
    structure(source, unicode, sets);
    boolean cls = false, negative = false;
    for (int i = 0; i < source.length(); i++) {
      char ch = source.charAt(i);
      if (ch == 92) {
        if (++i == source.length()) reject("Unterminated regular expression escape");
        char c = source.charAt(i);
        if (unicode && (c == 'p' || c == 'P')) {
          if (!source.startsWith("{", i + 1)) reject("Missing Unicode property name");
          int end = source.indexOf('}', i + 2);
          if (end < 0) reject("Unterminated Unicode property");
          property(source.substring(i + 2, end), sets, c == 'P' || cls && negative);
          i = end;
        }
        continue;
      }
      if (sets && ch == '[') {
        i = new UnicodeSets(source, i, false).validateClass();
        continue;
      }
      if (ch == '[' && !cls) {
        cls = true;
        negative = source.startsWith("^", i + 1);
        continue;
      }
      if (ch == ']') {
        cls = false;
        continue;
      }
      if (cls || ch != '(' || !source.startsWith("?", i + 1)) continue;
      int start = i + 2;
      if (start == source.length()) reject("Missing group specifier");
      char type = source.charAt(start);
      if (type == ':' || type == '=' || type == '!') continue;
      if (type == '<') {
        if (source.startsWith("=", start + 1) || source.startsWith("!", start + 1)) continue;
        int end = source.indexOf('>', start + 1);
        if (end < 0 || end == start + 1) reject("Missing capture name");
        for (int j = start + 1; j < end; ) {
          int cp = source.codePointAt(j);
          if (cp == 92) break;
          if (cp != '$'
              && cp != '_'
              && !(j == start + 1
                  ? Character.isUnicodeIdentifierStart(cp)
                  : Character.isUnicodeIdentifierPart(cp))) reject("Invalid capture name");
          j += Character.charCount(cp);
        }
        continue;
      }
      int seen = 0;
      boolean minus = false;
      for (int j = start; j < source.length(); j++) {
        char flag = source.charAt(j);
        if (flag == ':') {
          if (seen == 0) reject("Empty modifier group");
          break;
        }
        if (flag == '-' && !minus) {
          minus = true;
          continue;
        }
        int bit =
            switch (flag) {
              case 'i' -> 1;
              case 'm' -> 2;
              case 's' -> 4;
              default -> 0;
            };
        if (bit == 0 || (seen & bit) != 0) reject("Invalid regular expression modifier");
        seen |= bit;
        if (j + 1 == source.length()) reject("Missing modifier group body");
      }
    }
  }
}
