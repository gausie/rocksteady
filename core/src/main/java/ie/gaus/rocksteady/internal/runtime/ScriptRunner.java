package ie.gaus.rocksteady.internal.runtime;

import static ie.gaus.rocksteady.Engine.UNDEFINED;

import ie.gaus.rocksteady.ModuleResolver;
import ie.gaus.rocksteady.internal.bytecode.DiskCodeCache;
import ie.gaus.rocksteady.internal.compiler.ScriptCompiler;
import ie.gaus.rocksteady.internal.diagnostics.Probes;
import ie.gaus.rocksteady.internal.ir.Instructions.Code;
import ie.gaus.rocksteady.internal.ir.ModuleCode;
import ie.gaus.rocksteady.internal.modules.CommonJS;
import ie.gaus.rocksteady.internal.modules.ModuleAccess;
import ie.gaus.rocksteady.internal.modules.ModuleCodeCache;
import ie.gaus.rocksteady.internal.modules.ModuleGraph;
import ie.gaus.rocksteady.internal.modules.ModuleLoader;
import ie.gaus.rocksteady.internal.modules.ModulePaths;
import ie.gaus.rocksteady.internal.modules.Origin;
import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.runtime.Functions.Builtin;
import ie.gaus.rocksteady.internal.runtime.Functions.Closure;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;

/**
 * How the host runs scripts, modules, files and commands in a realm, and the module graph and
 * compiled module code they share. Nothing here runs per guest instruction.
 */
public final class ScriptRunner {
  private final RuntimeRealm realm;
  private final boolean reuseModules;

  ScriptRunner(RuntimeRealm realm, boolean reuseModules) {
    this.realm = realm;
    this.reuseModules = reuseModules;
  }

  private ModuleGraph instances;

  private ModuleGraph graph(ModuleResolver resolver) {
    if (!reuseModules || resolver != realm.configuredModules)
      return new ModuleGraph(realm, resolver);
    if (instances == null) instances = new ModuleGraph(realm, resolver, true);
    return instances;
  }

  public void clearModules() {
    realm.check();
    instances = null;
    if (commonJS != null) enableCommonJS();
  }

  public CommonJS commonJS;

  public void enableCommonJS() {
    var resolver = modules();
    commonJS =
        new CommonJS(
            realm, reuseModules ? graph(resolver) : new ModuleGraph(realm, resolver, true));
  }

  public void executeCommonJS(
      Code code,
      Origin origin,
      JsObject exports,
      Builtin require,
      JsObject module,
      String directory) {
    if (realm.probe != null) Probes.root(realm, code, origin.id, origin.commonJS);
    var env = new Environment(realm.globals);
    env.cells.put("@origin", new BindingCell(true, origin));
    realm.invokeCallback(
        new Closure(realm, code, env), exports, exports, require, module, origin.id, directory);
  }

  public ModuleResolver modules() {
    return realm.configuredModules == null ? id -> null : realm.configuredModules;
  }

  private ModuleCodeCache moduleCode;

  public void shareModuleCode(ModuleCodeCache.Store store) {
    moduleCode = new ModuleCodeCache(store);
  }

  public ModuleCodeCache moduleCode() {
    if (moduleCode == null) moduleCode = new ModuleCodeCache();
    return moduleCode;
  }

  public long moduleCodeHits() {
    realm.check();
    return moduleCode == null ? 0 : moduleCode.hits();
  }

  /** Link a graph supplied by the host. No file or network access is implicit. */
  public Map<String, Object> runModule(String entry, ModuleResolver resolver) {
    return runModule(entry, null, resolver);
  }

  public Map<String, Object> runModule(String entry, ModuleCode compiled, ModuleResolver resolver) {
    realm.check();
    try (var _ = new ScriptScope(entry, resolver)) {
      var graph = compiled == null ? graph(resolver) : new ModuleGraph(realm, resolver);
      return ModuleLoader.runGraph(realm, entry, compiled, graph);
    }
  }

  // Capture only the previous origin. This scope stays local to each Java
  // entry, including on reentry, without wrapping hot module loads in a lambda.
  private final class ScriptScope implements AutoCloseable {
    private final String previousId = realm.scriptId;
    private final ModuleResolver previousResolver = realm.scriptResolver;

