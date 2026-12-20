package ie.gaus.rocksteady.internal.locale;

import java.io.*;
import java.math.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.Predicate;

// CLDR conditions emitted by tools/plural.cpp. Parse a rule set only when first used.
public final class PluralRules {
  private static final Map<String, Map<String, String>> ranges = new HashMap<>();
  private static final Map<String, String> languages = new HashMap<>();
  private static final Map<String, PluralRules> cache =
      new java.util.concurrent.ConcurrentHashMap<>();

  static {
    try (var in =
        new BufferedReader(
            new InputStreamReader(
                PluralRules.class.getResourceAsStream(
                    "/ie/gaus/rocksteady/internal/locale/plural-ranges.txt"),
                StandardCharsets.UTF_8))) {
      for (String line; (line = in.readLine()) != null; ) {
        String[] sections = line.split("\t");
        var map = new HashMap<String, String>();
        for (String item : sections[1].split(" ")) {
          String[] pair = item.split("=");
          map.put(pair[0], pair[1]);
        }
        for (String language : sections[0].split(" ")) ranges.put(language, map);
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    try (var in =
        new BufferedReader(
            new InputStreamReader(
                PluralRules.class.getResourceAsStream(
                    "/ie/gaus/rocksteady/internal/locale/plural.txt"),
                StandardCharsets.UTF_8))) {
      for (String line; (line = in.readLine()) != null; ) {
        int tab = line.indexOf('\t');
        String body = line.substring(tab + 1);
        for (String id : line.substring(0, tab).split(" ")) languages.put(id, body);
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  public static String range(Locale locale, String start, String end) {
    return ranges
        .getOrDefault(locale.getLanguage(), Map.of())
        .getOrDefault(start + "-" + end, "other");
  }

  public static PluralRules forLocale(Locale locale, String type) {
    String prefix = "ordinal".equals(type) ? "!" : "";
    String rules =
        languages.getOrDefault(
            prefix + locale.stripExtensions().toLanguageTag(),
            languages.getOrDefault(prefix + locale.getLanguage(), "other:"));
    return cache.computeIfAbsent(rules, PluralRules::new);
  }

  private record Operands(BigDecimal value, int exponent) {
    BigDecimal operand(char field) {
      return switch (field) {
        case 'e' -> BigDecimal.valueOf(exponent);
        case 'n' -> value;
        case 'i' -> value.setScale(0, RoundingMode.DOWN);
        case 'v' -> BigDecimal.valueOf(value.scale());
        case 'f' -> value.remainder(BigDecimal.ONE).movePointRight(value.scale());
        case 't' -> {
          var fraction = value.remainder(BigDecimal.ONE).stripTrailingZeros();
          yield fraction.movePointRight(fraction.scale());
        }
        default -> throw new IllegalStateException("Unknown operand " + field);
      };
    }
  }

  private record Interval(int low, int high) {}

  private static Predicate<Operands> condition(String rule) {
    String[] halves = rule.split(" (?:not )?in ");
    String[] lhs = halves[0].strip().split(" mod ");
    char field = lhs[0].charAt(0);
    BigDecimal modulus = lhs.length == 1 ? null : new BigDecimal(lhs[1]);
    boolean negate = rule.contains("not in");
    List<Interval> intervals = new ArrayList<>();
    for (String interval : halves[1].split(", ")) {
      String[] ends = interval.split("[.][.]");
      intervals.add(new Interval(Integer.parseInt(ends[0]), Integer.parseInt(ends[1])));
    }
    return input -> {
      BigDecimal n = input.operand(field);
      if (modulus != null) n = n.remainder(modulus);
      if (n.stripTrailingZeros().scale() > 0
          || n.compareTo(BigDecimal.valueOf(Integer.MAX_VALUE)) > 0) return negate;
      int v = n.intValue();
      for (Interval i : intervals) if (v >= i.low && v <= i.high) return !negate;
      return negate;
    };
  }

  private final Map<String, Predicate<Operands>> rules = new LinkedHashMap<>();
  private final List<String> categories = new ArrayList<>();

  private PluralRules(String source) {
    for (String rule : source.split("; ")) {
      int colon = rule.indexOf(':');
      String key = rule.substring(0, colon);
      if (key.equals("other")) continue;
      Predicate<Operands> any = x -> false;
      for (String group : rule.substring(colon + 1).strip().split(" or ")) {
        Predicate<Operands> all = x -> true;
        for (String test : group.split(" and ")) all = all.and(condition(test));
        any = any.or(all);
      }
      rules.put(key, any);
    }
    for (String category : List.of("zero", "one", "two", "few", "many", "other"))
      if (category.equals("other") || rules.containsKey(category)) categories.add(category);
  }

  public Object[] categories() {
    return categories.toArray();
  }

  public String select(BigDecimal input, int exponent) {
    var operands = new Operands(input.abs(), exponent);
    for (var entry : rules.entrySet()) if (entry.getValue().test(operands)) return entry.getKey();
    return "other";
  }
}
