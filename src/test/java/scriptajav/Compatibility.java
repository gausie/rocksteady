package scriptajav;

import java.nio.file.*;
import java.util.*;

/** Offline package integration tests, independent of the Test262 inventory. */
public final class Compatibility {
  private static final Path ROOT = Path.of("src/test/compat");

  static void common(String folder, String test, String expected) throws Exception {
    var realm = new Engine.Realm();
    // The package receives a private CommonJS module, with its source unchanged.
    String code =
        "var module={exports:{}};(function(module){\n"
            + Files.readString(ROOT.resolve(folder).resolve("index.js"))
            + "\n})(module);var fn=module.exports;\n"
            + test;
    Checks.eq(expected, Engine.display(realm.run(Engine.compile(code))));
    System.out.println("PASS " + folder);
  }

  static void file(String path, String... expected) throws Exception {
    var lines = new ArrayList<String>();
    var realm = new Engine.Realm();
    realm.export(
        "print",
        a -> {
          for (Object v : a) lines.add(Engine.display(v));
          return Engine.UNDEFINED;
        });
    realm.run(ROOT.resolve(path));
    realm.drainJobs();
    Checks.eq(List.of(expected), lines);
    System.out.println("PASS " + path);
  }

  public static void main(String[] args) throws Exception {
    common("fast-deep-equal-3.1.3", "fn({a:[1,NaN]},{a:[1,NaN]}) && !fn({a:[1]},{a:[2]});", "true");
    common(
        "ms-2.1.3",
        "[fn('2.5 hours'),fn(120000,{long:true}),fn('3d')].join(',');",
        "9000000,2 minutes,259200000");
    common("escape-string-regexp-4.0.0", "fn('x.y-a+b');", "x\\.y\\x2da\\+b");
    file("order.ts", "{\"items\":[\"A\",\"B\"],\"cents\":315}");
    file("view.mts", "row new sale selected", "1");
  }
}
