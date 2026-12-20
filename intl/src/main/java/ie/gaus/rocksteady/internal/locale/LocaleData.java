package ie.gaus.rocksteady.internal.locale;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Locale preferences from tools/locale-data.cpp. Loaded only for locale info and likely subtags.
 */
public final class LocaleData {
  private LocaleData() {}

  private static final Map<String, String> likely = new HashMap<>(), directions = new HashMap<>();
  private static final Map<String, List<String>> zones = new HashMap<>();

  static {
    try (var in =
        new BufferedReader(
            new InputStreamReader(
                LocaleData.class.getResourceAsStream(
                    "/ie/gaus/rocksteady/internal/locale/locale.txt"),
                StandardCharsets.UTF_8))) {
      for (String line; (line = in.readLine()) != null; ) {
        var row = line.split(" ");
        switch (row[0]) {
          case "languages" -> {
            for (int i = 2; i < row.length; i++) likely.put(row[i], row[i] + "-" + row[1]);
          }
          case "likely" -> likely.put(row[1], row[2]);
          case "direction" -> directions.put(row[1], row[2]);
          case "zone" -> zones.computeIfAbsent(row[1], k -> new ArrayList<>()).add(row[2]);
          default -> throw new IOException("Bad locale data");
        }
      }
      for (String code : List.of("Zyyy", "Zinh", "Zzzz", "Brai", "Zxxx")) directions.remove(code);
    } catch (IOException e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  public static String direction(Locale loc) {
    return directions.get(loc.getScript().isEmpty() ? maximize(loc).getScript() : loc.getScript());
  }

  public static Object[] zones(String region) {
    return zones.getOrDefault(region, List.of()).stream().sorted().toArray();
  }

  public static Locale replace(Locale base, String language, String script, String region) {
    return new Locale.Builder()
        .setLocale(base)
        .setLanguage(language)
        .setScript(script)
        .setRegion(region)
        .build();
  }

  public static Locale maximize(Locale source) {
    String lang = source.getLanguage(), script = source.getScript(), region = source.getCountry();
    String key = lang.isEmpty() ? "und" : lang;
    if (script.equals("Zzzz")) script = "";
    if (region.equals("ZZ")) region = "";
    String value = likely.get(key + "-" + script + "-" + region);
    if (value == null) value = likely.get(key + "-" + script);
    if (value == null) value = likely.get(key + "-" + region);
    if (value == null) value = likely.get(key);
    if (value == null) return source;
    Locale full = Locale.forLanguageTag(value);
    return replace(
        source,
        lang.isEmpty() ? full.getLanguage() : lang,
        script.isEmpty() ? full.getScript() : script,
        region.isEmpty() ? full.getCountry() : region);
  }

  public static Locale minimize(Locale source) {
    Locale full = maximize(source);
    if (full.getScript().isEmpty() || full.getCountry().isEmpty()) return source;
    for (Locale l :
        List.of(
            replace(source, full.getLanguage(), "", ""),
            replace(source, full.getLanguage(), "", full.getCountry()),
            replace(source, full.getLanguage(), full.getScript(), ""))) {
      if (maximize(l).equals(full)) return l;
    }
    return full;
  }

  static String subdivision(Locale source, String key) {
    String value = source.getUnicodeLocaleType(key);
    if (value == null || !value.matches("(?:[a-z]{2}|[0-9]{3})[a-z0-9]{1,4}")) return "";
    return value.substring(0, Character.isDigit(value.charAt(0)) ? 3 : 2).toUpperCase(Locale.ROOT);
  }

  public static String region(Locale source) {
    String rg = subdivision(source, "rg");
    if (!rg.isEmpty()) return rg;
    if (!source.getCountry().isEmpty()) return source.getCountry();
    String sd = subdivision(source, "sd");
    if (!sd.isEmpty()) return sd;
    return maximize(source).getCountry();
  }
}
