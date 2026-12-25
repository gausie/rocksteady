package ie.gaus.rocksteady;

import static ie.gaus.rocksteady.internal.runtime.Values.string;

import ie.gaus.rocksteady.internal.binary.BinaryData;
import ie.gaus.rocksteady.internal.compiler.ScriptCompiler;
import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.runtime.GuestException;
import ie.gaus.rocksteady.internal.runtime.OptionalLibraries;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import org.yaml.snakeyaml.*;
import org.yaml.snakeyaml.constructor.SafeConstructor;

public class Suite {
  // Intentional unbound reads in the pinned suite. Require the reviewed source,
  // runtime origin, name and final expression position. A missing host API alone
  // cannot verify a negative. No test source or execution is changed.
  private static final Map<String, String> UNBOUND_READS =
      Map.of(
          // scope-lex-async-function
          "25d11ec08186a5a53dc82a5052f9aa6e133eb41c823a60a097639d2b68fe19fe", "x",
          // scope-lex-async-generator
          "b361695fb018c615d5217dd7450172c07ecc6553ed71eedee8aaa1b3ac4d0de3", "x",
          // scope-lex-class
          "3da01e5a061f44474d902323e84c09c24890a345fa6111ee059490971554e750", "x",
          // scope-lex-const
          "0b63e6c2a19e1b2e86c04c1ff4bfe672a8aa2492da5d74ed6193d2bbcec37421", "x",
          // scope-lex-generator
          "5f9e788499904e165eb5c9c88ec5097553267d053e2efc974220f480c4ce90fb", "x",
          // scope-lex-let
          "5488eb40e784086d64aaa30ce8944892ef65f1da2d898c17e54550205417d4c2", "f",
          // eval-export-dflt-expr-err-get-value
          "6a769f4a6507a092bc2f898a3555567796e66e93d4ddc0a7fe9d3240a5df492d", "unresolvable");

