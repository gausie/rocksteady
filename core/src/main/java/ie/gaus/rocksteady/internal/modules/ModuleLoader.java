package ie.gaus.rocksteady.internal.modules;

import static ie.gaus.rocksteady.internal.runtime.ScriptRunner.isTypeScript;

import ie.gaus.rocksteady.ModuleResolver.Request;
import ie.gaus.rocksteady.ModuleResolver.Resolution;
import ie.gaus.rocksteady.internal.builtins.JsPromise;
import ie.gaus.rocksteady.internal.diagnostics.Probes;
import ie.gaus.rocksteady.internal.ir.Dependency;
import ie.gaus.rocksteady.internal.ir.ModuleCode;
import ie.gaus.rocksteady.internal.modules.ModuleInstance.ImportRef;
import ie.gaus.rocksteady.internal.modules.ModuleInstance.ModuleEdge;
import ie.gaus.rocksteady.internal.runtime.BindingCell;
import ie.gaus.rocksteady.internal.runtime.GuestException;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import ie.gaus.rocksteady.internal.runtime.Values;
import java.util.*;

/** Links source and native modules and coordinates asynchronous dependencies. */
public final class ModuleLoader {
  static void afterDependencies(
      RuntimeRealm realm, Set<JsPromise> waits, JsPromise result, Runnable start) {
    if (waits.isEmpty()) {
      start.run();
      return;
    }
    int[] remaining = {waits.size()};
    for (JsPromise dependency : waits)
      dependency.observe(
          () -> {
            if (result.settled) return;
            if (dependency.rejected) {
              result.resolve(dependency.result, true);
              return;
            }
            if (--remaining[0] == 0) {
              try {
                start.run();
              } catch (GuestException e) {
                realm.reject(result, e);
              }
            }
          });
  }

  public static Map<String, Object> runGraph(
      RuntimeRealm realm, String entry, ModuleCode compiled, ModuleGraph graph) {
    ModuleInstance root = (ModuleInstance) realm.boundary(() -> graph.load(entry, compiled));
    // Read live cells on every load, including cache hits. A single export needs
    // no hash table, and the value can be JS null.
    if (root.exports.isEmpty()) return Collections.emptyMap();
    if (root.exports.size() == 1) {
      var export = root.exports.entrySet().iterator().next();
      return Collections.singletonMap(export.getKey(), Values.flat(export.getValue().get()));
    }
    Map<String, Object> values = new LinkedHashMap<>();
    root.exports.forEach((key, cell) -> values.put(key, Values.flat(cell.get())));
    return Collections.unmodifiableMap(values);
  }

  static ModuleInstance link(
      RuntimeRealm realm,
      Resolution input,
      ModuleCode compiled,
      ModuleGraph context,
      List<ModuleInstance> order,
      int depth) {
    var graph = context.modules;
    if (depth > 128) throw new GuestException("RangeError", "Module depth limit");
    if (graph.containsKey(input.id())) return graph.get(input.id());
    if (input.module() != null) {
      Map<String, Object> values = realm.hostBridge.nativeExports(input.module());
      Map<String, String> names = new LinkedHashMap<>();
      values.keySet().forEach(key -> names.put(key, key));
      var module = ModuleInstance.synthetic(realm, names);
      if (realm.scripts.commonJS != null)
        module.namespace = realm.scripts.commonJS.nativeNamespace(input.module());
      values.forEach(
          (key, value) -> {
            var cell = new BindingCell(true, value);
            module.env.cells.put(key, cell);
            module.exports.put(key, cell);
          });
      module.evaluated = true;
      graph.put(input.id(), module);
      order.add(module);
      return module;
    }
    ModuleCode parsed;
    String source = compiled == null ? ModuleAccess.source(input) : null;
    try {
      parsed =
          compiled != null
              ? compiled
              : realm.scripts.moduleCode().compile(source, isTypeScript(input.id()));
    } catch (GuestException error) {
      if (source != null) error.inSource(input.id(), source, false);
      if (depth == 0 || error.origin != GuestException.Origin.EARLY) throw error;
      throw new GuestException(
              "SyntaxError",
              "Dependency " + input.id() + " failed parsing: " + error.getMessage(),
              GuestException.Origin.LINKAGE)
          .capture(error.frames());
    }
    ModuleInstance instance = new ModuleInstance(realm, parsed);
    if (realm.probe != null) Probes.root(realm, parsed.code(), input.id(), false);
    graph.put(input.id(), instance);
    instance.env.cells.put(
        "@origin", new BindingCell(true, new Origin(realm, context, input.id())));
    for (Dependency dep : instance.source.dependencies()) {
      var request = new Request(input.id(), dep.source(), dep.kind(), dep.attributes());
      var resolved = context.resolve(request);
      context.remember(instance, request, resolved.id());
      if (dep.sourcePhase()) {
        String local = dep.imports().keySet().iterator().next();
        instance.env.imports.add(local);
        instance.env.cells.put(local, context.sourceBinding(resolved));
        continue;
      }
      ModuleInstance target =
          dep.type() == null ? graph.get(resolved.id()) : context.dataModule(resolved, dep.type());
      if (target == null) target = link(realm, resolved, null, context, order, depth + 1);
      else context.recheck(target);
      instance.edges.add(new ModuleEdge(target, dep.deferred()));
      if (dep.star()) instance.stars.add(target);
      for (var spec : dep.imports().entrySet()) {
        String local = spec.getKey();
        instance.env.imports.add(local);
        if (local.equals(dep.namespace())) {
          instance.env.cells.put(
              local, dep.deferred() ? target.deferredCell() : target.namespaceCell());
          // Data modules and previously linked dependencies are outside this link's
          // completion order. Their first namespace request still needs live cells.
          if (target.linked || dep.type() != null) {
            if (dep.deferred()) target.deferredNamespace();
            else target.namespace();
          }
        } else instance.imports.put(local, new ImportRef(target, spec.getValue()));
      }
    }
    order.add(instance);
    return instance;
  }
}
