package ie.gaus.rocksteady;

import static ie.gaus.rocksteady.Checks.eq;

import ie.gaus.rocksteady.nativeapi.NativeModule;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;

final class GuestStackChecks {
  private static void fileError(Path file, String first, String last, String token, String kind)
      throws IOException {
    Files.writeString(file, first + last);
    var realm = Realm.builder().captureStack().build();
    try {
      realm.await(realm.runtime.scripts.run(file));
      throw new AssertionError("Expected " + kind);
    } catch (JsException e) {
      eq(kind, e.kind().jsName());
      eq(
          List.of(
              new JsFrame(
                  file.toRealPath().toString(),
                  "",
                  first.isEmpty() ? 1 : 2,
                  last.indexOf(token) + 1)),
          e.frames());
    }
  }

  private static void files() throws IOException {
    Path file = Files.createTempFile("rocksteady-trace-", ".ts");
    try {
      fileError(file, "", "'unterminated", "'", "SyntaxError");
      fileError(
          file, "interface Box { value: number }\r\n", "const x: Box = ;", ";", "SyntaxError");
      String header = "type Box = { price: number };\u2028";
      String declaration = "const face: string = '😀'; const box: Box = null; ";
      fileError(file, header, declaration + "box!.price;", "price", "TypeError");
      fileError(file, header, declaration + "box!['price'];", "[", "TypeError");
      fileError(file, header, declaration + "box!.price = 5;", "price", "TypeError");
      fileError(file, header, declaration + "absent + 2;", "absent", "ReferenceError");
      fileError(file, header, declaration + "absent = 2;", "absent", "ReferenceError");
      fileError(file, header, declaration + "1n + 2;", "+", "TypeError");
      fileError(file, header, declaration + "+1n;", "+", "TypeError");
      fileError(
          file,
          header,
          declaration + "Promise.reject(new Error('rejected'));",
          "('rejected'",
          "Error");
    } finally {
      Files.deleteIfExists(file);
    }
  }

  private static void largeSource() {
    // CR and LF straddle a checkpoint. The next two blocks include both Unicode separators.
    String header = "/*" + "x".repeat(4093) + "\r\n" + "x".repeat(4094) + "\u2028\u2029\r\n\r";
    String last = "*/'😀'; here();";
    var seen = new ArrayList<JsFrame>();
    var api =
        NativeModule.builder()
            .function(
                "here",
                (c, args) -> {
                  seen.addAll(c.stackTrace());
                  return 1;
                })
            .build();
    for (String id : List.of("first.js", "second.js")) {
      var realm = Realm.builder().captureStack().build();
      realm.nativeGlobals(api);
      eq(1d, realm.run(Engine.compile(header + last, id)));
      eq(List.of(new JsFrame(id, "", 6, last.indexOf('(') + 1)), seen);
      seen.clear();
    }
  }

  static void run() throws IOException {
    files();
    largeSource();
    var modules =
        Map.of(
            "entry.js", "const x = require('lib.js');\nx.run();",
            "lib.js",
                "function fail(){\r\n  throw 'broken';\r\n}\nexports.run = function wrapper() { fail(); };",
            "syntax.js", "// header\nconst ;",
            "importer.mjs", "import './broken.mts';",
            "./broken.mts", "// a dependency\nthrow\n5",
            "module.mjs", "export function go() {\n throw 5;\n}");
    var realm = Realm.builder().captureStack().modules(modules::get).commonJS().build();
    var ctx = realm.nativeContext();
    var seen = new ArrayList<JsFrame>();
    var api =
        NativeModule.builder()
            .function(
                "location",
                (c, a) -> {
                  seen.addAll(c.stackTrace());
                  return 3;
                })
            .function("reenter", (c, a) -> realm.call(a.get(0)))
            .build();
    realm.nativeGlobals(api);
    eq(4d, realm.runCommand("const location = 4; location", "one"));
    eq(3d, realm.runCommand("reenter(function inner(){\n location();\n return 3;\n});", "two"));
    eq(List.of(new JsFrame("two", "inner", 2, 10), new JsFrame("two", "", 1, 8)), seen);
    eq(List.of(), ctx.stackTrace());
    try {
      realm.requireMain("entry.js").exports();
      throw new AssertionError("missing throw");
    } catch (JsException e) {
      eq("broken", e.thrownValue());
      eq(
          List.of("lib.js", "lib.js", "entry.js"),
          e.frames().stream().map(JsFrame::source).toList());
      eq(List.of(2, 4, 2), e.frames().stream().map(JsFrame::line).toList());
      eq(List.of("fail", "wrapper", ""), e.frames().stream().map(JsFrame::function).toList());
    }
    eq(List.of(), ctx.stackTrace());
    try {
      realm.requireMain("syntax.js").exports();
      throw new AssertionError("missing syntax error");
    } catch (JsException e) {
      eq(true, e.detail().endsWith("at offset 16"));
      eq("syntax.js", e.frames().getFirst().source());
      eq(2, e.frames().getFirst().line());
    }
    try {
      realm.runModule("importer.mjs");
      throw new AssertionError("missing dependency syntax error");
    } catch (JsException e) {
      eq("SyntaxError", e.kind().jsName());
      eq(List.of(new JsFrame("./broken.mts", "", 3, 1)), e.frames());
    }
    try {
      realm.callExport(realm.runModule("module.mjs"), "go");
      throw new AssertionError("missing module error");
    } catch (JsException e) {
      eq("module.mjs", e.frames().getFirst().source());
      eq(2, e.frames().getFirst().line());
    }
    try {
      realm.await(realm.runCommand("Promise.reject(\n new Error('broken')\n)", "async"));
      throw new AssertionError("missing rejection");
    } catch (JsException e) {
      eq("Error: broken", e.getMessage());
      eq("broken", e.detail());
      eq("Error: broken", Engine.display(e.thrownValue()));
      eq(List.of(new JsFrame("async", "", 2, 11)), ctx.stackTrace(e.thrownValue()));
      eq(ctx.stackTrace(e.thrownValue()), e.frames());
    }
    var error =
        realm.runCommand(
            """
      globalThis.problem = new TypeError("x");
      globalThis.reads = 0;
      globalThis.unexpected = function() { reads++; throw 42; };
      problem.toString = unexpected;
      for (const key of ["name", "stack", Symbol.toPrimitive])
        Object.defineProperty(problem, key, {get: unexpected});
      problem
      """,
            "hostile");
    eq("hostile", ctx.stackTrace(error).getFirst().source());
    eq("TypeError: x", Engine.display(error));
    realm.runCommand("Object.defineProperty(problem, 'message', {get: unexpected})", "accessor");
    eq("TypeError", Engine.display(error));
    try {
      realm.runCommand("throw problem", "rethrow");
      throw new AssertionError("missing throw");
    } catch (JsException e) {
      eq("", e.detail());
      eq(error, e.thrownValue());
    }
    eq(
        "[object Object]",
        Engine.display(realm.runCommand("new Proxy(problem, {get: unexpected})", "proxy")));
    eq(0d, realm.runCommand("reads", "checked"));
    eq(List.of(), ctx.stackTrace(null));
    var plain = new Realm();
    try {
      plain.run(Engine.compile("throw null"));
      throw new AssertionError("missing throw");
    } catch (JsException e) {
      eq(List.of(), e.frames());
    }
  }
}
