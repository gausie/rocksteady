package ie.gaus.rocksteady.internal.runtime;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.runtime.RuntimeRealm.DECLINED;
import static ie.gaus.rocksteady.internal.runtime.Values.EMPTY;
import static ie.gaus.rocksteady.internal.runtime.Values.typeOf;

import ie.gaus.rocksteady.internal.builtins.JsProxy;
import ie.gaus.rocksteady.internal.diagnostics.Probes;
import ie.gaus.rocksteady.internal.ir.Instructions;
import ie.gaus.rocksteady.internal.ir.Instructions.Binding;
import ie.gaus.rocksteady.internal.ir.Instructions.Instruction;
import ie.gaus.rocksteady.internal.objects.CachePolicy;
import ie.gaus.rocksteady.internal.objects.PropertyAttributes;
import ie.gaus.rocksteady.internal.runtime.Functions.Brand;
import ie.gaus.rocksteady.internal.runtime.Functions.Closure;
import java.util.Map;

/// The names of a realm: the declarations, the lookups, the assignments and the name caches of
/// optimized code.
///
/// A name cache keeps a [NameHit] for each name site. A hit is valid while the binding epoch of the
/// realm and the environment that the search started from stay the same. Each change that adds a
/// binding to an environment that code can already have searched, or removes a binding, calls
/// [#bindingsChanged]. This makes all hits of the realm stale. A new binding in the global scope
/// does not change the epoch. The global scope has no outer scope, so the binding cannot shadow a
/// cell that a hit keeps. A binding that replaces a cell of the global scope changes the epoch.
///
/// A closure keeps the hits from its own outer scope. A frame keeps the hits from a scope of its
/// call, so that the scope and its data become free when the call returns. The caches live on the
/// closure or the frame, so shared generated code never keeps a realm alive.
///
/// The epoch stays on the realm. The methods are static and take the realm first. Thus a call has
/// the same size as a call of a realm method, and the JIT inlines the same methods.
public final class Scopes {
  private Scopes() {}

  /// Makes all cached name lookups of the realm stale. Call this when an environment that code can
  /// already have searched gets or loses a binding.
  ///
  /// @param realm the realm of the environment
  public static void bindingsChanged(RuntimeRealm realm) {
    realm.bindingEpoch++;
  }

  /// The binding epoch, which frameless code compares with a cached [NameHit].
  ///
  /// @param realm the realm of the code
  /// @return the epoch
  public static long bindingEpoch(RuntimeRealm realm) {
    return realm.bindingEpoch;
  }

  /// Forgets the binding of a deleted global property, so that the name does not resolve.
  ///
  /// @param realm the realm of the global object
  /// @param key the key of the property
  /// @param cell the cell of the property
  public static void globalRemoved(RuntimeRealm realm, Object key, BindingCell cell) {
    if (key instanceof String name && realm.globals.cells.remove(name, cell))
      bindingsChanged(realm);
  }

  // ------------------------------------------------------------ declarations

