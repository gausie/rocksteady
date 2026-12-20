package embedding;

import ie.gaus.rocksteady.Engine;
import ie.gaus.rocksteady.ModuleResolver;
import ie.gaus.rocksteady.Realm;
import ie.gaus.rocksteady.nativeapi.NativeModule;

/** Also run by external consumers without the build tool on the runtime path. */
public final class BindingChecks {
  private static final String PROBE =
      """
      import * as catalog from "catalog";
      import {lookup, current, echo, pass, discount, Line} from "catalog";
      function expectTypeError(f) {
        try { f(); } catch(e) { if (e instanceof TypeError) return; throw e; }
        throw new Error("Expected TypeError for " + f);
      }
      const line = new Line("tea", 3);
      if (line.sku !== "tea" || line.quantity !== 3 || line.add(2) !== line ||
          line.quantity !== 5 || echo(line) !== line || !(line instanceof Line))
        throw new Error("Line construction or identity");
      line.quantity = 6;
      if (lookup.length !== 1 || lookup(line.sku) !== 7 ||
          lookup(line.sku, line.quantity) !== 42 || discount(10, true) !== 8)
        throw new Error("Overloads or conversion");
      if (line.reset() !== undefined || line.quantity !== 0 ||
          !(Line.empty() instanceof Line) || Line.empty().sku !== "")
        throw new Error("Static method or reset");
      const obj = {};
      if (pass(obj) !== obj || pass(null) !== null || pass(undefined) !== undefined ||
          "hidden" in catalog || "hidden" in line || "getClass" in line)
        throw new Error("Export allow-list");
      expectTypeError(() => new Line("tea"));
      expectTypeError(() => Line("tea", 1));
      expectTypeError(() => { line.sku = "coffee"; });
      expectTypeError(() => { line.quantity = 1.5; });
      expectTypeError(() => line.add.call({}, 1));
      expectTypeError(() => echo({}));
      expectTypeError(() => lookup());
      expectTypeError(() => lookup(1));
      expectTypeError(() => lookup("tea", 1.1));
      expectTypeError(() => lookup("tea", 1, 2));
      expectTypeError(() => discount(10, 1));
      expectTypeError(() => discount(-1, false));
      export const shared = current();
      if ("marker" in shared) throw new Error("Realm isolation");
      shared.marker = 42;
      if (current() !== shared || current().marker !== 42) throw new Error("Host identity");
      export function total(n) { return lookup("tea", n); }
      """;

  public static void main(String[] args) {
    if (!CatalogBindings.ID.equals("catalog")) throw new AssertionError("catalog ID");
    for (String mode : new String[] {"Explicit", "Metadata", "Generated"}) {
      try {
        check(CatalogAdapters.create(mode, new Catalog()));
      } catch (RuntimeException | AssertionError failure) {
        throw new AssertionError(mode + " catalog", failure);
      }
    }
  }

  private static void check(NativeModule module) {
    var resolver =
        ModuleResolver.builder()
            .nativeModule("catalog", ctx -> module)
            .custom(req -> ModuleResolver.Resolution.from(req.specifier(), id -> PROBE))
            .build();
    Object previous = null;
    for (int i = 0; i < 2; i++) {
      Realm realm = Engine.realm().modules(resolver).commonJS().build();
      var exports = realm.run("test.mjs");
      if (!Double.valueOf(42).equals(realm.callExport(exports, "total", 6))
          || exports.get("shared") == previous)
        throw new AssertionError("Java call or wrapper isolation");
      if (realm.callExport(realm.requireMain("catalog"), "current") != exports.get("shared"))
        throw new AssertionError("CommonJS and ESM native identity");
      previous = exports.get("shared");
    }
  }
}
