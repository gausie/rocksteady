package ie.gaus.rocksteady.internal.modules;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.runtime.RuntimeRealm.AMBIGUOUS;
import static ie.gaus.rocksteady.internal.runtime.RuntimeRealm.tagKey;

import ie.gaus.rocksteady.ModuleResolver.Request;
import ie.gaus.rocksteady.internal.builtins.JsPromise;
import ie.gaus.rocksteady.internal.compiler.ScriptCompiler;
import ie.gaus.rocksteady.internal.ir.Instructions.Code;
import ie.gaus.rocksteady.internal.ir.ModuleCode;
import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.objects.PropertyAttributes;
import ie.gaus.rocksteady.internal.runtime.BindingCell;
import ie.gaus.rocksteady.internal.runtime.Environment;
import ie.gaus.rocksteady.internal.runtime.Frame;
import ie.gaus.rocksteady.internal.runtime.GuestException;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import ie.gaus.rocksteady.internal.runtime.Scopes;
import ie.gaus.rocksteady.internal.runtime.Trampoline;
import java.util.*;

/** Live bindings, execution frame and evaluation state of one module in a graph. */
public final class ModuleInstance {
  record ModuleEdge(ModuleInstance target, boolean deferred) {}

  record ImportRef(ModuleInstance module, String name) {}

  private final RuntimeRealm realm;
  final Map<String, ImportRef> imports = new LinkedHashMap<>();
  final List<ModuleInstance> stars = new ArrayList<>();
  public final Map<String, BindingCell> exports = new TreeMap<>();
  BindingCell namespaceBinding;

  // Follow aliases before execution, retaining cell identity through cycles.
  BindingCell resolveExport(String name, Set<ImportRef> seen) {
    realm.tick();
    if (!seen.add(new ImportRef(this, name))) return null;
    if (seen.size() > 512) throw new GuestException("RangeError", "Module resolution depth limit");
    String local = source.exports().get(name);
    if (local != null) {
      BindingCell bound = env.cells.get(local);
      if (bound != null) return bound;
      ImportRef ref = imports.get(local);
      return ref == null ? null : ref.module().resolveExport(ref.name(), seen);
    }
    if (name.equals("default")) return null;
    BindingCell result = null;
    for (var star : stars) {
      BindingCell next = star.resolveExport(name, seen);
      if (next == null) continue;
      if (result != null && result != next) return AMBIGUOUS;
      result = next;
    }
    return result;
  }

  void collectNames(Set<String> names, Set<ModuleInstance> seen) {
    if (!seen.add(this)) return;
    realm.tick();
    for (String name : source.exports().keySet()) if (!name.equals("default")) names.add(name);
    for (var star : stars) star.collectNames(names, seen);
  }

  void bindImports() {
    imports.forEach(
        (local, ref) -> {
          BindingCell cell = ref.module().resolveExport(ref.name(), new HashSet<>());
          if (cell == null || cell == AMBIGUOUS)
            throw new GuestException(
                "SyntaxError",
                (cell == null ? "Unresolved" : "Ambiguous") + " export " + ref.name(),
                GuestException.Origin.LINKAGE);
          env.cells.put(local, cell);
          Scopes.bindingsChanged(realm);
        });
    Set<String> names = new HashSet<>(source.exports().keySet());
    if (!stars.isEmpty()) collectNames(names, new HashSet<>());
    for (String name : names) {
      BindingCell cell = resolveExport(name, new HashSet<>());
      if (cell != null && cell != AMBIGUOUS) exports.put(name, cell);
    }
  }

  BindingCell namespaceCell() {
    if (namespaceBinding == null) namespaceBinding = new BindingCell(true, namespaceReference());
    return namespaceBinding;
  }

  final ModuleCode source;
  final List<ModuleEdge> edges = new ArrayList<>();

  record Access(Request request, String id) {}

  List<Access> accesses;
  boolean linked;
  final boolean topLevelAwait;
  boolean evaluating;
  BindingCell deferredBinding;

  BindingCell deferredCell() {
    if (deferredBinding == null)
      deferredBinding = new BindingCell(true, new ModuleNamespace(realm, this));
    return deferredBinding;
  }

  boolean ready(Set<ModuleInstance> seen) {
    if (evaluated || !seen.add(this)) return true;
    if (evaluating || topLevelAwait) return false;
    for (var edge : edges) if (!edge.target().ready(seen)) return false;
    return true;
  }

  // Deferred edges start only the async dependencies. Walk through completed
  // synchronous members too, since their cycle root may still be suspended.
  void collectAsync(Set<ModuleInstance> seen, Set<JsPromise> waits) {
    if (!seen.add(this)) return;
    if (topLevelAwait || completion != null) {
      JsPromise wait = evaluateModule();
      if (wait != null) waits.add(wait);
    } else for (var edge : edges) edge.target().collectAsync(seen, waits);
  }