  /// Declares the bindings of a script, function, block or strict eval. Sloppy eval code uses
  /// EvalScope.
  ///
  /// @param realm the realm of the frame
  /// @param f the frame that enters the scope
  /// @param instruction the instruction that holds the bindings
  @SuppressWarnings("unchecked")
  public static void enter(RuntimeRealm realm, Frame f, Instruction instruction) {
    var bindings = (Map<String, Binding>) instruction.data();
    boolean parameterBody = instruction.left() != 0;
    boolean body = f.pc == 1 && instruction.right() == 0;
    boolean instantiateVars = (parameterBody || body) && !f.code.vars().isEmpty();
    boolean blockFunctions = body && !f.code.blockFunctions().isEmpty();
    // A parameter body always gets its scope: sloppy eval code in it declares vars there.
    if (bindings.isEmpty() && !instantiateVars && !parameterBody && !blockFunctions) return;
    // Bindings added to an environment that already exists can shadow cached lookups. The first
    // instruction of a call whose variables are not in registers adds them to the scope that
    // Calls.buildFrame made for this call. No lookup has used that scope yet, so the caches stay
    // valid. A module or eval code adds to a scope that other code can have searched. So does a
    // call that runs in the scope of its closure. A script adds to the global scope, which
    // has no outer scope to shadow. Only a binding that replaces a cell makes the caches stale.
    if (f.pc != 1) f.env = new Environment(f.env);
    else if (f.env.cells != realm.globals.cells && (f.callee == null || f.env == f.callee.outer)) {
      bindingsChanged(realm);
      if (realm.probe != null) Probes.scopeEntered(realm, f);
    }
    var globalObject = realm.globalObject;
    boolean global = f.env.cells == realm.globals.cells;
    for (var entry : bindings.entrySet()) {
      String name = entry.getKey();
      var existing = f.env.cells.get(name);
      if (global) {
        boolean function = entry.getValue().function() != null;
        if (function && !globalObject.extensible && !globalObject.properties.containsKey(name))
          throw new GuestException(
              "TypeError", "Nonextensible global object", GuestException.Origin.GLOBAL_DECLARATION);
        if (globalObject.properties.containsKey(name)) {
          PropertyAttributes flags = globalObject.attributes(name);
          if (!flags.configurable() && (!function || !flags.writable() || !flags.enumerable()))
            throw new GuestException(
                function ? "TypeError" : "SyntaxError",
                "Restricted global " + name,
                GuestException.Origin.GLOBAL_DECLARATION);
        }
        if (existing != null && existing.intrinsic) {
          existing.get();
          continue;
        }
      }
      if (existing != null && !(entry.getValue().function() != null && existing.variable))
        throw new GuestException("SyntaxError", "Duplicate " + entry.getKey());
    }
    if (instantiateVars) {
      for (String id : f.code.vars()) {
        var prior = f.env.cells.get(id);
        if (global && !globalObject.extensible && !globalObject.properties.containsKey(id))
          throw new GuestException(
              "TypeError", "Nonextensible global object", GuestException.Origin.GLOBAL_DECLARATION);
        if (global && prior != null && !prior.variable)
          throw new GuestException("SyntaxError", "Duplicate " + id);
      }
      for (String id : f.code.vars()) {
        BindingCell variable =
            f.env.cells.computeIfAbsent(id, k -> new BindingCell(false, UNDEFINED));
        if (parameterBody) {
          BindingCell parameter = f.env.parent.cells.get(id);
          if (parameter != null) variable.value = parameter.value;
        }
        variable.variable = true;
        if (global) {
          if (!globalObject.properties.containsKey(id)) {
            globalObject.properties.put(id, variable);
            globalObject.setAttributes(id, new PropertyAttributes(true, true, false));
          }
        }
      }
    }
    for (var entry : bindings.entrySet()) {
      Binding binding = entry.getValue();
      if (entry.getKey().startsWith("#")) {
        f.env.cells.put(entry.getKey(), new BindingCell(true, new Brand()));
        continue;
      }
      Object v = binding.function() == null ? EMPTY : new Closure(realm, binding.function(), f.env);
      if (v instanceof Closure fn)
        fn.properties.put("name", entry.getKey().equals("*default*") ? "default" : entry.getKey());
      var cell = new BindingCell(binding.constant(), v);
      cell.variable = binding.function() != null;
      if (f.env.cells.put(entry.getKey(), cell) != null && global) {
        bindingsChanged(realm);
        if (realm.probe != null)
          Probes.variablesChanged(realm, Probes.CHANGE_REDECLARE, entry.getKey());
      }
      if (global && cell.variable) {
        globalObject.properties.put(entry.getKey(), cell);
        globalObject.setAttributes(entry.getKey(), new PropertyAttributes(true, true, false));
      }
    }
    if (blockFunctions) BlockFunctionVars.declareScript(realm, f.env, f.code.blockFunctions());
  }

  // ------------------------------------------------------------ lookups and assignments

  /// Reads a name into a register. Generated code calls this method for the GET instruction at
  /// `f.pc`.
  ///
  /// @param realm the realm of the frame
  /// @param f the frame of the instruction
  public static void get(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    var d = i.dest();
    var data = i.data();
    var r = f.regs;
    BindingCell cell = f.env.find((String) data);
    if (cell != null) r[d] = cell.get();
    else if (realm.globalObject.has(data)) r[d] = realm.read(realm.globalObject, data);
    else
      throw new GuestException(
          "ReferenceError",
          "Unknown " + data + " at offset " + i.offset(),
          GuestException.Origin.UNBOUND_READ);
  }

  /// Finds the environment or object that holds a name, for a later read or call. Generated code
  /// calls this method for the RESOLVE instruction at `f.pc`.
  ///
  /// @param realm the realm of the frame
  /// @param f the frame of the instruction
  public static void resolve(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    f.regs[i.dest()] = resolve(realm, f.env, (String) i.data());
  }

