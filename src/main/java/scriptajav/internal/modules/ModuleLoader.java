package scriptajav.internal.modules;

import static scriptajav.internal.runtime.RuntimeRealm.isTypeScript;

import java.util.*;
import scriptajav.ModuleResolver;
import scriptajav.internal.compiler.ScriptCompiler.Dependency;
import scriptajav.internal.compiler.ScriptCompiler.ModuleCode;
import scriptajav.internal.runtime.BindingCell;
import scriptajav.internal.runtime.GuestException;
import scriptajav.internal.runtime.RuntimeRealm;
import scriptajav.internal.runtime.RuntimeRealm.ImportRef;
import scriptajav.internal.runtime.RuntimeRealm.ModuleEdge;
import scriptajav.internal.runtime.RuntimeRealm.Origin;
import scriptajav.internal.runtime.RuntimeRealm.Promise;
import scriptajav.nativeapi.NativeModule;

/** Links source and native modules and coordinates asynchronous dependencies. */
public final class ModuleLoader {
  static void afterDependencies(
      RuntimeRealm realm, Set<Promise> waits, Promise result, Runnable start) {
    if (waits.isEmpty()) {
      start.run();
      return;
    }
    int[] remaining = {waits.size()};
    for (Promise dependency : waits)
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
      RuntimeRealm realm, String entry, ModuleCode compiled, ModuleResolver resolver) {
    ModuleInstance root =
        (ModuleInstance)
            realm.boundary(() -> new ModuleGraph(realm, resolver).load(entry, compiled));
    Map<String, Object> values = new LinkedHashMap<>();
    root.exports.forEach((key, cell) -> values.put(key, cell.get()));
    return Collections.unmodifiableMap(values);
  }

  static ModuleInstance link(
      RuntimeRealm realm,
      ModuleSource input,
      ModuleGraph context,
      List<ModuleInstance> order,
      int depth) {
    var graph = context.modules;
    var resolver = context.resolver;
    if (depth > 128) throw new GuestException("RangeError", "Module depth limit");
    if (graph.containsKey(input.id())) return graph.get(input.id());
    if (input.source() == null && input.compiled() == null) {
      NativeModule nativeModule =
          realm.nativeBindings == null ? null : realm.nativeBindings.modules.get(input.id());
      if (nativeModule == null)
        throw new GuestException("ResolutionError", "Missing module " + input.id());
      Map<String, Object> values = realm.nativeBindings.exports(nativeModule);
      Map<String, String> names = new LinkedHashMap<>();
      values.keySet().forEach(key -> names.put(key, key));
      var module = ModuleInstance.synthetic(realm, names);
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
    try {
      parsed =
          input.compiled() != null
              ? input.compiled()
              : realm.moduleCode().compile(input.source(), isTypeScript(input.id()));
    } catch (GuestException error) {
      if (depth == 0 || error.origin != GuestException.Origin.EARLY) throw error;
      throw new GuestException(
          "SyntaxError",
          "Dependency " + input.id() + " failed parsing: " + error.getMessage(),
          GuestException.Origin.LINKAGE);
    }
    ModuleInstance instance = new ModuleInstance(realm, parsed);
    graph.put(input.id(), instance);
    instance.env.cells.put("@origin", new BindingCell(true, realm.new Origin(context, input.id())));
    for (Dependency dep : instance.source.dependencies()) {
      String id = resolver.resolve(input.id(), dep.source());
      if (id == null)
        throw new GuestException("ResolutionError", "Unknown specifier " + dep.source());
      if (dep.sourcePhase()) {
        String local = dep.imports().keySet().iterator().next();
        instance.env.imports.add(local);
        instance.env.cells.put(local, context.sourceBinding(id));
        continue;
      }
      ModuleInstance target =
          dep.type() == null ? graph.get(id) : context.dataModule(id, dep.type());
      if (target == null) target = link(realm, context.input(id), context, order, depth + 1);
      instance.edges.add(new ModuleEdge(target, dep.deferred()));
      if (dep.star()) instance.stars.add(target);
      for (var spec : dep.imports().entrySet()) {
        String local = spec.getKey();
        instance.env.imports.add(local);
        if (local.equals(dep.namespace())) {
          instance.env.cells.put(
              local, dep.deferred() ? target.deferredCell() : target.namespaceCell());
          if (dep.type() != null) {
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
