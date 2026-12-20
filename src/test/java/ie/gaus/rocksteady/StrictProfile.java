package ie.gaus.rocksteady;

import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;

/** Explicit, hash-pinned differences from the Test262 checkout. */
final class StrictProfile {
  record Variant(String path, String mode) {}

  final Set<String> dependencies = new HashSet<>();
  final Map<Variant, String> exclusions = new LinkedHashMap<>();
  final Set<Variant> seen = new HashSet<>();
  private static final Path DIR = Path.of("strict-profile");
  static final String HELPER = "harness/fnGlobalObject.js";

  static final String STRICT_SHELL = "harness/sm/non262-strict-shell.js";
  final String shellSource;

  StrictProfile() throws Exception {
    for (String line : Files.readAllLines(DIR.resolve("fixtures.tsv"))) {
      String[] fields = line.split("\t");
      String path = fields[1];
      if (fields.length != 2
          || !(path.equals(HELPER)
              || path.equals(STRICT_SHELL)
              || path.startsWith("test/") && path.endsWith("_FIXTURE.js")))
        throw new IllegalStateException(line);
      verified(path, fields[0]);
      if (!dependencies.add(path)) throw new IllegalStateException("Duplicate dependency " + path);
    }
    if (!dependencies.contains(STRICT_SHELL))
      throw new IllegalStateException("Missing strict shell digest");
    shellSource = Files.readString(Path.of("test262", STRICT_SHELL));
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
    boolean invokedFunction, invokedGlobal, dynamicBody;

    String shell() {
      return shellSource;
    }

    boolean dynamicFunction() {
      invokedFunction = true;
      if (dynamicBody) used.add("Function constructor");
      return dynamicBody;
    }

    final Set<String> used = new TreeSet<>();

    Run(boolean adapted) {
      this.adapted = adapted;
    }

    void observe(String path) {
      if (dependencies.contains(path)) used.add(path);
    }
  }
}