  // A reference: the environment that holds the name, the global environment for a property of
  // the global object, or FALSE when nothing does. SET and GET_RESOLVED use it later without a
  // second search, as the spec does when code runs between resolution and use.
  private static Object resolve(RuntimeRealm realm, Environment env, String name) {
    for (Environment e = env; e != null; e = e.parent)
      if (e.with == null ? e.cells.containsKey(name) : e.with.has(name))
        return e.cells == realm.globals.cells ? realm.globals : e;
    return realm.globalObject.has(name) ? realm.globals : Boolean.FALSE;
  }

  /// Reads a name through the reference that RESOLVE made. Generated code calls this method for the
  /// GET_RESOLVED instruction at `f.pc`.
  ///
  /// @param realm the realm of the frame
  /// @param f the frame of the instruction
  public static void getResolved(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    String name = (String) i.data();
    Object ref = i.left() < 0 ? resolve(realm, f.env, name) : f.regs[i.left()];
    f.regs[i.dest()] =
        switch (i.right()) {
          case Instructions.RESOLVED_THIS ->
              ref instanceof Environment e && e.with != null ? e.with.object : UNDEFINED;
          case Instructions.RESOLVED_TYPE ->
              ref == Boolean.FALSE ? "undefined" : typeOf(resolved(realm, ref, i));
          default -> resolved(realm, ref, i);
        };
  }

  // GetValue of a reference.
  private static Object resolved(RuntimeRealm realm, Object ref, Instruction i) {
    String name = (String) i.data();
    if (ref instanceof Environment env) {
      if (env.with != null) return env.with.value(name, i.strict());
      BindingCell cell = env.cells.get(name);
      if (cell != null) {
        if (cell.value == EMPTY)
          throw new GuestException(
              "ReferenceError", "Uninitialized " + name, GuestException.Origin.UNINITIALIZED);
        return cell.get();
      }
      if (env == realm.globals && (realm.globalObject.has(name) || !i.strict()))
        return realm.read(realm.globalObject, name);
    }
    throw new GuestException(
        "ReferenceError",
        "Unknown " + name + " at offset " + i.offset(),
        GuestException.Origin.UNBOUND_READ);
  }

  /// Assigns a register to a name. Generated code calls this method for the SET instruction at
  /// `f.pc`.
  ///
  /// @param realm the realm of the frame
  /// @param f the frame of the instruction
  public static void set(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    var a = i.left();
    var data = i.data();
    var r = f.regs;

    Environment from = f.env;
    if (i.right() != 0) {
      Object ref = r[i.right() - 1];
      if (Boolean.FALSE.equals(ref)) {
        if (!i.strict()) {
          implicitGlobal(realm, (String) data, r[a]);
          return;
        }
        throw new GuestException(
            "ReferenceError",
            "Unresolvable assignment " + data,
            GuestException.Origin.UNBOUND_WRITE);
      }
      if (ref instanceof Environment env) {
        if (env != realm.globals) {
          assign(realm, env, (String) data, r[a], i.strict());
          return;
        }
        from = realm.globals;
      }
    }
    var cell = from.writable((String) data);
    if (cell == null) {
      var globalObject = realm.globalObject;
      if (!globalObject.has(data) && i.strict())
        throw new GuestException("ReferenceError", "Unknown " + data);
      if (!JsProxy.put(realm, globalObject, data, r[a], globalObject) && i.strict())
        throw new GuestException("TypeError", "Global assignment rejected");
      return;
    }
    if (cell.constant) {
      if (cell.silent && !i.strict()) return;
      throw new GuestException("TypeError", "Assignment to constant " + data);
    }
    cell.set(r[a], i.strict());
  }

  // PutValue to a reference that RESOLVE made in an environment other than the global one.
  private static void assign(
      RuntimeRealm realm, Environment env, String name, Object value, boolean strict) {
    if (env.with != null) {
      env.with.set(name, value, strict);
      return;
    }
    BindingCell cell = env.cells.get(name);
    if (cell == null) {
      // Code deleted a binding that sloppy eval made after the reference found it.
      if (strict) throw new GuestException("ReferenceError", "Unknown " + name);
      cell = new BindingCell(false, value);
      cell.variable = cell.deletable = true;
      env.cells.put(name, cell);
      bindingsChanged(realm);
      if (realm.probe != null) Probes.variablesChanged(realm, Probes.CHANGE_GLOBAL, name);
      return;
    }
    if (!env.imports.isEmpty() && env.imports.contains(name))
      throw new GuestException("TypeError", "Cannot assign import");
    if (cell.value == EMPTY)
      throw new GuestException(
          "ReferenceError", "Uninitialized " + name, GuestException.Origin.UNINITIALIZED);
    if (cell.constant) {
      if (cell.silent && !strict) return;
      throw new GuestException("TypeError", "Assignment to constant " + name);
    }
    cell.set(value, strict);
  }

