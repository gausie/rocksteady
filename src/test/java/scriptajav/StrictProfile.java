package scriptajav;

import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;

/** Explicit, hash-pinned differences from the Test262 checkout. */
final class StrictProfile {
  record Variant(String path, String mode) {}

  final Map<String, String> replacements = new HashMap<>();
  final Map<Variant, String> exclusions = new LinkedHashMap<>();
  final Set<Variant> seen = new HashSet<>();
  private static final Path DIR = Path.of("strict-profile");
  static final String HELPER = "harness/fnGlobalObject.js";

  StrictProfile() throws Exception {
    for (String line : Files.readAllLines(DIR.resolve("fixtures.tsv"))) {
      String[] fields = line.split("\t");
      String path = fields[1];
      if (fields.length != 2
          || !(path.equals(HELPER) || path.startsWith("test/") && path.endsWith("_FIXTURE.js")))
        throw new IllegalStateException(line);
      String original = verified(path, fields[0]);
      String replacement = Files.readString(DIR.resolve(path));
      String expected =
          original
              .replace("new Function('return this;')()", "globalThis")
              .replace("Function('return this;')()", "globalThis")
              .replace("Function(\"return this;\")()", "globalThis");
      if (expected.equals(original)
          || !expected.equals(replacement)
          || replacements.put(path, replacement) != null)
        throw new IllegalStateException("Review global lookup replacement " + path);
    }
    for (String line : Files.readAllLines(DIR.resolve("exclusions.tsv"))) {
      String[] fields = line.split("\t");
      if (fields.length != 4
          || !Set.of("strict", "module").contains(fields[2])
          || fields[3].isBlank()) throw new IllegalStateException(line);
      verified("test/" + fields[1], fields[0]);
      Variant variant = new Variant(fields[1], fields[2]);
      if (exclusions.put(variant, fields[3]) != null)
        throw new IllegalStateException("Duplicate exclusion " + variant);
    }
  }

  private static String verified(String path, String hash) throws Exception {
    Path file = Path.of("test262").resolve(path);
    if (!file.normalize().equals(file) || !file.startsWith("test262"))
      throw new IllegalStateException(path);
    String actual =
        HexFormat.of()
            .formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
    if (!actual.equals(hash))
      throw new IllegalStateException("Review changed Test262 source " + path);
    return Files.readString(file);
  }

  final class Run {
    final boolean adapted;
    final Set<String> used = new TreeSet<>();

    Run(boolean adapted) {
      this.adapted = adapted;
    }

    String lookup(String path) {
      String source = replacements.get(path);
      if (source != null) used.add(path);
      return adapted ? source : null;
    }
  }
}