    ScriptScope(String id, ModuleResolver resolver) {
      realm.scriptId = id;
      realm.scriptResolver = resolver;
    }

    @Override
    public void close() {
      realm.scriptId = previousId;
      realm.scriptResolver = previousResolver;
    }
  }

  public static boolean isTypeScript(String id) {
    return id.endsWith(".ts") || id.endsWith(".mts") || id.endsWith(".cts");
  }

  /** Execute a file, resolving explicit relative module paths inside its directory. */
  public Object run(Path file) throws IOException {
    realm.check();
    var cache = DiskCodeCache.open();
    try {
      return ScopedValue.where(DiskCodeCache.ACTIVE, cache).call(() -> runFile(file));
    } finally {
      cacheHitsOnDisk += cache.hits();
      cacheMissesOnDisk += cache.misses();
    }
  }

  private long cacheHitsOnDisk, cacheMissesOnDisk;

  public long diskCacheHits() {
    realm.check();
    return cacheHitsOnDisk;
  }

  public long diskCacheMisses() {
    realm.check();
    return cacheMissesOnDisk;
  }

  private Object runFile(Path file) throws IOException {
    Path path = file.toRealPath();
    String id = path.toString();
    var resolver = new ModulePaths.FileEntry(realm, path);
    String source = resolver.source(id);
    if (!id.endsWith(".mts") && !id.endsWith(".mjs")) {
      ScriptCompiler parser = null;
      Code script = null;
      try {
        boolean typeScript = isTypeScript(id);
        parser = new ScriptCompiler(source, typeScript, !typeScript && !realm.forceStrict);
        script = parser.compile();
      } catch (GuestException e) {
        if (parser == null || !parser.moduleSyntax) throw e.inSource(id, source, false);
      }
      if (script != null) return runScript(script, parser.dynamicImport, id, resolver);
    }
    try (var _ = new ScriptScope(id, resolver)) {
      resolver.runModule(realm);
      return UNDEFINED;
    }
  }

  public Object run(Code script, boolean dynamicImport, String id, ModuleResolver resolver) {
    realm.check();
    ModuleAccess.suppliedEntry(realm, resolver, id);
    return runScript(script, dynamicImport, id, resolver);
  }

  private Object runScript(Code script, boolean dynamicImport, String id, ModuleResolver resolver) {
    if (realm.probe != null) Probes.root(realm, script, id, false);
    try (var _ = new ScriptScope(id, resolver)) {
      if (!dynamicImport && realm.trace == null) return run(script);
      return realm.boundary(
          () -> {
            // Each script captures its own resolver, while global declarations
            // remain visible to other scripts and indirect eval in this realm.
            Environment origin = new Environment(null);
            origin.cells.put(
                "@origin", new BindingCell(true, new Origin(realm, graph(resolver), id)));
            Environment env = new Environment(origin, realm.globals.cells);
            Frame f = new Frame(script, env, Frame.SCRIPT);
            f.receiver = realm.globalObject;
            return Trampoline.execute(realm, f);
          });
    }
  }

  public Object evaluateCommand(String source, String id) {
    realm.check();
    var resolver = modules();
    ModuleAccess.suppliedEntry(realm, resolver, id);
    Code script;
    try {
      script = realm.scriptCode(source);
    } catch (GuestException e) {
      throw e.inSource(id, source, false);
    }
    if (realm.probe != null) Probes.root(realm, script, id, false);
    return realm.boundary(
        () -> {
          var env = new Environment(realm.globals);
          env.cells.put("@origin", new BindingCell(true, new Origin(realm, graph(resolver), id)));
          var frame = new Frame(script, env, Frame.SCRIPT);
          frame.receiver = realm.globalObject;
          return Trampoline.execute(realm, frame);
        });
  }

  public Object run(Code script) {
    if (realm.probe != null) Probes.root(realm, script, "<script>", false);
    return realm.boundary(
        () -> {
          Frame scriptFrame = new Frame(script, realm.globals, Frame.SCRIPT);
          scriptFrame.receiver = realm.globalObject;
          return Trampoline.execute(realm, scriptFrame);
        });
  }
}
