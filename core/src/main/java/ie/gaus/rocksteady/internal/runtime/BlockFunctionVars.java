package ie.gaus.rocksteady.internal.runtime;

import static ie.gaus.rocksteady.Engine.UNDEFINED;

import ie.gaus.rocksteady.internal.builtins.JsProxy;
import ie.gaus.rocksteady.internal.objects.PropertyAttributes;
import java.util.*;

/**
 * The var bindings that Annex B.3.3 gives to functions declared in blocks of sloppy code. The
 * compiler makes the decision for function code. For script and eval code, the decision also
 * depends on the global object and on the scopes around the eval. Thus this class makes it when the
 * code starts. The HOIST instruction makes it again when the declaration runs: nothing that can run
 * in between changes the answer.
 */
final class BlockFunctionVars {
  private BlockFunctionVars() {}

  /** Declares the block functions of a script that can have a var binding. */
  static void declareScript(RuntimeRealm realm, Environment variables, Set<String> names) {
    boolean global = variables.cells == realm.globals.cells;
    var object = realm.globalObject;
    for (String name : names) {
      // A var, a function, or a lexical declaration of an earlier script.
      if (variables.cells.containsKey(name)) continue;
      if (global && (object.properties.containsKey(name) || !object.extensible)) continue;
      var cell = new BindingCell(false, UNDEFINED);
      cell.variable = true;
      variables.cells.put(name, cell);
      if (global) {
        object.properties.put(name, cell);
        object.setAttributes(name, new PropertyAttributes(true, true, false));
      }
    }
  }

  /**
   * Whether eval code can give a var binding to a block function. The scopes from {@code from} up
   * to {@code variables} are those between the eval code and its variable scope.
   */
  static boolean evalHoistable(
      RuntimeRealm realm, Environment from, Environment variables, String name) {
    for (Environment e = from; e != null && e != variables; e = e.parent)
      if (e.with == null && e.cells.containsKey(name)) return false;
    return variables.cells != realm.globals.cells || globalHoistable(realm, name);
  }

  // No lexical declaration has the name, and the global object can get a property for it.
  private static boolean globalHoistable(RuntimeRealm realm, String name) {
    BindingCell cell = realm.globals.cells.get(name);
    if (cell != null && !cell.variable && !cell.intrinsic) return false;
    return realm.globalObject.properties.containsKey(name) || realm.globalObject.extensible;
  }

  /** Copies the block binding of a function declaration to its var binding, if it has one. */
  static void copy(RuntimeRealm realm, Frame f, String name) {
    Object value = f.env.cells.get(name).value;
    Environment variables = EvalScope.variableScope(realm, f);
    if (f.callee == null) {
      Environment eval = evalScope(f, variables);
      if (eval != null
          ? !evalHoistable(realm, eval.parent, variables, name)
          : variables.cells == realm.globals.cells && !globalHoistable(realm, name)) return;
    }
    BindingCell cell = variables.cells.get(name);
    if (cell != null) cell.value = value;
    else if (variables.cells == realm.globals.cells)
      JsProxy.put(realm, realm.globalObject, name, value, realm.globalObject);
    else {
      // Only a block function named arguments in an arrow function has no binding yet.
      cell = new BindingCell(false, value);
      cell.variable = true;
      variables.cells.put(name, cell);
      Scopes.bindingsChanged(realm);
    }
  }

  // The scope of the eval code that runs in f, or null for script code.
  private static Environment evalScope(Frame f, Environment variables) {
    for (Environment e = f.env; e != null && e != variables; e = e.parent)
      if (EvalScope.declaresInto(e)) return e;
    return null;
  }
}
