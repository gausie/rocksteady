package rocksteady.internal.modules;

import static rocksteady.internal.runtime.Values.arg;

import java.util.*;
import rocksteady.ModuleResolver.Kind;
import rocksteady.ModuleResolver.Request;
import rocksteady.internal.compiler.ScriptCompiler;
import rocksteady.internal.objects.JsObject;
import rocksteady.internal.runtime.Functions.Builtin;
import rocksteady.internal.runtime.GuestException;
import rocksteady.internal.runtime.RuntimeRealm;
import rocksteady.nativeapi.NativeModule;

/** Explicit CommonJS loader. Only a module's wrapper receives its local require function. */
public final class CommonJS {
  private final RuntimeRealm realm;
  private final ModuleGraph graph;
  private final Map<String, JsObject> modules = new HashMap<>();
  private final Map<NativeModule, JsObject> namespaces = new IdentityHashMap<>();

  public CommonJS(RuntimeRealm realm, ModuleGraph graph) {
    this.realm = realm;
    this.graph = graph;
  }

  JsObject nativeNamespace(NativeModule module) {
    return namespaces.computeIfAbsent(module, ignored -> new ModuleNamespace(realm, null));
  }

  public Object main(String entry) {
    return require(new Request(null, entry, Kind.REQUIRE_MAIN, Map.of()));
  }

  private Object require(Request request) {
    realm.tick();
    var input = graph.resolve(request);
    String id = input.id();
    if (input.module() != null || id.endsWith(".mjs") || id.endsWith(".mts"))
      return graph.requireSync(input).namespace();
    if (id.endsWith(".json")) return graph.dataModule(input, "json").exports.get("default").get();
    var cached = modules.get(id);
    if (cached != null) return realm.read(cached, "exports");
    if (id.endsWith(".tsx") || id.endsWith(".d.ts"))
      throw new GuestException("SyntaxError", "Unsupported TypeScript file " + id);
    var code =
        ScriptCompiler.commonJS(id, ModuleAccess.source(input), RuntimeRealm.isTypeScript(id));
    var exports = new JsObject(realm, realm.objectPrototype);
    var module = new JsObject(realm, realm.objectPrototype);
    module.write("exports", exports);
    module.write("id", id);
    module.write("filename", id);
    var local =
        new Builtin(
            realm,
            "require",
            1,
            (receiver, args) -> {
              if (!(arg(args, 0) instanceof String specifier))
                throw new GuestException("TypeError", "Expected a require specifier");
              return require(new Request(id, specifier, Kind.REQUIRE, Map.of()));
            });
    int slash = Math.max(id.lastIndexOf('/'), id.lastIndexOf('\\'));
    String dir = slash < 0 ? "." : id.substring(0, Math.max(1, slash));
    // A cyclic require must observe the current module.exports, even if it
    // has been reassigned since this wrapper began executing.
    modules.put(id, module);
    boolean done = false;
    try {
      realm.executeCommonJS(code, realm.new Origin(graph, id, true), exports, local, module, dir);
      Object result = realm.read(module, "exports");
      done = true;
      return result;
    } finally {
      if (!done) modules.remove(id);
    }
  }
}
