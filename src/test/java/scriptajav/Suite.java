package scriptajav;

import java.nio.file.*;
import java.util.*;
import org.yaml.snakeyaml.*;
import org.yaml.snakeyaml.constructor.SafeConstructor;

public class Suite {
  static final Path root = Path.of("test262/test");
  static final Yaml yaml = new Yaml(new SafeConstructor(new LoaderOptions()));

  private static final Map<String, Optional<Engine.Script>> harness = new HashMap<>();

  static Engine.Script include(String name) {
    return harness
        .computeIfAbsent(
            name,
            key -> {
              try {
                String source = Files.readString(Path.of("test262/harness", key));
                return Optional.of(Engine.compile(source));
              } catch (Engine.Error e) {
                return Optional.empty();
              } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
              }
            })
        .orElseThrow(() -> new Engine.Error("SyntaxError", "Unsupported include " + name));
  }

  static void setup(Engine.Realm realm) {
    realm.run(include("assert.js"));
    realm.run(include("sta.js"));
  }

  static String run(String source, Map<String, Object> meta, List<?> flags) {
    return run(source, meta, flags, root.resolve("entry.js"), null);
  }

  private static String verified(Engine.Error error, StringBuilder evidence) {
    if (evidence != null)
      evidence
          .append(error.origin)
          .append('\t')
          .append(error.getMessage().replaceAll("[\\p{Cntrl}\\p{Zl}\\p{Zp}]", " "));
    return "harness-pass";
  }

  static String run(
      String source, Map<String, Object> meta, List<?> flags, Path file, StringBuilder evidence) {
    return run(source, meta, flags, file, evidence, null);
  }

  static String run(
      String source,
      Map<String, Object> meta,
      List<?> flags,
      Path file,
      StringBuilder evidence,
      StrictProfile.Run profile) {
    Map<?, ?> negative = (Map<?, ?>) meta.getOrDefault("negative", Map.of());
    Object phase = negative.get("phase");
    boolean module = flags.contains("module");
    Engine.Script script;
    try {
      if (module) {
        new Compiler(source).module();
        script = null;
      } else script = Engine.compile(source);
    } catch (Engine.Error e) {
      if ("parse".equals(phase) && e.kind.equals(negative.get("type")))
        return e.origin == Engine.Error.Origin.EARLY
            ? verified(e, evidence)
            : "unverified-negative";
      return "compile-error";
    }
    if ("parse".equals(phase)) return "fail";
    boolean async = flags.contains("async");
    var signals = new ArrayList<String>();
    var realm =
        new Engine.Realm(
            file.startsWith(root.resolve("language")) ? 20_000_000 : 100_000,
            Boolean.getBoolean("scriptajav.eager")
                ? Engine.Execution.EAGER
                : Engine.Execution.TIERED);
    realm.namespace(
        "$262",
        Map.of(
            "evalScript",
            a -> realm.run(Engine.compile(Engine.string(a.length == 0 ? Engine.UNDEFINED : a[0]))),
            "createRealm",
            a -> realm.createRelatedRealm(),
            "detachArrayBuffer",
            a -> {
              if (a.length == 0) throw new Engine.Error("TypeError", "Missing buffer");
              return BinaryData.detach(a[0]);
            }));
    realm.export(
        "print",
        a -> {
          if (a.length > 0 && a[0] instanceof String msg && msg.startsWith("Test262:AsyncTest"))
            signals.add(msg);
          return Engine.UNDEFINED;
        });
    Object harnessErrorPrototype = null;
    if (!flags.contains("raw")) {
      setup(realm);
      if ("Test262Error".equals(negative.get("type")))
        harnessErrorPrototype = realm.run(Engine.compile("Test262Error.prototype"));
      if (async) realm.run(include("doneprintHandle.js"));
      try {
        for (Object name : (List<?>) meta.getOrDefault("includes", List.of())) {
          String replacement = profile == null ? null : profile.lookup("harness/" + name);
          realm.run(replacement == null ? include(name.toString()) : Engine.compile(replacement));
        }
      } catch (Engine.Error e) {
        return "unsupported-harness";
      }
    }
    try {
      Engine.ModuleResolver resolver =
          new Engine.ModuleResolver() {
            public String resolve(String from, String spec) {
              if (!(spec.startsWith("./") || spec.startsWith("../"))) return null;
              Path target = Path.of(from).resolveSibling(spec).normalize();
              return target.startsWith(root)
                      && (target.toString().endsWith(".js")
                          || target
                              .getFileName()
                              .toString()
                              .matches(".*_FIXTURE[.](json|bin|txt|png)")
                          || target.toString().endsWith("_FIXTURE"))
                  ? target.toString()
                  : null;
            }

            public byte[] bytes(String id) {
              try {
                var path = Path.of(id).toRealPath();
                return path.startsWith(root.toRealPath()) ? Files.readAllBytes(path) : null;
              } catch (java.io.IOException e) {
                return null;
              }
            }

            public String source(String id) {
              if (id.equals(file.toString())) return source;
              try {
                if (profile != null) {
                  String replacement =
                      profile.lookup(
                          "test/"
                              + root.relativize(Path.of(id))
                                  .toString()
                                  .replace(java.io.File.separatorChar, '/'));
                  if (replacement != null) return replacement;
                }
                var path = Path.of(id).toRealPath();
                return path.startsWith(root.toRealPath()) ? Files.readString(path) : null;
              } catch (java.io.IOException e) {
                return null;
              }
            }
          };
      if (module) realm.runModule(file.toString(), resolver);
      else realm.run(script, file.toString(), resolver);

      if (async) {
        realm.drainJobs();
        if (signals.isEmpty()) return "async-incomplete";
        if (!signals.equals(List.of("Test262:AsyncTestComplete"))) return "fail";
      }
      return phase == null ? "harness-pass" : "fail";
    } catch (Engine.Error e) {
      if (e.origin == Engine.Error.Origin.LINKAGE
          && "resolution".equals(phase)
          && e.kind.equals(negative.get("type"))) return verified(e, evidence);
      if (e.kind.equals("ResolutionError")) return "resolution-error";
      if ("runtime".equals(phase)
          && harnessErrorPrototype != null
          && e.kind.equals("Throw")
          && e.thrown instanceof Engine.Obj obj
          && obj.prototype == harnessErrorPrototype)
        return verified(
            new Engine.Error(
                "Test262Error", "Harness error instance", Engine.Error.Origin.GUEST_ERROR),
            evidence);
      if (e.kind.equals("Throw")) return "fail";
      if (e.kind.equals("Cancelled")) return "limit";
      if (!"runtime".equals(phase) || !e.kind.equals(negative.get("type"))) return "runtime-error";
      return switch (e.origin) {
        case GLOBAL_DECLARATION, UNINITIALIZED, GUEST_ERROR -> verified(e, evidence);
        default -> "unverified-negative";
      };
    } catch (AssertionError e) {
      return "fail";
    }
  }

  public static void main(String[] args) throws Exception {
    var output = Path.of("build", args.length == 0 ? "suite.tsv" : args[0]);
    var profile = new StrictProfile();
    try (var out = Files.newBufferedWriter(output);
        var differences =
            Files.newBufferedWriter(output.resolveSibling(output.getFileName() + ".profile.tsv"));
        var verified =
            Files.newBufferedWriter(output.resolveSibling(output.getFileName() + ".negative.tsv"));
        var files = Files.walk(root)) {
      for (var file :
          files
              .filter(f -> f.toString().endsWith(".js") && !f.toString().endsWith("_FIXTURE.js"))
              .sorted()
              .toList()) {
        String source = Files.readString(file);
        int start = source.indexOf("/*---"), end = source.indexOf("---*/", start + 5);
        if (start < 0 || end < 0) throw new IllegalArgumentException(file.toString());
        Map<String, Object> meta = yaml.load(source.substring(start + 5, end));
        List<?> flags = (List<?>) meta.getOrDefault("flags", List.of());
        var modes =
            flags.contains("module")
                ? List.of("module")
                : flags.contains("raw")
                    ? List.of("raw")
                    : flags.contains("onlyStrict")
                        ? List.of("strict")
                        : flags.contains("noStrict")
                            ? List.of("default")
                            : List.of("default", "strict");
        for (String mode : modes) {
          var variant =
              new StrictProfile.Variant(
                  root.relativize(file).toString().replace(java.io.File.separatorChar, '/'), mode);
          var original =
              mode.equals("strict") || mode.equals("module") ? profile.new Run(false) : null;
          String input = mode.equals("strict") ? "'use strict';\n" + source : source;
          String status;
          StringBuilder evidence = meta.containsKey("negative") ? new StringBuilder() : null;
          try {
            status = run(input, meta, flags, file, evidence, original);
          } catch (RuntimeException | StackOverflowError e) {
            status = "runner-" + e.getClass().getSimpleName();
          }
          if (status.equals("harness-pass") && meta.get("negative") instanceof Map<?, ?> negative)
            verified.write(
                root.relativize(file)
                    + "\t"
                    + mode
                    + "\t"
                    + negative.get("phase")
                    + "\t"
                    + negative.get("type")
                    + "\t"
                    + evidence
                    + "\n");
          out.write(variant.path() + "\t" + mode + "\t" + status + "\n");
          if (original == null) continue;
          String prefix = variant.path() + "\t" + mode + "\t" + status + "\t";
          if (profile.exclusions.containsKey(variant)) {
            profile.seen.add(variant);
            differences.write(prefix + "excluded\t" + profile.exclusions.get(variant) + "\n");
          } else if (!original.used.isEmpty()) {
            var shadow = profile.new Run(true);
            String actual = run(input, meta, flags, file, null, shadow);
            differences.write(prefix + actual + "\t" + String.join(",", shadow.used) + "\n");
          }
        }
      }
    }
    if (!profile.seen.equals(profile.exclusions.keySet()))
      throw new IllegalStateException("Review missing excluded variants");
  }
}
