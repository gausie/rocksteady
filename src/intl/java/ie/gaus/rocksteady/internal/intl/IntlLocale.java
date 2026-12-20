package ie.gaus.rocksteady.internal.intl;

import static ie.gaus.rocksteady.internal.intl.Intl.bad;

import ie.gaus.rocksteady.internal.locale.LocaleData;
import java.util.*;

final class IntlLocale {
  static Locale parse(String tag) {
    if (!tag.matches("(?i)(?:[a-z]{2,3}|[a-z]{5,8})(?:-[a-z0-9]{1,8})*")) throw bad();
    Set<String> singles = new HashSet<>(), variants = new HashSet<>();
    boolean ext = false, language = true;
    for (String part : tag.toLowerCase(Locale.ROOT).split("-")) {
      if (language) {
        language = false;
        continue;
      }
      if (part.equals("x")) break;
      if (part.length() == 1) {
        if (!singles.add(part)) throw bad();
        ext = true;
      } else if (!ext
          && (part.length() >= 5 || part.length() == 4 && Character.isDigit(part.charAt(0)))
          && !variants.add(part)) throw bad();
    }
    if (tag.matches("(?i)en-gb-oed|sgn-(be-fr|be-nl|ch-de)")) throw bad();
    tag =
        switch (tag.toLowerCase(Locale.ROOT)) {
          case "cel-gaulish" -> "xtg";
          case "zh-guoyu" -> "zh";
          case "zh-hakka" -> "hak";
          case "zh-xiang" -> "hsn";
          default -> tag;
        };
    try {
      Locale l = new Locale.Builder().setLanguageTag(tag).build();
      if (tag.matches("(?i)[a-z]{2,3}-[a-z]{3}(-.*)?")) throw bad();
      return canonical(l);
    } catch (IllformedLocaleException e) {
      throw bad();
    }
  }

  static final class CalendarNames {
    static final Map<String, String> entries = new HashMap<>();

    static {
      try (var in =
          new java.io.BufferedReader(
              new java.io.InputStreamReader(
                  Intl.class.getResourceAsStream(
                      "/ie/gaus/rocksteady/internal/locale/calendar-names.txt"),
                  java.nio.charset.StandardCharsets.UTF_8))) {
        for (String line; (line = in.readLine()) != null; ) {
          int sep = line.indexOf('\t');
          entries.put(line.substring(0, sep), line.substring(sep + 1));
        }
      } catch (java.io.IOException e) {
        throw new java.io.UncheckedIOException(e);
      }
    }
  }

  private static final class Aliases {
    static final Map<String, String> entries = new HashMap<>();

    static {
      try (var in =
          new java.io.BufferedReader(
              new java.io.InputStreamReader(
                  Intl.class.getResourceAsStream(
                      "/ie/gaus/rocksteady/internal/locale/locale-aliases.txt"),
                  java.nio.charset.StandardCharsets.UTF_8))) {
        for (String line; (line = in.readLine()) != null; ) {
          String[] parts = line.split("\t");
          entries.put(parts[0] + ":" + parts[1], parts[2]);
        }
      } catch (java.io.IOException e) {
        throw new java.io.UncheckedIOException(e);
      }
    }

    static String alias(String table, String key) {
      return entries.getOrDefault(table + ":" + key, key);
    }
  }

  private static String transformed(String extension) {
    String[] parts = extension.split("-");
    int i = 0;
    while (i < parts.length && !parts[i].matches("[a-z][0-9]")) i++;
    StringJoiner result = new StringJoiner("-");
    if (i != 0) {
      String tag = String.join("-", Arrays.copyOf(parts, i));
      result.add(parse(tag).toLanguageTag().toLowerCase(Locale.ROOT));
    }
    ArrayList<String> fields = new ArrayList<>();
    while (i < parts.length) {
      String key = parts[i++];
      if (!key.matches("[a-z][0-9]")) throw bad();
      int start = i;
      while (i < parts.length && parts[i].length() >= 3) i++;
      if (start == i) throw bad();
      String value = String.join("-", Arrays.copyOfRange(parts, start, i));
      if (key.equals("m0") && value.equals("names")) value = "prprname";
      fields.add(key + "-" + value);
    }
    fields.sort(Comparator.comparing(x -> x.substring(0, 2)));
    fields.forEach(result::add);
    return result.toString();
  }

