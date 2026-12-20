package ie.gaus.rocksteady.internal.unicode;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Generated Unicode 17 data. Aliases share a set, decoded only on first use. */
public final class UnicodeProperties {
  private static final Map<String, UnicodeProperties> ALL = load();
  private final String ranges;
  private volatile BitSet bits;

  private UnicodeProperties(String ranges) {
    this.ranges = ranges;
  }

  private static Map<String, UnicodeProperties> load() {
    Map<String, UnicodeProperties> all = new HashMap<>();
    try (var reader =
        new BufferedReader(
            new InputStreamReader(
                UnicodeProperties.class.getResourceAsStream("/ie/gaus/rocksteady/unicode17.tsv"),
                StandardCharsets.US_ASCII))) {
      String line;
      while ((line = reader.readLine()) != null) {
        int tab = line.indexOf('\t');
        var set = new UnicodeProperties(line.substring(tab + 1));
        for (String alias : line.substring(0, tab).split(",")) all.put(alias, set);
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return Map.copyOf(all);
  }

  public static UnicodeProperties lookup(String name) {
    int eq = name.indexOf('=');
    if (eq < 0) return ALL.get(name);
    String value = name.substring(eq + 1);
    return ALL.get(
        switch (name.substring(0, eq)) {
          case "General_Category", "gc" -> value;
          case "Script", "sc" -> "sc=" + value;
          case "Script_Extensions", "scx" -> "scx=" + value;
          default -> name;
        });
  }

  public BitSet characters() {
    BitSet set = bits;
    if (set == null) {
      set = new BitSet();
      for (String range : ranges.split(",")) {
        int dash = range.indexOf('-');
        if (dash < 0) set.set(Integer.parseInt(range, 16));
        else
          set.set(
              Integer.parseInt(range, 0, dash, 16),
              Integer.parseInt(range, dash + 1, range.length(), 16) + 1);
      }
      bits = set;
    }
    return set;
  }

  // Group large unions to bound the call depth of Java Pattern's predicates.
  public void appendTo(StringBuilder out, boolean negative) {
    out.append(negative ? "[^" : "[");
    int n = 0;
    for (String range : ranges.split(",")) {
      if (n++ % 64 == 0) out.append('[');
      out.append("\\x{").append(range.replace("-", "}-\\x{")).append('}');
      if (n % 64 == 0) out.append(']');
    }
    if (n % 64 != 0) out.append(']');
    out.append(']');
  }
}
