package ie.gaus.rocksteady.internal.runtime;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.runtime.Values.EMPTY;

import ie.gaus.rocksteady.internal.builtins.JsProxy;
import ie.gaus.rocksteady.internal.diagnostics.Probes;
import ie.gaus.rocksteady.internal.ir.Instructions.Binding;
import ie.gaus.rocksteady.internal.ir.Instructions.Code;
import ie.gaus.rocksteady.internal.ir.Instructions.Instruction;
import ie.gaus.rocksteady.internal.ir.Instructions.Op;
import ie.gaus.rocksteady.internal.objects.PropertyAttributes;
import ie.gaus.rocksteady.internal.runtime.Functions.Closure;
import java.util.*;

/**
 * Where eval code declares its names (EvalDeclarationInstantiation). Strict eval code keeps them
 * all in its own scope. Sloppy eval code declares var and function names in the variable scope of
 * its caller, which is the global scope for indirect eval and ShadowRealm.
 */
public final class EvalScope {
  private EvalScope() {}

  // Marks the scope of sloppy eval code with the variable scope it declares into, for a nested
  // direct eval. No identifier starts with @.
  private static final String VARIABLES = "@var";

  /** A frame for eval code, ready to run from its second instruction. */
  @SuppressWarnings("unchecked")
  public static Frame frame(RuntimeRealm realm, Code code, Frame caller) {
    Environment lexical = new Environment(caller == null ? realm.globals : caller.env);
    Frame frame = new Frame(code, lexical, Frame.SCRIPT);
    frame.pc = 1;
    Instruction first = code.instructions().getFirst();
    if (code.strict()) {
      Scopes.enter(realm, frame, first);
      return frame;
    }
    var bindings = (Map<String, Binding>) first.data();
    boolean parameters = caller != null && inParameters(caller);
    Environment variables = caller == null ? realm.globals : variableScope(realm, caller);
    boolean global = variables.cells == realm.globals.cells;
    Set<String> names = new LinkedHashSet<>(code.vars());
    bindings.forEach(
        (name, binding) -> {
          if (binding.function() != null) names.add(name);
        });
    check(realm, caller, variables, global, parameters, names, bindings);
    lexical.cells.put(VARIABLES, new BindingCell(true, variables));
    boolean added = false;
    for (var entry : bindings.entrySet()) {
      String name = entry.getKey();
      Binding binding = entry.getValue();
      if (binding.function() == null) {
        lexical.cells.put(name, new BindingCell(binding.constant(), EMPTY));
        continue;
      }
      var fn = new Closure(realm, binding.function(), lexical);
      fn.properties.put("name", name);
      added |= global ? globalFunction(realm, variables, name, fn) : declare(variables, name, fn);
    }
    for (String name : code.vars()) {
      if (bindings.containsKey(name)) continue;
      added |= global ? globalVar(realm, variables, name) : declare(variables, name, UNDEFINED);
    }
    for (String name : code.blockFunctions()) {
      if (names.contains(name)
          || !BlockFunctionVars.evalHoistable(realm, lexical.parent, variables, name)) continue;
      added |= global ? globalVar(realm, variables, name) : declare(variables, name, UNDEFINED);
    }
    if (added) {
      Scopes.bindingsChanged(realm);
      if (realm.probe != null) Probes.variablesChanged(realm, Probes.CHANGE_EVAL, null);
    }
    return frame;
  }

  // Every check comes before the first declaration, so a conflict leaves no binding behind.
  private static void check(
      RuntimeRealm realm,
      Frame caller,
      Environment variables,
      boolean global,
      boolean parameters,
      Set<String> names,
      Map<String, Binding> bindings) {
    var object = realm.globalObject;
    for (String name : names) {
      BindingCell cell = variables.cells.get(name);
      // A var never shadows a lexical declaration in the same scope. In parameter expressions
      // the parameters and the arguments object count as well.
      if (cell != null && (parameters || !cell.variable && !name.equals("arguments")))
        throw conflict(name, global);
      if (caller != null)
        for (Environment e = caller.env; e != variables; e = e.parent)
          if (e.with == null && !e.catchClause && e.cells.containsKey(name))
            throw conflict(name, false);
      if (!global) continue;
      if (!object.properties.containsKey(name)) {
        if (!object.extensible)
          throw new GuestException(
              "TypeError", "Nonextensible global object", GuestException.Origin.GLOBAL_DECLARATION);
        continue;
      }
      PropertyAttributes flags = object.attributes(name);
      boolean function = bindings.get(name) instanceof Binding b && b.function() != null;
      if (function && !flags.configurable() && (!flags.writable() || !flags.enumerable()))
        throw new GuestException(
            "TypeError", "Restricted global " + name, GuestException.Origin.GLOBAL_DECLARATION);
    }
  }