  public JsObject namespace;
  boolean evaluated;
  GuestException failed;
  List<ModuleInstance> importers;

  // An already executed member of a cycle shares its root's failure.
  // Only follow eager edges. Deferred importers may never touch this namespace.
  void recordFailure(GuestException error) {
    if (failed != null) return;
    frame = null;
    failed = error;
    if (importers != null)
      for (var importer : importers)
        if (importer.evaluated || importer.evaluating) importer.recordFailure(error);
  }

  JsObject namespaceReference() {
    if (namespace == null) namespace = new ModuleNamespace(realm, null);
    return namespace;
  }

  public JsObject namespace() {
    return populate(namespaceReference(), false);
  }

  public JsObject deferredNamespace() {
    return populate((JsObject) deferredCell().value, true);
  }

  private JsObject populate(JsObject namespace, boolean deferred) {
    if (namespace.extensible) {
      namespace.properties.put(tagKey, deferred ? "Deferred Module" : "Module");
      namespace.setAttributes(tagKey, PropertyAttributes.FIXED);
      for (var entry : exports.entrySet()) {
        String name = entry.getKey();
        if (deferred && name.equals("then")) continue;
        BindingCell cell = entry.getValue();
        namespace.properties.put(name, cell);
        namespace.setAttributes(name, new PropertyAttributes(true, true, false));
      }
      namespace.extensible = false;
    }
    return namespace;
  }

  JsPromise completion;
  ModuleInstance cycleRoot;
  int discovery, ancestor;
  boolean onStack;

  JsPromise evaluateModule() {
    if (evaluated && failed == null && (cycleRoot == null || cycleRoot == this)) return null;
    return evaluateModule(new ArrayDeque<>());
  }

  // Finish a strongly connected component after its root has visited all
  // dependencies. Imports from outside the cycle wait for that root.
  void finishVisit(ArrayDeque<ModuleInstance> stack) {
    if (ancestor != discovery) return;
    ModuleInstance member;
    do {
      member = stack.pop();
      member.onStack = false;
      member.cycleRoot = this;
    } while (member != this);
  }

  // A back edge during the synchronous DFS sees no completion. Once a module
  // suspends, subsequent importers subscribe to the same completion in order.
  JsPromise evaluateModule(ArrayDeque<ModuleInstance> stack) {
    if (cycleRoot != null && cycleRoot != this) return cycleRoot.evaluateModule(stack);
    if (failed != null) throw failed;
    if (evaluated) return null;
    if (evaluating) return completion;
    evaluating = true;
    discovery = ancestor = stack.size();
    stack.push(this);
    onStack = true;
    try {
      Set<JsPromise> waits = new LinkedHashSet<>();
      for (var edge : edges) {
        if (edge.deferred()) edge.target().collectAsync(new HashSet<>(), waits);
        else {
          JsPromise wait = edge.target().evaluateModule(stack);
          if (edge.target().onStack) ancestor = Math.min(ancestor, edge.target().ancestor);
          if (wait != null) waits.add(wait);
        }
      }
      if (waits.isEmpty() && !topLevelAwait) {
        Trampoline.execute(realm, takeFrame());
        finishVisit(stack);
        evaluated = true;
        evaluating = false;
        return null;
      }
      completion = new JsPromise(realm);
      finishVisit(stack);
      completion.observe(
          () -> {
            evaluating = false;
            if (completion.rejected) recordFailure(GuestException.guest(completion.result));
            else evaluated = true;
          });
      ModuleLoader.afterDependencies(
          realm,
          waits,
          completion,
          () -> {
            if (topLevelAwait) Trampoline.runAsync(realm, takeFrame(), completion);
            else {
              Trampoline.execute(realm, takeFrame());
              completion.resolve(UNDEFINED, false);
            }
          });
      return completion;
    } catch (GuestException e) {
      evaluating = false;
      recordFailure(e);
      throw e;
    }
  }

  final Environment env;
  private Frame frame;

  // Once execution starts, the VM or a suspended continuation owns the frame.
  // A reachable export must not keep its module's temporary registers alive.
  private Frame takeFrame() {
    Frame result = frame;
    frame = null;
    return result;
  }

  private static final class Empty {
    static final Code BODY = new ScriptCompiler("").compile();
  }

  static ModuleInstance synthetic(RuntimeRealm realm, Map<String, String> names) {
    var module = new ModuleInstance(realm, new ModuleCode(Empty.BODY, List.of(), names));
    module.frame = null;
    return module;
  }

  ModuleInstance(RuntimeRealm realm, ModuleCode source) {
    this.realm = realm;
    env = new Environment(realm.globals);
    this.source = source;
    env.imports = new HashSet<>();
    topLevelAwait = source.topLevelAwait();
    frame = new Frame(source.code(), env, Frame.DISCARD);
    frame.pc = 1;
    Scopes.enter(realm, frame, source.code().instructions().getFirst());
  }
}
