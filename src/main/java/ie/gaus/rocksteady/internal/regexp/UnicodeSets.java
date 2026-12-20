package ie.gaus.rocksteady.internal.regexp;

import ie.gaus.rocksteady.internal.runtime.GuestException;
import ie.gaus.rocksteady.internal.unicode.UnicodeProperties;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;

/** Lower UnicodeSets classes to sets of scalar values and finite strings. */
final class UnicodeSets {
  private static final int LIMIT = Character.MAX_CODE_POINT + 1;

  private static GuestException syntax() {
    return new GuestException(
        "SyntaxError", "Invalid Unicode set expression", GuestException.Origin.EARLY);
  }

  private static final class Sequences {
    static final Map<String, Values> sets = load();

    static Map<String, Values> load() {
      Map<String, Values> all = new HashMap<>();
      try (var reader =
          new BufferedReader(
              new InputStreamReader(
                  UnicodeSets.class.getResourceAsStream("/ie/gaus/rocksteady/sequences17.tsv"),
                  StandardCharsets.US_ASCII))) {
        for (String line; (line = reader.readLine()) != null; ) {
          int tab = line.indexOf('\t');
          Values values = all.computeIfAbsent(line.substring(0, tab), k -> new Values());
          String range = line.substring(tab + 1);
          int sep = range.indexOf("..");
          if (sep >= 0)
            values.points.set(
                Integer.parseInt(range, 0, sep, 16),
                Integer.parseInt(range.substring(sep + 2), 16) + 1);
          else {
            StringBuilder b = new StringBuilder();
            for (String hex : range.split(" ")) b.appendCodePoint(Integer.parseInt(hex, 16));
            values.add(b.toString());
          }
        }
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
      Values union = new Values();
      for (Values set : all.values()) union.combine(set, '+');
      all.put("RGI_Emoji", union);
      return Map.copyOf(all);
    }
  }

  static final class Values {
    final BitSet points = new BitSet();
    final Set<String> strings = new HashSet<>();

    void add(String text) {
      if (text.codePointCount(0, text.length()) == 1) points.set(text.codePointAt(0));
      else strings.add(text);
    }

    void combine(Values other, char op) {
      switch (op) {
        case '&' -> {
          points.and(other.points);
          strings.retainAll(other.strings);
        }
        case '-' -> {
          points.andNot(other.points);
          strings.removeAll(other.strings);
        }
        default -> {
          points.or(other.points);
          strings.addAll(other.strings);
        }
      }
    }

    void invert() {
      if (!strings.isEmpty()) throw syntax();
      points.flip(0, LIMIT);
    }

    void fold() {
      // Close every operand under simple folding before taking a complement or difference.
      for (var entry : Folding.map.entrySet())
        if (points.get(entry.getKey())) points.set(entry.getValue());
      for (var entry : Folding.map.entrySet())
        if (points.get(entry.getValue())) points.set(entry.getKey());
      if (!strings.isEmpty()) {
        List<String> original = List.copyOf(strings);
        strings.clear();
        for (String s : original) {
          StringBuilder out = new StringBuilder();
          s.codePoints().map(UnicodeSets::canonical).forEach(out::appendCodePoint);
          strings.add(out.toString());
        }
      }
    }

    void appendTo(StringBuilder out) {
      if (points.isEmpty() && strings.isEmpty()) {
        out.append("(?!)");
        return;
      }
      if (!strings.isEmpty()) {
        out.append("(?:");
        // Try longer alternatives before their prefixes.
        for (String word :
            strings.stream()
                .filter(s -> !s.isEmpty())
                .sorted(
                    Comparator.comparingInt(String::length)
                        .reversed()
                        .thenComparing(Comparator.naturalOrder()))
                .toList()) out.append(Pattern.quote(word)).append('|');
      }
      if (!points.isEmpty()) {
        out.append('[');
        int count = 0;
        for (int start = points.nextSetBit(0); start >= 0; ) {
          int end = points.nextClearBit(start);
          if (count++ % 64 == 0) out.append('[');
          hex(out, start);
          if (end > start + 1) {
            out.append('-');
            hex(out, end - 1);
          }
          if (count % 64 == 0) out.append(']');
          start = points.nextSetBit(end);
        }
        if (count % 64 != 0) out.append(']');
        out.append(']');
      }
      if (!strings.isEmpty()) {
        if (points.isEmpty() && out.charAt(out.length() - 1) == '|')
          out.setLength(out.length() - 1);
        if (strings.contains("") && out.charAt(out.length() - 1) != ':') out.append('|');
        out.append(')');
      }
    }

