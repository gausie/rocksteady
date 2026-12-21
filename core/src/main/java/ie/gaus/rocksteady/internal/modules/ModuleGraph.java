package ie.gaus.rocksteady.internal.modules;

import ie.gaus.rocksteady.JsException;
import ie.gaus.rocksteady.ModuleResolver;
import ie.gaus.rocksteady.ModuleResolver.Kind;
import ie.gaus.rocksteady.ModuleResolver.Request;
import ie.gaus.rocksteady.ModuleResolver.Resolution;
import ie.gaus.rocksteady.internal.builtins.JSON;
import ie.gaus.rocksteady.internal.compiler.ScriptCompiler.ModuleCode;
import ie.gaus.rocksteady.internal.runtime.BindingCell;
import ie.gaus.rocksteady.internal.runtime.GuestException;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm.DataModule;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm.ModuleSourceObject;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm.Promise;
import java.util.*;

/** Realm-local instances, cycles and evaluation order for a fresh or explicitly shared graph. */
public final class ModuleGraph {
  private final RuntimeRealm realm;
  private final SequencedMap<String, BindingCell> sources = new LinkedHashMap<>();
  private final boolean reusable;
  private boolean linking;

  public BindingCell sourceBinding(Resolution input) {
    String id = input.id();
    return sources.computeIfAbsent(
        id,
        key -> {
          if (input.provider() == null
              || !ModuleAccess.host(() -> input.provider().hasSourceObject(key)))
            throw new GuestException(
                "SyntaxError",
                "Module has no source representation",
                GuestException.Origin.LINKAGE);
          realm.sourceConstructor();
          return new BindingCell(true, realm.new ModuleSourceObject());
        });
  }

  private final SequencedMap<DataModule, ModuleInstance> dataModules = new LinkedHashMap<>();

  public ModuleInstance dataModule(Resolution input, String type) {
    String id = input.id();
    if (!type.equals("json") && !type.equals("text") && !type.equals("bytes"))
      throw new GuestException("TypeError", "Unsupported module type " + type);
    DataModule key = new DataModule(id, type);
    var existing = dataModules.get(key);
    if (existing != null) return existing;
    Object value;
    if (type.equals("bytes")) {
      byte[] bytes =
          input.provider() == null ? null : ModuleAccess.host(() -> input.provider().bytes(id));
      if (bytes == null) throw new GuestException("ResolutionError", "Missing module " + id);
      value = realm.binaryData().immutableBytes(bytes);
    } else {
      String text = ModuleAccess.source(input);
      value = text;
      if (type.equals("json")) {
        try {
          value = JSON.module(realm, text);
        } catch (GuestException e) {
          if (e.kind() != JsException.Kind.SYNTAX_ERROR) throw e;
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

  private final ModuleResolver resolver;
  final SequencedMap<String, ModuleInstance> modules = new LinkedHashMap<>();

  public ModuleGraph(RuntimeRealm realm, ModuleResolver resolver) {
    this(realm, resolver, false);
  }

  public ModuleGraph(RuntimeRealm realm, ModuleResolver resolver, boolean reusable) {
    this.realm = realm;
    this.resolver = resolver;
    this.reusable = reusable;
  }

  void remember(ModuleInstance instance, Request request, String id) {
    if (!reusable) return;
    if (instance.accesses == null) instance.accesses = new ArrayList<>();
    instance.accesses.add(new ModuleInstance.Access(request, id));
  }

  // Check previously linked edges against today's policy without reading the files
  // again. A cycle can visit a module more than once.
  void recheck(ModuleInstance root) {
    if (root.accesses == null || !root.linked) return;
    var checked = new HashSet<ModuleInstance>();
    var queue = new ArrayDeque<ModuleInstance>();
    queue.add(root);
    while (!queue.isEmpty()) {
      var current = queue.removeFirst();
      if (current.accesses == null || !checked.add(current)) continue;
      for (var access : current.accesses) {
        realm.tick();
        ModuleAccess.check(realm, resolver, access.request(), access.id());
      }
      for (var edge : current.edges) queue.addLast(edge.target());
    }
  }

  public Resolution resolve(Request request) {
    return ModuleAccess.resolve(realm, resolver, request);
  }

  public ModuleResolver resolver() {
    return resolver;
  }

  public void importNamespace(Resolution input, Promise promise, boolean deferred) {
    ModuleInstance root = linked(input, null);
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

  public ModuleInstance load(Request request) {
    return evaluate(linked(resolve(request), null));
  }

  /** File entries are canonicalized and authorized before the first source read. */
  void loadFile(String id) {
    var entry = Resolution.from(id, resolver);
    realm.boundary(() -> evaluate(linked(entry, null)));
  }

  ModuleInstance requireSync(Resolution input) {
    var root = linked(input, null);
    var seen = new HashSet<ModuleInstance>();
    var queue = new ArrayDeque<ModuleInstance>();
    queue.add(root);
    while (!queue.isEmpty()) {
      var instance = queue.removeFirst();
      if (!seen.add(instance)) continue;
      realm.tick();
      if (instance.topLevelAwait || instance.evaluating)
        throw new GuestException(
            "TypeError", "Cannot require an asynchronous or evaluating ES module");
      for (var edge : instance.edges) queue.addLast(edge.target());
    }
    if (root.evaluateModule() != null)
      throw new GuestException("TypeError", "Cannot require an asynchronous ES module");
    return root;
  }

  ModuleInstance load(String id, ModuleCode compiled) {
    if (compiled == null) return load(new Request(null, id, Kind.ENTRY, Map.of()));
    ModuleAccess.suppliedEntry(realm, resolver, id);
    return evaluate(linked(Resolution.from(id, resolver), compiled));
  }

  private ModuleInstance evaluate(ModuleInstance root) {
    if (root.evaluating && root.completion == null)
      throw new GuestException("ResolutionError", "Module evaluation in progress");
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

  private ModuleInstance linked(Resolution input, ModuleCode compiled) {
    if (linking) throw new GuestException("ResolutionError", "Module linking in progress");
    String id = input.id();
    ModuleInstance previous = modules.get(id);
    if (previous != null) {
      recheck(previous);
      return previous;
    }
    var order = new ArrayList<ModuleInstance>();
    ModuleInstance root;
    int count = modules.size(), dataCount = dataModules.size(), sourceCount = sources.size();
    linking = true;
    try {
      root = ModuleLoader.link(realm, input, compiled, this, order, 0);
      for (var instance : order) instance.bindImports();
    } catch (RuntimeException error) {
      // Each map is insertion ordered. Undo only this link, including synthetic
      // modules. A previously successful graph remains usable.
      while (modules.size() > count) modules.pollLastEntry();
      while (dataModules.size() > dataCount) dataModules.pollLastEntry();
      while (sources.size() > sourceCount) sources.pollLastEntry();
      throw error;
    } finally {
      linking = false;
    }
    // Cyclic namespace imports can refer to bindings linked later in the graph.
    for (ModuleInstance instance : order) {
      instance.linked = true;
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
