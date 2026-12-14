package scriptajav.internal.modules;

import java.util.*;
import scriptajav.ModuleResolver;
import scriptajav.internal.builtins.JSON;
import scriptajav.internal.compiler.ScriptCompiler.ModuleCode;
import scriptajav.internal.runtime.BindingCell;
import scriptajav.internal.runtime.GuestException;
import scriptajav.internal.runtime.RuntimeRealm;
import scriptajav.internal.runtime.RuntimeRealm.DataModule;
import scriptajav.internal.runtime.RuntimeRealm.ModuleSourceObject;
import scriptajav.internal.runtime.RuntimeRealm.Promise;

/** Tracks resolved modules, cycles and evaluation order for one load. */
public final class ModuleGraph {
  private final RuntimeRealm realm;
  private final Map<String, BindingCell> sources = new HashMap<>();

  public BindingCell sourceBinding(String id) {
    if (id == null) throw new GuestException("TypeError", "Unresolved module source");
    return sources.computeIfAbsent(
        id,
        key -> {
          if (!resolver.hasSourceObject(key))
            throw new GuestException(
                "SyntaxError",
                "Module has no source representation",
                GuestException.Origin.LINKAGE);
          realm.sourceConstructor();
          return new BindingCell(true, realm.new ModuleSourceObject());
        });
  }

  final Map<DataModule, ModuleInstance> dataModules = new HashMap<>();

  public ModuleInstance dataModule(String id, String type) {
    if (id == null) throw new GuestException("ResolutionError", "Unknown module");
    if (!type.equals("json") && !type.equals("text") && !type.equals("bytes"))
      throw new GuestException("TypeError", "Unsupported module type " + type);
    DataModule key = new DataModule(id, type);
    var existing = dataModules.get(key);
    if (existing != null) return existing;
    Object value;
    if (type.equals("bytes")) {
      byte[] bytes = resolver.bytes(id);
      if (bytes == null) throw new GuestException("ResolutionError", "Missing module " + id);
      value = realm.binaryData().immutableBytes(bytes);
    } else {
      String text = resolver.source(id);
      if (text == null) throw new GuestException("ResolutionError", "Missing module " + id);
      value = text;
      if (type.equals("json")) {
        try {
          value = JSON.module(realm, text);
        } catch (GuestException e) {
          if (!e.kind.equals("SyntaxError")) throw e;
          throw new GuestException(
              "SyntaxError", "Invalid JSON module " + id, GuestException.Origin.LINKAGE);
        }
      }
    }
    ModuleInstance module = ModuleInstance.synthetic(realm, Map.of("default", "*default*"));
    BindingCell cell = new BindingCell(true, value);
    module.env.cells.put("*default*", cell);
    module.exports.put("default", cell);
    module.evaluated = true;
    dataModules.put(key, module);
    return module;
  }

  public final ModuleResolver resolver;
  final Map<String, ModuleInstance> modules = new LinkedHashMap<>();

  public ModuleGraph(RuntimeRealm realm, ModuleResolver resolver) {
    this.realm = realm;
    this.resolver = resolver;
  }

  public void importNamespace(String id, Promise promise, boolean deferred) {
    ModuleInstance root = linked(id, null);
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

  public ModuleInstance load(String id) {
    return load(id, null);
  }

  ModuleInstance load(String id, ModuleCode compiled) {
    ModuleInstance root = linked(id, compiled);
    Promise wait = root.evaluateModule();
    if (wait != null) {
      while (!wait.settled && !realm.jobs.isEmpty()) {
        realm.tick();
        realm.jobs.removeFirst().run();
      }
      if (!wait.settled) throw new GuestException("ResolutionError", "Pending top-level await");
      if (wait.rejected) throw GuestException.guest(wait.result);
    }
    return root;
  }

  ModuleSource input(String id) {
    return new ModuleSource(
        id,
        realm.nativeBindings != null && realm.nativeBindings.modules.containsKey(id)
            ? null
            : resolver.source(id),
        null);
  }

  ModuleInstance linked(String id, ModuleCode compiled) {
    if (id == null) throw new GuestException("ResolutionError", "Unknown module");
    ModuleInstance previous = modules.get(id);
    if (previous != null) return previous;
    var order = new ArrayList<ModuleInstance>();
    ModuleInstance root;
    Set<String> existing = new HashSet<>(modules.keySet());
    try {
      var source = compiled == null ? input(id) : new ModuleSource(id, null, compiled);
      root = ModuleLoader.link(realm, source, this, order, 0);
      for (var instance : order) instance.bindImports();
    } catch (GuestException error) {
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
