package scriptajav;

import java.util.*;
import scriptajav.Realm.DataModule;
import scriptajav.Realm.ModuleSourceObject;
import scriptajav.Realm.Promise;
import scriptajav.ScriptCompiler.ModuleCode;

/** Tracks resolved modules, cycles and evaluation order for one load. */
final class ModuleGraph {
  private final Realm realm;
  private final Map<String, BindingCell> sources = new HashMap<>();

  BindingCell sourceBinding(String id) {
    if (id == null) throw new JsException("TypeError", "Unresolved module source");
    return sources.computeIfAbsent(
        id,
        key -> {
          if (!resolver.hasSourceObject(key))
            throw new JsException(
                "SyntaxError", "Module has no source representation", JsException.Origin.LINKAGE);
          realm.sourceConstructor();
          return new BindingCell(true, realm.new ModuleSourceObject());
        });
  }

  final Map<DataModule, ModuleInstance> dataModules = new HashMap<>();

  ModuleInstance dataModule(String id, String type) {
    if (id == null) throw new JsException("ResolutionError", "Unknown module");
    if (!type.equals("json") && !type.equals("text") && !type.equals("bytes"))
      throw new JsException("TypeError", "Unsupported module type " + type);
    DataModule key = new DataModule(id, type);
    var existing = dataModules.get(key);
    if (existing != null) return existing;
    Object value;
    if (type.equals("bytes")) {
      byte[] bytes = resolver.bytes(id);
      if (bytes == null) throw new JsException("ResolutionError", "Missing module " + id);
      value = realm.binaryData().immutableBytes(bytes);
    } else {
      String text = resolver.source(id);
      if (text == null) throw new JsException("ResolutionError", "Missing module " + id);
      value = text;
      if (type.equals("json")) {
        try {
          value = JSON.module(realm, text);
        } catch (JsException e) {
          if (!e.kind.equals("SyntaxError")) throw e;
          throw new JsException(
              "SyntaxError", "Invalid JSON module " + id, JsException.Origin.LINKAGE);
        }
      }
    }
    ModuleInstance module =
        new ModuleInstance(
            realm,
            new ModuleCode(
                new ScriptCompiler("").compile(), List.of(), Map.of("default", "*default*")));
    BindingCell cell = new BindingCell(true, value);
    module.env.cells.put("*default*", cell);
    module.exports.put("default", cell);
    module.evaluated = true;
    dataModules.put(key, module);
    return module;
  }

  final ModuleResolver resolver;
  final Map<String, ModuleInstance> modules = new LinkedHashMap<>();

  ModuleGraph(Realm realm, ModuleResolver resolver) {
    this.realm = realm;
    this.resolver = resolver;
  }

  void importNamespace(String id, Promise promise, boolean deferred) {
    ModuleInstance root = linked(id);
    Set<Promise> waits = new LinkedHashSet<>();
    if (deferred) root.collectAsync(new HashSet<>(), waits);
    else {
      Promise wait = root.evaluateModule();
      if (wait != null) waits.add(wait);
    }
    ModuleLoader.afterDependencies(
        realm,
        waits,
        promise,
        () -> promise.resolve(deferred ? root.deferredNamespace() : root.namespace(), false));
  }

  ModuleInstance load(String id) {
    ModuleInstance root = linked(id);
    Promise wait = root.evaluateModule();
    if (wait != null) {
      while (!wait.settled && !realm.jobs.isEmpty()) {
        realm.tick();
        realm.jobs.removeFirst().run();
      }
      if (!wait.settled) throw new JsException("ResolutionError", "Pending top-level await");
      if (wait.rejected) throw JsException.guest(wait.result);
    }
    return root;
  }

  ModuleSource input(String id) {
    return new ModuleSource(
        id,
        realm.nativeBindings != null && realm.nativeBindings.modules.containsKey(id)
            ? null
            : resolver.source(id));
  }

  ModuleInstance linked(String id) {
    if (id == null) throw new JsException("ResolutionError", "Unknown module");
    ModuleInstance previous = modules.get(id);
    if (previous != null) return previous;
    var order = new ArrayList<ModuleInstance>();
    ModuleInstance root;
    Set<String> existing = new HashSet<>(modules.keySet());
    try {
      root = ModuleLoader.link(realm, input(id), this, order, 0);
      for (var instance : order) instance.bindImports();
    } catch (JsException error) {
      modules.keySet().retainAll(existing);
      throw error;
    }
    // Cyclic namespace imports can refer to bindings linked later in the graph.
    for (ModuleInstance instance : order) {
      for (var edge : instance.edges)
        if (!edge.deferred()) {
          if (edge.target().importers == null) edge.target().importers = new ArrayList<>();
          edge.target().importers.add(instance);
        }
      if (instance.namespace != null) instance.namespace();
      if (instance.deferredBinding != null) instance.deferredNamespace();
    }

    return root;
  }
}
