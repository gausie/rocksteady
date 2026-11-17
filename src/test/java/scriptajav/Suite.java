package scriptajav;

import java.nio.file.*;
import java.util.*;
import org.yaml.snakeyaml.*;
import org.yaml.snakeyaml.constructor.SafeConstructor;

public class Suite {
  static final Path root = Path.of("test262/test");
  static final Yaml yaml = new Yaml(new SafeConstructor(new LoaderOptions()));

  static String run(String source, Map<String, Object> meta, List<?> flags) {
    Map<?, ?> negative = (Map<?, ?>) meta.getOrDefault("negative", Map.of());
    Object phase = negative.get("phase");
    if (flags.contains("module")) return "unsupported-module";
    Engine.Script script;
    try {
      script = Engine.compile(source);
    } catch (Engine.Error e) {
      if ("parse".equals(phase) && e.kind.equals(negative.get("type")))
        return "unverified-negative";
      return "compile-error";
    }
    if ("parse".equals(phase)) return "fail";
    if (flags.contains("async")) return "unsupported-async";
    var realm = new Engine.Realm(100000);
    if (!flags.contains("raw")) {
      for (String kind : List.of("TypeError", "ReferenceError", "SyntaxError", "RangeError"))
        realm.export(kind, a -> kind);
      realm.namespace(
          "assert",
          Map.of(
              "throws",
                  a -> {
                    String kind = (String) ((Engine.Host) a[0]).invoke();
                    Checks.fails(kind, () -> realm.call(a[1]));
                    return Engine.UNDEFINED;
                  },
              "sameValue",
                  a -> {
                    Checks.eq(a[0], a[1]);
                    return Engine.UNDEFINED;
                  },
              "notSameValue",
                  a -> {
                    if (Objects.equals(a[0], a[1])) throw new AssertionError();
                    return Engine.UNDEFINED;
                  }));
      try {
        for (Object include : (List<?>) meta.getOrDefault("includes", List.of()))
          realm.run(
              Engine.compile(Files.readString(Path.of("test262/harness", include.toString()))));
      } catch (Exception e) {
        return "unsupported-harness";
      }
    }
    try {
      realm.run(script);
      return phase == null ? "proxy-pass" : "fail";
    } catch (Engine.Error e) {
      if (e.kind.equals("Cancelled")) return "limit";
      return "runtime".equals(phase) && e.kind.equals(negative.get("type"))
          ? "unverified-negative"
          : "runtime-error";
    } catch (AssertionError e) {
      return "fail";
    }
  }

  public static void main(String[] args) throws Exception {
    var output = Path.of("build/suite.tsv");
    try (var out = Files.newBufferedWriter(output);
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
          String status;
          try {
            status = run(mode.equals("strict") ? "'use strict';\n" + source : source, meta, flags);
          } catch (RuntimeException | StackOverflowError e) {
            status = "runner-" + e.getClass().getSimpleName();
          }
          out.write(root.relativize(file) + "\t" + mode + "\t" + status + "\n");
        }
      }
    }
  }
}