    private static void hex(StringBuilder out, int cp) {
      out.append((char) 92).append("x{").append(Integer.toHexString(cp)).append('}');
    }
  }

  private static final class Folding {
    static final Map<Integer, Integer> map = new HashMap<>();

    static {
      try (var reader =
          new BufferedReader(
              new InputStreamReader(
                  UnicodeSets.class.getResourceAsStream("/ie/gaus/rocksteady/casefold17.tsv"),
                  StandardCharsets.US_ASCII))) {
        for (String line; (line = reader.readLine()) != null; ) {
          int tab = line.indexOf('\t');
          map.put(
              Integer.parseInt(line, 0, tab, 16), Integer.parseInt(line.substring(tab + 1), 16));
        }
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }
  }

  // Build equivalence classes once for literal atoms. Avoid scanning all mappings per atom.
  private static final class Classes {
    static final Map<Integer, String> equivalents = new HashMap<>();

    static {
      Map<Integer, StringBuilder> groups = new HashMap<>();
      Folding.map.forEach(
          (from, to) ->
              groups
                  .computeIfAbsent(to, k -> new StringBuilder().appendCodePoint(k))
                  .appendCodePoint(from));
      groups.forEach((cp, group) -> equivalents.put(cp, group.toString()));
    }
  }

  static String equivalents(int cp) {
    return Classes.equivalents.get(canonical(cp));
  }

  private static int canonical(int cp) {
    return Folding.map.getOrDefault(cp, cp);
  }

  private final String source;
  private final boolean ignoreCase;
  private int pos;

  UnicodeSets(String source, int pos, boolean ignoreCase) {
    this.source = source;
    this.pos = pos;
    this.ignoreCase = ignoreCase;
  }

  int validateClass() {
    group(0);
    return pos - 1;
  }

  int appendClass(StringBuilder out) {
    group(0).appendTo(out);
    return pos - 1;
  }

  static Values property(String name, boolean negative, boolean ignoreCase) {
    Values result = new Values();
    RegExpSyntax.property(name, true, negative);
    UnicodeProperties prop = UnicodeProperties.lookup(name);
    if (prop != null) result.points.or(prop.characters());
    else {
      Values set = Sequences.sets.get(name);
      if (set == null) throw syntax();
      result.combine(set, '+');
    }
    if (ignoreCase) result.fold();
    if (negative) result.invert();
    return result;
  }

  private boolean take(String token) {
    if (!source.startsWith(token, pos)) return false;
    pos += token.length();
    return true;
  }

