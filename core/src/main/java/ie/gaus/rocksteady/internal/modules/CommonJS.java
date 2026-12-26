package ie.gaus.rocksteady.internal.modules;

import static ie.gaus.rocksteady.internal.runtime.Values.arg;

import ie.gaus.rocksteady.CommonJSModule;
import ie.gaus.rocksteady.ModuleResolver.Kind;
import ie.gaus.rocksteady.ModuleResolver.Request;
import ie.gaus.rocksteady.ModuleResolver.Resolution;
import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.runtime.Functions.Builtin;
import ie.gaus.rocksteady.internal.runtime.GuestException;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import ie.gaus.rocksteady.internal.runtime.ScriptRunner;
import ie.gaus.rocksteady.nativeapi.NativeModule;
import java.util.*;

/** Explicit CommonJS loader. Only a module's wrapper receives its local require function. */
public final class CommonJS {
  private final RuntimeRealm realm;
  private final ModuleGraph graph;
  private Request lastEntry;

  private record Loaded(JsObject module, Set<String> declaredNames) {}

  private final Map<String, Loaded> modules = new HashMap<>();
  private final Map<NativeModule, JsObject> namespaces = new IdentityHashMap<>();

  public CommonJS(RuntimeRealm realm, ModuleGraph graph) {
    this.realm = realm;
    this.graph = graph;
  }

  JsObject nativeNamespace(NativeModule module) {
    return namespaces.computeIfAbsent(module, ignored -> new ModuleNamespace(realm, null));
  }

  public Object main(String entry) {
    return require(resolve(null, entry), null);
  }

  public CommonJSModule load(String entry) {
    var input = resolve(null, entry);
    var exports = require(input, null);
    var loaded = input.module() == null ? modules.get(input.id()) : null;
    return new CommonJSModule(
        input.id(), exports, loaded == null ? Set.of() : loaded.declaredNames);
  }

  private Resolution resolve(String referrer, String specifier) {
    realm.tick();
    if (referrer != null)
      return graph.resolve(new Request(referrer, specifier, Kind.REQUIRE, Map.of()));
    // Only the immutable request is reusable. Resolution and access checks run every time.
    var request = lastEntry;
    if (request == null || request.specifier() != specifier)
      request = new Request(null, specifier, Kind.REQUIRE_MAIN, Map.of());
    var input = graph.resolve(request);
    lastEntry = request;
    return input;
  }

  private Object require(Resolution input, JsObject entry) {
    // Resolve and check access on every request. An explicit native module takes
    // precedence even if an earlier resolution of this id returned JavaScript.
    if (input.module() == null) {
      var cached = modules.get(input.id());
      if (cached != null) return realm.read(cached.module, "exports");
    }
    return instantiate(input, entry);
  }

  private Object instantiate(Resolution input, JsObject entry) {
    String id = input.id();
    if (input.module() != null || id.endsWith(".mjs") || id.endsWith(".mts"))
      return graph.requireSync(input).namespace();
    if (id.endsWith(".json")) return graph.dataModule(input, "json").exports.get("default").get();
    if (id.endsWith(".tsx") || id.endsWith(".d.ts"))
      throw new GuestException("SyntaxError", "Unsupported TypeScript file " + id);
    var wrapper =
        realm
            .scripts
            .moduleCode()
            .commonJS(
                id, ModuleAccess.source(input), ScriptRunner.isTypeScript(id), realm.forceStrict);
    var exports = new JsObject(realm, realm.objectPrototype);
    var module = new JsObject(realm, realm.objectPrototype);
    module.write("exports", exports);
    module.write("id", id);
    module.write("filename", id);
    // A function may require more modules long after this wrapper returns. Capture the
    // original entry with the local require, even if another entry is loaded in the meantime.
    var main = entry == null ? module : entry;
    var local =
        new Builtin(
            realm,
            "require",
            1,
            (receiver, args) -> {
              if (!(arg(args, 0) instanceof String specifier))
                throw new GuestException("TypeError", "Expected a require specifier");
              return require(resolve(id, specifier), main);
            });
    local.write("main", main);
    int slash = Math.max(id.lastIndexOf('/'), id.lastIndexOf('\\'));
    String dir = slash < 0 ? "." : id.substring(0, Math.max(1, slash));
    // A cyclic require must observe the current module.exports, even if it
    // has been reassigned since this wrapper began executing.
    modules.put(id, new Loaded(module, wrapper.declaredNames()));
    boolean done = false;
    try {
      realm.scripts.executeCommonJS(
          wrapper.code(), new Origin(realm, graph, id, true), exports, local, module, dir);
      Object result = realm.read(module, "exports");
      done = true;
      return result;
    } finally {
      if (!done) modules.remove(id);
    }
  }
}
