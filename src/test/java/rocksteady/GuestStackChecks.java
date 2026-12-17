package rocksteady;

import static rocksteady.Checks.eq;

import java.util.*;
import rocksteady.nativeapi.NativeModule;

final class GuestStackChecks {
  static void run() {
    var modules =
        Map.of(
            "entry.js", "const x = require('lib.js');\nx.run();",
            "lib.js",
                "function fail(){\r\n  throw 'broken';\r\n}\nexports.run = function wrapper() { fail(); };",
            "syntax.js", "// header\nconst ;",
            "module.mjs", "export function go() {\n throw 5;\n}");
    var realm = Engine.realm().captureStack().modules(modules::get).commonJS().build();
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
    eq(4d, realm.evaluate("const location = 4; location", "one"));
    eq(3d, realm.evaluate("reenter(function inner(){\n location();\n return 3;\n});", "two"));
    eq(List.of(new JsFrame("two", "inner", 2, 10), new JsFrame("two", "", 1, 8)), seen);
    eq(List.of(), ctx.stackTrace());
    try {
      realm.requireMain("entry.js");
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
      realm.requireMain("syntax.js");
      throw new AssertionError("missing syntax error");
    } catch (JsException e) {
      eq(true, e.detail().endsWith("at offset 16"));
      eq("syntax.js", e.frames().getFirst().source());
      eq(2, e.frames().getFirst().line());
    }
    try {
      realm.callExport(realm.run("module.mjs"), "go");
      throw new AssertionError("missing module error");
    } catch (JsException e) {
      eq("module.mjs", e.frames().getFirst().source());
      eq(2, e.frames().getFirst().line());
    }
    try {
      realm.await(realm.evaluate("Promise.reject(\n new Error('broken')\n)", "async"));
      throw new AssertionError("missing rejection");
    } catch (JsException e) {
      eq(List.of(new JsFrame("async", "", 2, 11)), ctx.stackTrace(e.thrownValue()));
      eq(ctx.stackTrace(e.thrownValue()), e.frames());
    }
    var error =
        realm.evaluate(
            """
      let problem = new Error("x");
      Object.defineProperty(problem, "stack", {get(){ throw 42; }});
      problem
      """,
            "hostile");
    eq("hostile", ctx.stackTrace(error).getFirst().source());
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
