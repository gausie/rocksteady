package scriptajav;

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

  StrictProfile() throws Exception {
    for (String line : Files.readAllLines(DIR.resolve("fixtures.tsv"))) {
      String[] fields = line.split("\t");
      String path = fields[1];
      if (fields.length != 2
          || !(path.equals(HELPER) || path.startsWith("test/") && path.endsWith("_FIXTURE.js")))
        throw new IllegalStateException(line);
      verified(path, fields[0]);
      if (!dependencies.add(path)) throw new IllegalStateException("Duplicate dependency " + path);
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
    boolean fixtureReceiver;
    final Set<String> used = new TreeSet<>();

    Run(boolean adapted) {
      this.adapted = adapted;
    }

    void observe(String path) {
      if (dependencies.contains(path)) used.add(path);
    }
  }

  // Only the compatibility rerun installs this adapter. Keep the original constructor
  // and its parsing, and supply the missing receiver for directive-free return bodies.
  private static final class Adapter {
    static final Engine.Script install =
        Engine.compile(
            """
            (() => {
              const original = Function, global = globalThis, apply = Reflect.apply, box = Object;
              function wrap(fn, args) {
                const body = args[args.length - 1];
                if (typeof body !== 'string' || !/^\\s*return\\b/.test(body)) return fn;
                return new Proxy(fn, {
                  apply(target, receiver, values) {
                    return apply(target, receiver == null ? global : box(receiver), values);
                  }
                });
              }
              global.Function = new Proxy(original, {
                apply(target, receiver, args) { return wrap(apply(target, receiver, args), args); },
                construct(target, args, newTarget) { return wrap(Reflect.construct(target, args, newTarget), args); }
              });
              return () => { global.Function = original; };
            })()
            """);
  }

  static Object install(Engine.Realm realm) {
    return realm.run(Adapter.install);
  }
}