  // A sloppy assignment to an unresolvable name. The binding is a deletable global property,
  // kept in a cell like a var so that later reads hit the name caches.
  private static void implicitGlobal(RuntimeRealm realm, String name, Object value) {
    if (!realm.globalObject.extensible) return;
    BindingCell cell = new BindingCell(false, value);
    cell.intrinsic = cell.variable = true;
    // The name had no binding, so the name caches stay valid.
    realm.globals.cells.put(name, cell);
    realm.globalObject.properties.put(name, cell);
  }

  // The delete operator on an identifier, which only sloppy code has: whether the binding is gone.
  static boolean delete(RuntimeRealm realm, Environment from, String name) {
    var globals = realm.globals;
    var globalObject = realm.globalObject;
    for (Environment env = from; env != null && env.cells != globals.cells; env = env.parent) {
      if (env.with != null) {
        if (!env.with.has(name)) continue;
        return env.with.delete(name);
      }
      BindingCell cell = env.cells.get(name);
      if (cell == null) continue;
      if (cell.deletable) {
        env.cells.remove(name);
        bindingsChanged(realm);
        if (realm.probe != null) Probes.variablesChanged(realm, Probes.CHANGE_DELETE, name);
      }
      return cell.deletable;
    }
    BindingCell global = globals.cells.get(name);
    // A lexical declaration is not a global object property, and code cannot delete it.
    if (global != null && globalObject.properties.get(name) != global
        || !globalObject.attributes(name).configurable()) return false;
    globals.cells.remove(name);
    bindingsChanged(realm);
    if (realm.probe != null) Probes.variablesChanged(realm, Probes.CHANGE_DELETE, name);
    globalObject.remove(name);
    return true;
  }

  // ------------------------------------------------------------ name caches of framed code

  /// A name that cachedGet already caches for this scope, as the framed entry reads it first.
  ///
  /// @param realm the realm of the frame
  /// @param f the frame
  /// @param site the name site
  /// @param pc the position of the GET
  /// @return the value after the step at pc, or DECLINED without a step for cachedGet to do the
  ///   whole thing
  public static Object framedGet(RuntimeRealm realm, Frame f, int site, int pc) {
    Object[] cache = names(f);
    if (cache != null
        && cache[site] instanceof NameHit hit
        && hit.env == f.env
        && hit.epoch == realm.bindingEpoch) {
      Object value = hit.cell.value;
      if (value != EMPTY && !(value instanceof LazyBinding)) {
        hit.misses = 0;
        f.pc = pc;
        if (realm.exact) Steps.pay(realm);
        return value;
      }
    }
    return DECLINED;
  }

  // The name cache for the scope of the frame: the closure's for its outer scope, else the
  // frame's.
  private static Object[] names(Frame f) {
    Closure c = f.callee;
    return c == null ? null : f.env == c.outer ? c.names : f.names;
  }

  /// GET from optimized code. A closure caches the binding each site found, so later calls from the
  /// same scope skip the search.
  ///
  /// @param realm the realm of the frame
  /// @param f the frame, at the GET
  /// @param site the name site
  /// @param sites the number of name sites of the code
  public static void cachedGet(RuntimeRealm realm, Frame f, int site, int sites) {
    Closure c = f.callee;
    Object[] cache = names(f);
    if (cache != null && cache[site] instanceof NameHit hit) {
      if (hit.env == f.env && hit.epoch == realm.bindingEpoch) {
        Object value = hit.cell.value;
        if (value != EMPTY && !(value instanceof LazyBinding)) {
          hit.misses = 0;
          Steps.instructionStep(realm);
          f.regs[f.code.instructions().get(f.pc++).dest()] = value;
          return;
        }
      } else if (++hit.misses > CachePolicy.NAME_MISSES) {
        if (realm.probe != null) Probes.nameMiss(realm, f.code, site, Probes.NAME_STOPPED);
        get(realm, f);
        return;
      }
    }
    var i = f.code.instructions().get(f.pc);
    get(realm, f);
    if (c == null) return;
    fill(realm, c, f, f.env, site, sites, (String) i.data(), false);
  }

