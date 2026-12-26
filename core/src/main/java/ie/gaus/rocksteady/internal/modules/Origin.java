package ie.gaus.rocksteady.internal.modules;

import ie.gaus.rocksteady.internal.compiler.ScriptCompiler.Template;
import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import java.util.Map;

/// The script or module that code comes from. The environment of the code holds it as @origin.
public final class Origin {
  public final ModuleGraph graph;
  public final String id;
  // The tagged template objects of a module. Each instance of a module has its own.
  public Map<Template, JsObject> sites;
  public final JsObject meta;

  public final boolean commonJS;

  public Origin(RuntimeRealm realm, ModuleGraph graph, String id) {
    this(realm, graph, id, false);
  }

  public Origin(RuntimeRealm realm, ModuleGraph graph, String id, boolean commonJS) {
    this.commonJS = commonJS;
    this.graph = graph;
    this.id = id;
    meta = new JsObject(realm, null);
    meta.write("url", id);
  }
}