  private Values group(int depth) {
    if (depth > 128) throw new GuestException("RangeError", "Unicode set nesting limit");
    if (!take("[")) throw syntax();
    boolean negative = take("^");
    Values result = new Values();
    char mode = 0;
    boolean first = true;
    while (!take("]")) {
      if (!first) {
        char op = take("&&") ? '&' : take("--") ? '-' : '+';
        if (mode != 0 && mode != op) throw syntax();
        mode = op;
      }
      first = false;
      Values term;
      if (source.startsWith("[", pos)) term = group(depth + 1);
      else if (take("\\p{")) term = property(propertyName(), false, ignoreCase);
      else if (take("\\P{")) term = property(propertyName(), true, ignoreCase);
      else {
        term = new Values();
        if (take("\\q{")) {
          StringBuilder word = new StringBuilder();
          while (true) {
            if (take("}")) {
              term.add(word.toString());
              break;
            }
            if (take("|")) {
              term.add(word.toString());
              word.setLength(0);
            } else word.appendCodePoint(point());
          }
        } else if (pos + 1 < source.length()
            && source.charAt(pos) == 92
            && "dDwWsS".indexOf(source.charAt(pos + 1)) >= 0) {
          char c = source.charAt(pos + 1);
          pos += 2;
          if (c == 's' || c == 'S') term.points.or(UnicodeProperties.lookup("Zs").characters());
          if (c == 's' || c == 'S') {
            term.points.set(9, 14);
            term.points.set(0x2028, 0x202a);
            term.points.set(0xfeff);
          } else {
            term.points.set('0', '9' + 1);
            if (c == 'w' || c == 'W') {
              term.points.set('a', 'z' + 1);
              term.points.set('A', 'Z' + 1);
              term.points.set('_');
            }
          }
          if (ignoreCase) term.fold();
          if (Character.isUpperCase(c)) term.invert();
          result.combine(term, mode);
          continue;
        } else {
          int lo = point(), hi = lo;
          if (!source.startsWith("--", pos) && take("-")) {
            hi = point();
            if (hi < lo) throw syntax();
          }
          term.points.set(lo, hi + 1);
        }
        if (ignoreCase) term.fold();
      }
      result.combine(term, mode);
    }
    if (negative) result.invert();
    return result;
  }

  private String propertyName() {
    int end = source.indexOf('}', pos);
    if (end < 0) throw syntax();
    String name = source.substring(pos, end);
    pos = end + 1;
    return name;
  }

  private int point() {
    if (pos >= source.length()) throw syntax();
    int cp = source.codePointAt(pos);
    pos += Character.charCount(cp);
    if (cp != 92) {
      if ("()[]{}/-|".indexOf(cp) >= 0
          || pos < source.length()
              && source.charAt(pos) == cp
              && "!#$%&*+,.:;<=>?@^~".indexOf(cp) >= 0
          || cp == 96 && pos < source.length() && source.charAt(pos) == 96) throw syntax();
      return cp;
    }
    if (pos >= source.length()) throw syntax();
    char esc = source.charAt(pos++);
    return switch (esc) {
      case 'u', 'x' -> {
        boolean braced = esc == 'u' && take("{");
        int end = braced ? source.indexOf('}', pos) : pos + (esc == 'u' ? 4 : 2);
        if (end <= pos || end > source.length()) throw syntax();
        int n;
        try {
          n = Integer.parseInt(source, pos, end, 16);
        } catch (NumberFormatException e) {
          throw syntax();
        }
        if (!Character.isValidCodePoint(n)) throw syntax();
        pos = end + (braced ? 1 : 0);
        if (Character.isHighSurrogate((char) n)
            && n < 65536
            && !braced
            && source.startsWith("\\u", pos)
            && !source.startsWith("\\u{", pos)) {
          if (pos + 6 <= source.length()) {
            int low;
            try {
              low = Integer.parseInt(source, pos + 2, pos + 6, 16);
            } catch (NumberFormatException e) {
              throw syntax();
            }
            if (Character.isLowSurrogate((char) low)) {
              pos += 6;
              yield Character.toCodePoint((char) n, (char) low);
            }
          }
        }
        yield n;
      }
      case 'c' -> {
        if (pos >= source.length()) throw syntax();
        yield source.charAt(pos++) % 32;
      }
      case 'b' -> 8;
      case 'n' -> 10;
      case 'r' -> 13;
      case 't' -> 9;
      case 'v' -> 11;
      case 'f' -> 12;
      case '0' -> 0;
      default -> {
        if (Character.isLetterOrDigit(esc)) throw syntax();
        yield esc;
      }
    };
  }
}
