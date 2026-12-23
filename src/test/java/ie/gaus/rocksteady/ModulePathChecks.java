package ie.gaus.rocksteady;

import static ie.gaus.rocksteady.Checks.eq;
import static ie.gaus.rocksteady.Checks.fails;

import ie.gaus.rocksteady.nativeapi.NativeModule;
import java.io.*;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.*;
import java.util.*;

final class ModulePathChecks {
  static void run() throws Exception {
    Path tmp = Files.createTempDirectory("module-roots").toRealPath();
    try (var loader = new URLClassLoader(new URL[] {tmp.toUri().toURL()}, null)) {
      var root = Files.createDirectories(tmp.resolve("files"));
      var sub = Files.createDirectories(root.resolve("sub"));
      var cp = Files.createDirectories(tmp.resolve("shared"));
      Files.writeString(
          cp.resolve("lib.ts"), "import {v} from './dep.js';export const amount:number=v+1;");
      Files.writeString(cp.resolve("dep.js"), "export const v=10;");
      Files.writeString(root.resolve("dep.js"), "throw new Error('wrong base');");
      Files.writeString(
          root.resolve("util.ts"), "export const ref={};export const url=import.meta.url;");
      Files.writeString(root.resolve("data.json"), "{\"x\":7}");
      Files.writeString(root.resolve("word.txt"), "café");
      Files.write(root.resolve("bin"), new byte[] {0, -1});
      Files.writeString(
          sub.resolve("main.ts"),
          """
        import {ref as a, url} from '@util';
        import {ref as b} from '../util.ts';
        import {amount} from 'lib.ts';
        import data from '../data.json' with {type:'json'};
        import text from '../word.txt' with {type:'text'};
        import buf from '../bin' with {type:'bytes'};
        import {next} from '@counter';
        import {base} from 'direct';
        export const result: number = amount+data.x+base+next();
        export const same = a===b;
        export const path=url;
        export const word=text;
        export const byteValue=buf[1];
        export const later=()=>import('../util.ts').then(m=>record(m.ref===a));
        """);
      var decisions = new ArrayList<String>();
      int[] factories = {0};
      var direct = NativeModule.builder().constant("base", 23).build();
      var modules =
          ModuleResolver.builder()
              .directory(root)
              .classpath(loader, "/shared")
              .alias("@util", "tools")
              .alias("tools", "./util.ts")
              .alias("@counter", "counter")
              .nativeModule("direct", direct)
              .nativeModule(
                  "counter",
                  ctx -> {
                    factories[0]++;
                    int[] state = {0};
                    return NativeModule.builder()
                        .function("next", 0, (c, args) -> ++state[0])
                        .build();
                  })
              .allow(
                  (req, id) -> {
                    decisions.add(req.specifier() + "=" + id);
                    return true;
                  })
              .build();
      var builder = Realm.builder().modules(modules);
      var a = builder.build();
      var b = builder.build();
      eq(0, factories[0]);
      var observations = new ArrayList<Object>();
      a.function("record", (context, args) -> observations.add(args.get(0)));
      var first = a.runModule("sub/main.ts");
      eq(true, first.get("same"));
      eq(root.resolve("util.ts").toString(), first.get("path"));
      eq("café", first.get("word"));
      eq(255d, first.get("byteValue"));
      eq(42d, first.get("result"));
      eq(43d, a.runModule("sub/main.ts").get("result"));
      eq(1, factories[0]);
      eq(42d, b.runModule("sub/main.ts").get("result"));
      eq(2, factories[0]);
      eq(true, decisions.contains("@util=" + root.resolve("util.ts")));
      eq(true, decisions.contains("./dep.js=classpath:/shared/dep.js"));
      a.call(first.get("later"));
      a.drainJobs();
      eq(List.of(true), observations);
      Files.writeString(cp.resolve("dep.js"), "export const v=11;");
      eq(45d, a.runModule("sub/main.ts").get("result"));
      a.run(Engine.compile("import('lib.ts').then(m=>record(m.amount));"));
      a.drainJobs();
      eq(List.of(true, 12d), observations);

      var outside = Files.writeString(tmp.resolve("outside.js"), "export const secret=99;");
      Files.createSymbolicLink(root.resolve("link.js"), outside);
      Files.createSymbolicLink(root.resolve("escape"), cp);
      Files.createSymbolicLink(root.resolve("dangling"), tmp.resolve("missing"));
      Files.createSymbolicLink(cp.resolve("link.js"), outside);
      var filesystem =
          Realm.builder()
              .modules(
                  ModuleResolver.builder()
                      .directory(root)
                      .custom(
                          req -> {
                            throw new AssertionError("Escaping request fell through");
                          })
                      .build())
              .build();
      for (String name :
          List.of(
              "../outside.js",
              outside.toString(),
              "link.js",
              "escape/missing.js",
              "dangling",
              "sub/../../outside.js",
              "..\\outside.js")) fails("ResolutionError", () -> filesystem.runModule(name));
      var classpath =
          Realm.builder()
              .modules(ModuleResolver.builder().classpath(loader, "shared").build())
              .build();
      for (String name : List.of("../outside.js", "/outside.js", "link.js", "%2e%2e/outside.js"))
        fails("ResolutionError", () -> classpath.runModule(name));
      Files.writeString(root.resolve("escape.ts"), "import '../../outside.js';");
      fails("ResolutionError", () -> filesystem.runModule("escape.ts"));
      // The policy runs after resolving the real path and before opening it.
      Path swap = Files.writeString(root.resolve("swap.js"), "export const v=1;");
      var guarded =
          Realm.builder()
              .modules(
                  ModuleResolver.builder()
                      .directory(root)
                      .allow(
                          (req, id) -> {
                            try {
                              Files.delete(swap);
                              Files.createSymbolicLink(swap, outside);
                            } catch (IOException e) {
                              throw new AssertionError(e);
                            }
                            return true;
                          })
                      .build())
              .build();
      fails("ResolutionError", () -> guarded.runModule("swap.js"));
      fileEntry(root, outside);
      packed(tmp);
    } finally {
      try (var entries = Files.walk(tmp)) {
        for (var entry : entries.sorted(Comparator.reverseOrder()).toList()) Files.delete(entry);
      }
    }
    factories();
  }