  // Searches from env for name and keeps the cell that it finds in the site of the name cache of
  // env: the closure's for its outer scope, else the frame's. Gives the hit, or null.
  private static NameHit fill(
      RuntimeRealm realm,
      Closure c,
      Frame f,
      Environment env,
      int site,
      int sites,
      String name,
      boolean writes) {
    if (realm.probe != null) return observed(realm, c, f, env, site, sites, name, writes);
    return search(realm, c, f, env, site, sites, name, writes);
  }

  // fill in a realm with the diagnostic mode, which tells the probe why the cache misses.
  private static NameHit observed(
      RuntimeRealm realm,
      Closure c,
      Frame f,
      Environment env,
      int site,
      int sites,
      String name,
      boolean writes) {
    Object[] cache = f == null || env == c.outer ? c.names : f.names;
    boolean stale = cache != null && cache[site] instanceof NameHit;
    NameHit hit = search(realm, c, f, env, site, sites, name, writes);
    int why = hit != null ? stale ? Probes.NAME_STALE : -1 : missed(env, name, writes);
    if (why >= 0) Probes.nameMiss(realm, c.code, site, why);
    return hit;
  }

  // Why search finds no cell that the cache can keep. This follows search.
  private static int missed(Environment env, String name, boolean writes) {
    for (Environment e = env; e != null; e = e.parent) {
      if (e.with != null) return Probes.NAME_WITH;
      BindingCell cell = e.cells.get(name);
      if (cell == null) continue;
      if (cell.getClass() != BindingCell.class) return Probes.NAME_SPECIAL;
      return Probes.NAME_CONSTANT;
    }
    return Probes.NAME_GLOBAL;
  }

  // The search of fill. Only bindings in ordinary environments: global object properties and with
  // objects can change without a new epoch. A site that writes keeps only a cell that a SET can
  // change with no other effect: not a constant and not an import.
  private static NameHit search(
      RuntimeRealm realm,
      Closure c,
      Frame f,
      Environment env,
      int site,
      int sites,
      String name,
      boolean writes) {
    for (Environment e = env; e != null; e = e.parent) {
      if (e.with != null) return null;
      BindingCell cell = e.cells.get(name);
      if (cell == null) continue;
      if (cell.getClass() != BindingCell.class) return null;
      if (writes && (cell.constant || !e.imports.isEmpty() && e.imports.contains(name)))
        return null;
      boolean outer = f == null || env == c.outer;
      Object[] cache = outer ? c.names : f.names;
      if (cache == null) {
        cache = new Object[sites];
        if (outer) c.names = cache;
        else f.names = cache;
      }
      NameHit hit = cache[site] instanceof NameHit old ? old : new NameHit();
      hit.env = env;
      hit.cell = cell;
      hit.epoch = realm.bindingEpoch;
      // The reference that resolve gives for this binding.
      hit.holder = e.cells == realm.globals.cells ? realm.globals : e;
      cache[site] = hit;
      return hit;
    }
    return null;
  }

  // ------------------------------------------------------------ name caches of frameless code

  /// A cached name lookup of a call without a frame, at the exact level.
  ///
  /// @param realm the realm of the closure
  /// @param f the activation of the call, or null
  /// @param c the closure of the call
  /// @param site the name site
  /// @param sites the number of name sites of the code
  /// @param pc the position of the GET
  /// @return the value after the step at pc, or DECLINED without a step for cachedGet to do the
  ///   whole thing
  public static Object framelessGet(
      RuntimeRealm realm, Activation f, Closure c, int site, int sites, int pc) {
    Object value = framelessGetCoarse(realm, c, site, sites, pc);
    return value == DECLINED || Steps.payAt(realm, f, pc) ? value : DECLINED;
  }

  /// framelessGet at the coarse level, which takes no step for a name. Frameless code first does
  /// the test of a hit itself (see FramelessEmitter.emitNameGet) and calls this on a miss.
  ///
  /// @param realm the realm of the closure
  /// @param c the closure of the call
  /// @param site the name site
  /// @param sites the number of name sites of the code
  /// @param pc the position of the GET
  /// @return the value, or DECLINED
  public static Object framelessGetCoarse(
      RuntimeRealm realm, Closure c, int site, int sites, int pc) {
    Object[] cache = c.names;
    NameHit hit =
        cache != null
                && cache[site] instanceof NameHit cached
                && cached.env == c.outer
                && cached.epoch == realm.bindingEpoch
            ? cached
            : fill(
                realm,
                c,
                null,
                c.outer,
                site,
                sites,
                (String) c.code.instructions().get(pc).data(),
                false);
    if (hit == null) return DECLINED;
    Object value = hit.cell.value;
    if (value == EMPTY || value instanceof LazyBinding) return DECLINED;
    hit.misses = 0;
    return value;
  }