  private static boolean reviewedRead(String source, GuestException error) {
    String raw = source.startsWith("'use strict';\n") ? source.substring(14) : source;
    try {
      String digest =
          HexFormat.of()
              .formatHex(
                  java.security.MessageDigest.getInstance("SHA-256")
                      .digest(raw.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
      String name = UNBOUND_READS.get(digest);
      return name != null
          && error
              .getMessage()
              .equals(
                  "ReferenceError: Unknown "
                      + name
                      + " at offset "
                      + source.lastIndexOf(name + ";"));
    } catch (java.security.NoSuchAlgorithmException impossible) {
      throw new AssertionError(impossible);
    }
  }

  private static final Path checkout = Path.of(System.getProperty("rocksteady.test262", "test262"));
  static final Path root = checkout.resolve("test");
  static final Yaml yaml = new Yaml(new SafeConstructor(new LoaderOptions()));

  private static final Map<String, Optional<CompiledScript>> harness = new ConcurrentHashMap<>();

  static CompiledScript include(String name) {
    return harness
        .computeIfAbsent(
            name,
            key -> {
              try {
                String source = Files.readString(checkout.resolve(Path.of("harness", key)));
                return Optional.of(Engine.compile(source));
              } catch (GuestException e) {
                return Optional.empty();
              } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
              }
            })
        .orElseThrow(() -> new GuestException("SyntaxError", "Unsupported include " + name));
  }

  static void setup(Realm realm) {
    realm.run(include("assert.js"));
    realm.run(include("sta.js"));
  }

  static String run(String source, Map<String, Object> meta, List<?> flags) {
    return run(source, meta, flags, root.resolve("entry.js"), null);
  }

  private static String verified(GuestException error, StringBuilder evidence) {
    return verified(error.origin, error.getMessage(), evidence);
  }

  private static String verified(
      GuestException.Origin origin, String message, StringBuilder evidence) {
    if (evidence != null)
      evidence
          .append(origin)
          .append('\t')
          .append(message.replaceAll("[\\p{Cntrl}\\p{Zl}\\p{Zp}]", " "));
    return "harness-pass";
  }

  static String run(
      String source, Map<String, Object> meta, List<?> flags, Path file, StringBuilder evidence) {
    Map<?, ?> negative = (Map<?, ?>) meta.getOrDefault("negative", Map.of());
    Object phase = negative.get("phase");
    boolean module = flags.contains("module");
    CompiledScript script;
    try {
      if (module) {
        new ScriptCompiler(source).module();
        script = null;
      } else script = Engine.compile(source);
    } catch (GuestException e) {
      if ("parse".equals(phase) && e.kind().jsName().equals(negative.get("type")))
        return e.origin == GuestException.Origin.EARLY
            ? verified(e, evidence)
            : "unverified-negative";
      return "compile-error";
    }
    if ("parse".equals(phase)) return "fail";
    boolean async = flags.contains("async");
    var signals = new ArrayList<String>();
    var execution =
        Boolean.getBoolean("rocksteady.eager") ? ExecutionMode.EAGER : ExecutionMode.TIERED;
    var builder =
        Realm.builder()
            .stepCounting(Agents.stepCounting())
            .budget(stepBudget(file, meta))
            .execution(execution);
    // A run with stack capture tests the positions that come from the JVM stack.
    if (Boolean.getBoolean("rocksteady.stacks")) builder.captureStack();
    var realm = builder.build();
    boolean agentTest =
        meta.get("includes") instanceof List<?> deps && deps.contains("atomicsHelper.js")
            || source.contains("$262.agent");
    try (Agents agents = agentTest ? new Agents(execution) : null) {
      realm.runtime.hostBridge.namespaceWithAgent(
          "$262",
          Map.of(
              "evalScript",
              a -> realm.run(Engine.compile(string(a.length == 0 ? Engine.UNDEFINED : a[0]))),
              "gc",
              a -> {
                System.gc();
                return Engine.UNDEFINED;
              },
              "createRealm",
              a -> realm.runtime.createRelatedRealm(),
              "detachArrayBuffer",
              a -> {
                if (a.length == 0) throw new GuestException("TypeError", "Missing buffer");
                return BinaryData.detach(a[0]);
              }),
          agents == null ? null : agents.install(realm));
      realm.runtime.hostBridge.export(
          "print",
          a -> {
            if (a.length > 0 && a[0] instanceof String msg && msg.startsWith("Test262:AsyncTest"))
              signals.add(msg);
            return Engine.UNDEFINED;
          });
      if (flags.contains("CanBlockIsFalse")) realm.runtime.blockDeadline = 0;
      else if (agents == null && flags.contains("CanBlockIsTrue"))
        realm.runtime.blockDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
      Object harnessErrorPrototype = null;
      if (!flags.contains("raw")) {
        setup(realm);
        if ("Test262Error".equals(negative.get("type")))
          harnessErrorPrototype = realm.run(Engine.compile("Test262Error.prototype"));
        if (async) realm.run(include("doneprintHandle.js"));
        try {
          for (Object name : (List<?>) meta.getOrDefault("includes", List.of()))
            realm.run(include(name.toString()));
        } catch (GuestException e) {
          return "unsupported-harness";
        }
      }
      try {
        ModuleResolver resolver =
            new ModuleResolver() {
              public boolean hasSourceObject(String id) {
                return id.equals("<module source>");
              }

              public String resolve(String from, String spec) {
                if (hasSourceObject(spec)) return spec;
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
                  var path = Path.of(id).toRealPath();
                  return path.startsWith(root.toRealPath()) ? Files.readString(path) : null;
                } catch (java.io.IOException e) {
                  return null;
                }
              }
            };
        if (module) realm.runModule(file.toString(), resolver);
        else
          realm.runtime.scripts.run(script.code, script.dynamicImport, file.toString(), resolver);

        if (async) {
          if (agents == null) realm.drainJobs();
          else agents.drain(realm, signals);
          if (signals.isEmpty()) return "async-incomplete";
          if (!signals.equals(List.of("Test262:AsyncTestComplete"))) return "fail";
        }
        if (agents != null) agents.check();
        return phase == null ? "harness-pass" : "fail";
      } catch (GuestException e) {
        if (e.origin == GuestException.Origin.LINKAGE
            && "resolution".equals(phase)
            && e.kind().jsName().equals(negative.get("type"))) return verified(e, evidence);
        if (e.kind() == JsException.Kind.RESOLUTION) return "resolution-error";
        if ("runtime".equals(phase)
            && harnessErrorPrototype != null
            && e.kind() == JsException.Kind.THROWN
            && e.thrown instanceof JsObject obj
            && obj.prototype == harnessErrorPrototype)
          return verified(
              GuestException.Origin.GUEST_ERROR, "Test262Error: Harness error instance", evidence);
        if (e.kind() == JsException.Kind.THROWN) return "fail";
        if (e.kind() == JsException.Kind.CANCELLED) return "limit";
        if (!"runtime".equals(phase) || !e.kind().jsName().equals(negative.get("type")))
          return "runtime-error";
        return switch (e.origin) {
          case UNBOUND_READ ->
              reviewedRead(source, e) ? verified(e, evidence) : "unverified-negative";
          case EARLY, UNBOUND_WRITE, GLOBAL_DECLARATION, UNINITIALIZED, GUEST_ERROR ->
              verified(e, evidence);
          default -> "unverified-negative";
        };
      } catch (AssertionError e) {
        return "fail";
      }
    }
  }