  private static void fileEntry(Path root, Path outside) throws IOException {
    var decisions = new ArrayList<String>();
    var deny =
        Realm.builder()
            .modules(
                ModuleResolver.builder()
                    .allow(
                        (request, id) -> {
                          decisions.add(id);
                          return false;
                        })
                    .build())
            .build();
    for (String name : List.of("denied.js", "denied.mjs", "denied.ts", "denied.mts")) {
      var invalid = Files.write(root.resolve(name), new byte[] {-1});
      deniedFile(deny, invalid);
      eq(List.of(invalid.toString()), decisions);
      decisions.clear();
    }
    var allow =
        Realm.builder()
            .modules(
                ModuleResolver.builder()
                    .allow(
                        (request, id) -> {
                          decisions.add(id);
                          return true;
                        })
                    .build())
            .build();
    var script = Files.writeString(root.resolve("plain.ts"), "const value: number = 42; value;");
    eq(42d, allow.runtime.scripts.run(script));
    eq(List.of(script.toString()), decisions);
    decisions.clear();
    var entry =
        Files.writeString(root.resolve("entry.js"), "import {x} from './component.js'; record(x);");
    var dep = Files.writeString(root.resolve("component.js"), "export const x=42;");
    var events = new ArrayList<Object>();
    allow.function("record", (context, args) -> events.add(args.get(0)));
    eq(Engine.UNDEFINED, allow.runtime.scripts.run(entry));
    eq(List.of(42d), events);
    eq(List.of(entry.toString(), dep.toString()), decisions);

    for (Path replace : List.of(dep, entry)) {
      var swap =
          Realm.builder()
              .modules(
                  ModuleResolver.builder()
                      .allow(
                          (request, id) -> {
                            if (id.equals(replace.toString())) {
                              try {
                                Files.delete(replace);
                                Files.createSymbolicLink(replace, outside);
                              } catch (IOException e) {
                                throw new AssertionError(e);
                              }
                            }
                            return true;
                          })
                      .build())
              .build();
      deniedFile(swap, entry);
    }
  }

  private static void deniedFile(Realm realm, Path path) {
    fails(
        "ResolutionError",
        () -> {
          try {
            realm.runtime.scripts.run(path);
          } catch (IOException e) {
            throw new AssertionError("Read file before authorization", e);
          }
        });
  }

  private static void packed(Path root) throws IOException {
    Path archive = root.resolve("modules.jar");
    try (var jar = new java.util.jar.JarOutputStream(Files.newOutputStream(archive))) {
      for (var file :
          Map.of(
                  "src/start.mjs",
                  "export {x} from './other.ts';",
                  "src/other.ts",
                  "export const x: number = 7;")
              .entrySet()) {
        jar.putNextEntry(new java.util.jar.JarEntry(file.getKey()));
        jar.write(file.getValue().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        jar.closeEntry();
      }
    }
    try (var loader = new URLClassLoader(new URL[] {archive.toUri().toURL()}, null)) {
      var modules = ModuleResolver.builder().classpath(loader, "src").build();
      eq(7d, Realm.builder().modules(modules).build().runModule("start.mjs").get("x"));
    }
  }

  private static void factories() {
    int[] attempts = {0};
    var resolver =
        ModuleResolver.builder()
            .nativeModule(
                "blocked",
                ctx -> {
                  throw new AssertionError("Unauthorized factory");
                })
            .nativeModule(
                "factory",
                ctx -> {
                  if (attempts[0]++ == 0) throw new IOException("private");
                  return NativeModule.builder().constant("ok", true).build();
                })
            .allow((req, id) -> !id.equals("blocked"))
            .build();
    var realm = Realm.builder().modules(resolver).build();
    fails("ResolutionError", () -> realm.runModule("blocked"));
    fails("ResolutionError", () -> realm.runModule("blocked", id -> "export const v=1;"));
    fails("Error", () -> realm.runModule("factory"));
    eq(true, realm.runModule("factory").get("ok"));
    eq(true, realm.runModule("factory").get("ok"));
    eq(2, attempts[0]);
    try {
      ModuleResolver.builder().alias("x", "y").alias("y", "x").build();
      throw new AssertionError("Accepted cyclic aliases");
    } catch (IllegalArgumentException expected) {
    }
  }
}