  static Locale canonical(Locale locale) {
    Locale.Builder b = new Locale.Builder().setLocale(locale);
    String lang = locale.getLanguage(), region = locale.getCountry(), script = locale.getScript();
    if (!script.isEmpty()) b.setScript(Aliases.alias("script", script));
    String compound =
        region.isEmpty() ? null : Aliases.entries.get("language:" + lang + "_" + region);
    String replacement = compound == null ? Aliases.alias("language", lang) : compound;
    if (compound != null) region = "";
    if (!replacement.equals(lang)) {
      var target = Locale.forLanguageTag(replacement.replace('_', '-'));
      b.setLanguage(target.getLanguage());
      if (script.isEmpty()) b.setScript(target.getScript());
      if (region.isEmpty()) region = target.getCountry();
    }
    if (!region.isEmpty()) {
      String candidates = Aliases.alias("territory", region);
      if (candidates.contains(" ")) {
        String likely =
            LocaleData.maximize(new Locale.Builder().setLocale(b.build()).setRegion("").build())
                .getCountry();
        var options = List.of(candidates.split(" "));
        candidates = options.contains(likely) ? likely : options.getFirst();
      }
      region = candidates;
    }
    b.setRegion(region);
    if (locale.getExtension('t') != null)
      b.setExtension('t', transformed(locale.getExtension('t')));
    if (!locale.getVariant().isEmpty()) {
      var sorted = new TreeSet<>(List.of(locale.getVariant().toLowerCase(Locale.ROOT).split("_")));
      if (lang.equals("cel") && sorted.remove("gaulish")) b.setLanguage("xtg");
      if (lang.equals("art") && sorted.remove("lojban")) b.setLanguage("jbo");
      if (lang.equals("zh")) {
        sorted.remove("guoyu");
        if (sorted.remove("hakka")) b.setLanguage("hak");
        if (sorted.remove("xiang")) b.setLanguage("hsn");
      }
      if (lang.equals("hy")) {
        sorted.remove("arevela");
        if (sorted.remove("arevmda")) b.setLanguage("hyw");
      }
      if (sorted.remove("heploc")) {
        sorted.remove("hepburn");
        sorted.add("alalc97");
      }
      if (sorted.remove("polytoni")) sorted.add("polyton");
      b.setVariant(String.join("_", sorted));
    }
    for (String key : locale.getUnicodeLocaleKeys()) {
      String x = locale.getUnicodeLocaleType(key).toLowerCase(Locale.ROOT);
      if (x.equals("true") || x.equals("yes") && Set.of("kb", "kc", "kh", "kk", "kn").contains(key))
        x = "";
      if (key.equals("ca"))
        x =
            switch (x) {
              case "islamicc" -> "islamic-civil";
              case "ethiopic-amete-alem" -> "ethioaa";
              default -> x;
            };
      if (Character.isDigit(key.charAt(1))) throw bad();
      x =
          switch (key) {
            case "ms" -> x.equals("imperial") ? "uksystem" : x;
            case "ks" ->
                switch (x) {
                  case "primary" -> "level1";
                  case "tertiary" -> "level3";
                  default -> x;
                };
            case "sd", "rg" -> Aliases.alias("subdivision", x).split(" ")[0];
            case "tz" ->
                switch (x) {
                  case "eire" -> "iedub";
                  case "est" -> "papty";
                  case "gmt0" -> "gmt";
                  case "uct", "zulu" -> "utc";
                  default -> Aliases.alias("tz", x);
                };
            default -> x;
          };
      b.setUnicodeLocaleKeyword(key, x);
    }
    return b.build();
  }
}