  // Large numeric sweeps and combinatorial stress suites can exhaust a normal
  // evaluation budget before their assertions run. Keep host defaults unchanged.
  private static long stepBudget(Path file, Map<String, Object> meta) {
    // SameValue checks the sign of every zero offset. In UTC the largest DST sweeps
    // spend about 108 million steps, compared with 98 million in Los Angeles.
    if (meta.get("includes") instanceof List<?> helpers
        && helpers.contains("sm/non262-Date-shell.js")) return 120_000_000;
    if (file.startsWith(root.resolve("staging/sm/TypedArray"))) return 250_000_000;
    // Spins on Date.now() for 100 ms, so its step count grows with engine speed.
    if (file.endsWith("dynamic-import/await-import-evaluation.js")) return 2_000_000_000;
    if (largeUnicodeInput(meta)
        || file.startsWith(root.resolve("built-ins/TypedArray"))
        || file.startsWith(root.resolve("built-ins/decodeURI"))
        || file.startsWith(root.resolve("built-ins/decodeURIComponent"))
        || file.startsWith(root.resolve("staging/sm/Date"))
        || file.startsWith(root.resolve("staging/sm/Array"))) return 100_000_000;
    return 20_000_000;
  }

  private static boolean largeUnicodeInput(Map<String, Object> meta) {
    return meta.get("includes") instanceof List<?> includes && includes.contains("regExpUtils.js");
  }

  // Independent Unicode scans and Atomics tests run concurrently. Emit both logs in
  // original traversal order, with bounded lookahead even for very long cases.
  private static final class Rows {
    StringBuilder out = new StringBuilder(), verified = new StringBuilder();

    void write(java.io.Writer results, java.io.Writer evidence) throws java.io.IOException {
      results.append(out);
      evidence.append(verified);
    }

    void evaluate(
        String path,
        Path file,
        String mode,
        String source,
        Map<String, Object> meta,
        List<?> flags) {
      String input = mode.equals("strict") ? "'use strict';\n" + source : source;
      String status;
      StringBuilder evidence = meta.containsKey("negative") ? new StringBuilder() : null;
      try {
        status = run(input, meta, flags, file, evidence);
      } catch (RuntimeException | StackOverflowError e) {
        status = "runner-" + e.getClass().getSimpleName();
      }
      if (status.equals("harness-pass") && meta.get("negative") instanceof Map<?, ?> negative)
        verified.append(
            path
                + "\t"
                + mode
                + "\t"
                + negative.get("phase")
                + "\t"
                + negative.get("type")
                + "\t"
                + evidence
                + "\n");
      out.append(path + "\t" + mode + "\t" + status + "\n");
    }
  }

  public static void main(String[] args) throws Exception {
    var output = Path.of("build", args.length == 0 ? "suite.tsv" : args[0]);
    var pending = new ArrayDeque<FutureTask<Rows>>();
    try (var workers =
            Executors.newFixedThreadPool(Math.min(6, Runtime.getRuntime().availableProcessors()));
        var out = Files.newBufferedWriter(output);
        var verified =
            Files.newBufferedWriter(output.resolveSibling(output.getFileName() + ".negative.tsv"));
        var optional =
            args.length == 2 && args[1].equals("--reduced")
                ? Files.newBufferedWriter(
                    output.resolveSibling(output.getFileName() + ".optional.tsv"))
                : null;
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
        String path = root.relativize(file).toString().replace(java.io.File.separatorChar, '/');
        // Record the reasons a result may differ. Always execute every variant.
        if (optional != null) {
          if (OptionalLibraries.INTL == null && path.startsWith("intl402/"))
            optional.write(path + "\tIntl\n");
          if (OptionalLibraries.TEMPORAL == null
              && meta.get("features") instanceof List<?> features
              && features.contains("Temporal")) optional.write(path + "\tTemporal\n");
        }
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
          var task =
              new FutureTask<Rows>(
                  () -> {
                    Rows rows = new Rows();
                    rows.evaluate(path, file, mode, source, meta, flags);
                    return rows;
                  });
          if (largeUnicodeInput(meta)
              || file.startsWith(root.resolve("built-ins/Atomics"))
              || file.startsWith(root.resolve("staging/sm/Date"))
              || file.startsWith(root.resolve("built-ins/decodeURI"))
              || file.startsWith(root.resolve("built-ins/decodeURIComponent")))
            workers.execute(task);
          else task.run();
          pending.addLast(task);
          if (pending.size() >= 24) pending.removeFirst().get().write(out, verified);
        }
      }
      while (!pending.isEmpty()) pending.removeFirst().get().write(out, verified);
    }
  }
}