  // The cached binding of a name site of a call without a frame, which reads its closure's
  // scope, or null. A fresh closure then needs no frame to fill its cache.
  private static NameHit framelessHit(
      RuntimeRealm realm, Closure c, int site, int sites, int pc, boolean writes) {
    Object[] cache = c.names;
    if (cache != null
        && cache[site] instanceof NameHit cached
        && cached.env == c.outer
        && cached.epoch == realm.bindingEpoch) return cached;
    String name = (String) c.code.instructions().get(pc).data();
    return fill(realm, c, null, c.outer, site, sites, name, writes);
  }

  /// RESOLVE of a name that an environment holds, as the framed RESOLVE finds it. A with object,
  /// the global object and a missing name can change without a new epoch, so these give DECLINED
  /// without a step.
  ///
  /// @param realm the realm of the closure
  /// @param f the activation of the call, or null
  /// @param c the closure of the call
  /// @param site the name site
  /// @param sites the number of name sites of the code
  /// @param pc the position of the RESOLVE
  /// @return the reference after the step at pc, or DECLINED
  public static Object framelessResolve(
      RuntimeRealm realm, Activation f, Closure c, int site, int sites, int pc) {
    Object holder = framelessResolveCoarse(realm, c, site, sites, pc);
    return holder == DECLINED || Steps.payAt(realm, f, pc) ? holder : DECLINED;
  }

  /// framelessResolve at the coarse level, which takes no step for a name.
  ///
  /// @param realm the realm of the closure
  /// @param c the closure of the call
  /// @param site the name site
  /// @param sites the number of name sites of the code
  /// @param pc the position of the RESOLVE
  /// @return the reference, or DECLINED
  public static Object framelessResolveCoarse(
      RuntimeRealm realm, Closure c, int site, int sites, int pc) {
    NameHit hit = framelessHit(realm, c, site, sites, pc, false);
    if (hit == null) return DECLINED;
    hit.misses = 0;
    return hit.holder;
  }

  /// SET of a cached binding. It is the same cell that the framed SET finds. A binding in its
  /// temporal dead zone, or a reference to a different binding, gives false before any effect, and
  /// the framed SET does the step.
  ///
  /// @param realm the realm of the closure
  /// @param f the activation of the call, or null
  /// @param c the closure of the call
  /// @param ref the reference that RESOLVE gave, or null if the SET resolves the name itself
  /// @param value the value to write
  /// @param site the name site
  /// @param sites the number of name sites of the code
  /// @param pc the position of the SET
  /// @return true if the SET wrote the value
  public static boolean framelessSet(
      RuntimeRealm realm,
      Activation f,
      Closure c,
      Object ref,
      Object value,
      int site,
      int sites,
      int pc) {
    BindingCell cell = framelessCell(realm, c, ref, site, sites, pc);
    if (cell == null || !Steps.payAt(realm, f, pc)) return false;
    cell.value = value;
    return true;
  }

  /// framelessSet at the coarse level, which takes no step for a name.
  ///
  /// @param realm the realm of the closure
  /// @param c the closure of the call
  /// @param ref the reference that RESOLVE gave, or null if the SET resolves the name itself
  /// @param value the value to write
  /// @param site the name site
  /// @param sites the number of name sites of the code
  /// @param pc the position of the SET
  /// @return true if the SET wrote the value
  public static boolean framelessSetCoarse(
      RuntimeRealm realm, Closure c, Object ref, Object value, int site, int sites, int pc) {
    BindingCell cell = framelessCell(realm, c, ref, site, sites, pc);
    if (cell == null) return false;
    cell.value = value;
    return true;
  }

  // The cell that framelessSet writes, or null if the framed SET must do the step.
  private static BindingCell framelessCell(
      RuntimeRealm realm, Closure c, Object ref, int site, int sites, int pc) {
    NameHit hit = framelessHit(realm, c, site, sites, pc, true);
    if (hit == null || ref != null && ref != hit.holder || hit.cell.value == EMPTY) return null;
    hit.misses = 0;
    return hit.cell;
  }
}