  private static GuestException conflict(String name, boolean global) {
    return new GuestException(
        "SyntaxError",
        "Duplicate " + name,
        global ? GuestException.Origin.GLOBAL_DECLARATION : GuestException.Origin.UNSPECIFIED);
  }

  // Code can delete a var or function that eval code adds to a function scope.
  private static boolean declare(Environment variables, String name, Object value) {
    BindingCell cell = variables.cells.get(name);
    if (cell != null) {
      if (value != UNDEFINED) cell.value = value;
      return false;
    }
    cell = new BindingCell(false, value);
    cell.variable = cell.deletable = true;
    variables.cells.put(name, cell);
    return true;
  }

  private static boolean globalFunction(
      RuntimeRealm realm, Environment variables, String name, Closure fn) {
    var object = realm.globalObject;
    boolean own = object.properties.containsKey(name);
    PropertyAttributes flags = own ? object.attributes(name) : null;
    BindingCell cell = variables.cells.get(name);
    if (own && !flags.configurable()) {
      if (cell != null) cell.value = fn;
      else JsProxy.put(realm, object, name, fn, object);
      return false;
    }
    boolean added = cell == null;
    if (added) {
      cell = new BindingCell(false, fn);
      variables.cells.put(name, cell);
    } else cell.value = fn;
    // Configurable, so a later script can delete it or declare the name with let.
    cell.variable = cell.intrinsic = true;
    object.properties.put(name, cell);
    object.setAttributes(name, new PropertyAttributes(true, true, true));
    return added;
  }

  // A var leaves an existing global property alone, even an accessor.
  private static boolean globalVar(RuntimeRealm realm, Environment variables, String name) {
    var object = realm.globalObject;
    if (variables.cells.containsKey(name) || object.properties.containsKey(name)) return false;
    BindingCell cell = new BindingCell(false, UNDEFINED);
    cell.variable = cell.intrinsic = true;
    variables.cells.put(name, cell);
    object.properties.put(name, cell);
    object.setAttributes(name, new PropertyAttributes(true, true, true));
    return true;
  }

  // The scope that var declarations of the caller go to. This is the global scope, the variable
  // scope of an enclosing eval or the function's own scope. For a host command, it is the scope of
  // the command, which keeps its vars. A function with parameter expressions declares its body's
  // vars in a scope below the parameters.
  static Environment variableScope(RuntimeRealm realm, Frame caller) {
    Environment below = null;
    for (Environment e = caller.env; ; below = e, e = e.parent) {
      if (e == null) return realm.globals;
      if (e.cells == realm.globals.cells || caller.callee == null && e.cells.containsKey("@origin"))
        return e;
      if (e.cells.get(VARIABLES) instanceof BindingCell scope
          && scope.value instanceof Environment variables) return variables;
      if (caller.callee != null && e.parent == caller.callee.outer)
        return parameterBody(caller.code) >= 0 && !inParameters(caller) ? below : e;
    }
  }

  /** Whether sloppy eval code from the caller declares its vars in a function's scope. */
  public static boolean inFunction(RuntimeRealm realm, Frame caller) {
    return variableScope(realm, caller).cells != realm.globals.cells;
  }

  /** Whether the caller runs inside a with statement. */
  public static boolean inWith(Frame caller) {
    for (Environment e = caller.env; e != null; e = e.parent) if (e.with != null) return true;
    return false;
  }

  // Whether e is the scope of sloppy eval code.
  static boolean declaresInto(Environment e) {
    return e.cells.containsKey(VARIABLES);
  }

  // Whether the caller is still in its parameter expressions.
  private static boolean inParameters(Frame caller) {
    if (caller.callee == null) return false;
    int body = parameterBody(caller.code);
    return body >= 0 && caller.pc <= body;
  }

  private static int parameterBody(Code code) {
    var instructions = code.instructions();
    for (int pc = 0; pc < instructions.size(); pc++) {
      Instruction i = instructions.get(pc);
      if (i.op() == Op.ENTER && i.left() > 0) return pc;
    }
    return -1;
  }
}
