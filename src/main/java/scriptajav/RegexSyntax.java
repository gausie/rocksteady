package scriptajav;

import java.util.*;

/**
 * ECMAScript checks that precede lowering to java.util.regex.Pattern. Java accepts several
 * non-standard aliases, inline flags and property names.
 */
final class RegexSyntax {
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
    throw new Engine.Error("SyntaxError", message, Engine.Error.Origin.EARLY);
  }

  private static void property(String value, boolean sets, boolean negated) {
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
        // Script data may be newer than the installed JDK. Leave unknown scripts to lowering.
        try {
          var script = Character.UnicodeScript.forName(v);
          if (v.length() != 4
              && !v.equals("Qaai")
              && !v.equals("Qaac")
              && !v.equals("Hrkt")
              && !v.equalsIgnoreCase(script.name())) reject("Invalid script alias");
        } catch (IllegalArgumentException ignored) {
        }
      }
      default -> reject("Unicode property does not accept a value");
    }
  }

  static void validate(String source, String flags) {
    boolean sets = flags.contains("v"), unicode = sets || flags.contains("u");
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
