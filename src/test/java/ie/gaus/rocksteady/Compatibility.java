package ie.gaus.rocksteady;

import java.nio.file.*;
import java.util.*;

/** Offline package integration tests, independent of the Test262 inventory. */
public final class Compatibility {
  private static final Path ROOT = Path.of("src/test/compat");

  static void common(String folder, String test, String expected) throws Exception {
    var modules = ModuleResolver.builder().directory(ROOT.resolve(folder)).build();
    var realm = Realm.builder().modules(modules).commonJS().build();
    Object fn = realm.requireMain("index.js").exports();
    Object check = realm.run(Engine.compile("(function(fn){return " + test + "});"));
    Checks.eq(expected, Engine.display(realm.call(check, fn)));
    System.out.println("PASS " + folder);
  }

  static void file(String path, String... expected) throws Exception {
    var lines = new ArrayList<String>();
    var realm = new Realm();
    realm.function(
        "print",
        (context, a) -> {
          for (Object v : a.toArray()) lines.add(Engine.display(v));
          return Engine.UNDEFINED;
        });
    realm.runtime.scripts.run(ROOT.resolve(path));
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
