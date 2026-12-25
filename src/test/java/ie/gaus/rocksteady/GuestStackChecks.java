package ie.gaus.rocksteady;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ie.gaus.rocksteady.nativeapi.NativeModule;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;

final class GuestStackChecks {
  private static void fileError(Path file, String first, String last, String token, String kind)
      throws IOException {
    Files.writeString(file, first + last);
    var realm = Realm.builder().captureStack().build();
    var frame =
        new JsFrame(
            file.toRealPath().toString(), "", first.isEmpty() ? 1 : 2, last.indexOf(token) + 1);
    assertThatThrownBy(() -> realm.await(realm.runtime.scripts.run(file)))
        .isInstanceOfSatisfying(
            JsException.class,
            e -> {
              assertThat(e.kind().jsName()).isEqualTo(kind);
              assertThat(e.frames()).isEqualTo(List.of(frame));
            });
  }

  @Test
  void files() throws IOException {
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

  @Test
  void largeSource() {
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
      assertThat(realm.run(Engine.compile(header + last, id))).isEqualTo(1d);
      assertThat(seen).isEqualTo(List.of(new JsFrame(id, "", 6, last.indexOf('(') + 1)));
      seen.clear();
    }
  }

  @Test
  void stackTraces() throws IOException {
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
    assertThat(realm.runCommand("const location = 4; location", "one")).isEqualTo(4d);
    // A trace does not ask the object of a with statement for names.
    assertThat(
            realm.runCommand(
                "var p = Proxy.revocable({}, {}); p.revoke();"
                    + " try { (function () { with (p.proxy) { (attr); } })(); }"
                    + " catch (e) { e.name }",
                "with"))
        .isEqualTo("TypeError");
    assertThat(realm.runCommand("reenter(function inner(){\n location();\n return 3;\n});", "two"))
        .isEqualTo(3d);
    assertThat(seen)
        .isEqualTo(List.of(new JsFrame("two", "inner", 2, 10), new JsFrame("two", "", 1, 8)));
    assertThat(ctx.stackTrace()).isEqualTo(List.of());
    assertThatThrownBy(() -> realm.requireMain("entry.js").exports())
        .isInstanceOfSatisfying(
            JsException.class,
            e -> {
              assertThat(e.thrownValue()).isEqualTo("broken");
              assertThat(e.frames().stream().map(JsFrame::source).toList())
                  .isEqualTo(List.of("lib.js", "lib.js", "entry.js"));
              assertThat(e.frames().stream().map(JsFrame::line).toList())
                  .isEqualTo(List.of(2, 4, 2));
              assertThat(e.frames().stream().map(JsFrame::function).toList())
                  .isEqualTo(List.of("fail", "wrapper", ""));
            });
    assertThat(ctx.stackTrace()).isEqualTo(List.of());
    assertThatThrownBy(() -> realm.requireMain("syntax.js").exports())
        .isInstanceOfSatisfying(
            JsException.class,
            e -> {
              assertThat(e.detail().endsWith("at offset 16")).isTrue();
              assertThat(e.frames().getFirst().source()).isEqualTo("syntax.js");
              assertThat(e.frames().getFirst().line()).isEqualTo(2);
            });
    assertThatThrownBy(() -> realm.runModule("importer.mjs"))
        .isInstanceOfSatisfying(
            JsException.class,
            e -> {
              assertThat(e.kind().jsName()).isEqualTo("SyntaxError");
              assertThat(e.frames()).isEqualTo(List.of(new JsFrame("./broken.mts", "", 3, 1)));
            });
    assertThatThrownBy(() -> realm.callExport(realm.runModule("module.mjs"), "go"))
        .isInstanceOfSatisfying(
            JsException.class,
            e -> {
              assertThat(e.frames().getFirst().source()).isEqualTo("module.mjs");
              assertThat(e.frames().getFirst().line()).isEqualTo(2);
            });
    assertThatThrownBy(
            () ->
                realm.await(realm.runCommand("Promise.reject(\n new Error('broken')\n)", "async")))
        .isInstanceOfSatisfying(
            JsException.class,
            e -> {
              assertThat(e.getMessage()).isEqualTo("Error: broken");
              assertThat(e.detail()).isEqualTo("broken");
              assertThat(Engine.display(e.thrownValue())).isEqualTo("Error: broken");
              assertThat(ctx.stackTrace(e.thrownValue()))
                  .isEqualTo(List.of(new JsFrame("async", "", 2, 11)));
              assertThat(e.frames()).isEqualTo(ctx.stackTrace(e.thrownValue()));
            });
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
    assertThat(ctx.stackTrace(error).getFirst().source()).isEqualTo("hostile");
    assertThat(Engine.display(error)).isEqualTo("TypeError: x");
    realm.runCommand("Object.defineProperty(problem, 'message', {get: unexpected})", "accessor");
    assertThat(Engine.display(error)).isEqualTo("TypeError");
    assertThatThrownBy(() -> realm.runCommand("throw problem", "rethrow"))
        .isInstanceOfSatisfying(
            JsException.class,
            e -> {
              assertThat(e.detail()).isEqualTo("");
              assertThat(e.thrownValue()).isEqualTo(error);
            });
    assertThat(Engine.display(realm.runCommand("new Proxy(problem, {get: unexpected})", "proxy")))
        .isEqualTo("[object Object]");
    assertThat(realm.runCommand("reads", "checked")).isEqualTo(0d);
    assertThat(ctx.stackTrace(null)).isEqualTo(List.of());
    var plain = new Realm();
    assertThatThrownBy(() -> plain.run(Engine.compile("throw null")))
        .isInstanceOfSatisfying(
            JsException.class, e -> assertThat(e.frames()).isEqualTo(List.of()));
  }
}
