package ie.gaus.rocksteady.internal.runtime;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.runtime.RuntimeRealm.functionRealm;
import static ie.gaus.rocksteady.internal.runtime.RuntimeRealm.tooDeep;
import static ie.gaus.rocksteady.internal.runtime.Values.EMPTY;
import static ie.gaus.rocksteady.internal.runtime.Values.arg;
import static ie.gaus.rocksteady.internal.runtime.Values.integer;
import static ie.gaus.rocksteady.internal.runtime.Values.propertyKey;

import ie.gaus.rocksteady.internal.binary.TypedArray;
import ie.gaus.rocksteady.internal.builtins.ArrayBuiltins;
import ie.gaus.rocksteady.internal.builtins.ErrorBuiltins;
import ie.gaus.rocksteady.internal.builtins.JsProxy;
import ie.gaus.rocksteady.internal.builtins.NumberBuiltins;
import ie.gaus.rocksteady.internal.builtins.ObjectBuiltins;
import ie.gaus.rocksteady.internal.builtins.PromiseBuiltins;
import ie.gaus.rocksteady.internal.builtins.StringBuiltins;
import ie.gaus.rocksteady.internal.builtins.SymbolBuiltins;
import ie.gaus.rocksteady.internal.diagnostics.Probes;
import ie.gaus.rocksteady.internal.ir.ClassBody;
import ie.gaus.rocksteady.internal.ir.Instructions.Code;
import ie.gaus.rocksteady.internal.ir.Instructions.Instruction;
import ie.gaus.rocksteady.internal.ir.Instructions.Op;
import ie.gaus.rocksteady.internal.ir.NamedFunction;
import ie.gaus.rocksteady.internal.ir.PrivateName;
import ie.gaus.rocksteady.internal.ir.Template;
import ie.gaus.rocksteady.internal.modules.ModuleNamespace;
import ie.gaus.rocksteady.internal.modules.Origin;
import ie.gaus.rocksteady.internal.objects.ArrayMap;
import ie.gaus.rocksteady.internal.objects.ElementSites;
import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.objects.ObjectLiterals.Elements;
import ie.gaus.rocksteady.internal.objects.ObjectLiterals.Keys;
import ie.gaus.rocksteady.internal.objects.ObjectLiterals.Layout;
import ie.gaus.rocksteady.internal.objects.ObjectLiterals.Literal;
import ie.gaus.rocksteady.internal.objects.PropertyAccessor;
import ie.gaus.rocksteady.internal.objects.PropertyAttributes;
import ie.gaus.rocksteady.internal.objects.ShapedMap;
import ie.gaus.rocksteady.internal.objects.Symbol;
import ie.gaus.rocksteady.internal.regexp.RegExp;
import ie.gaus.rocksteady.internal.runtime.Errors.ErrorConstructor;
import ie.gaus.rocksteady.internal.runtime.Functions.Bound;
import ie.gaus.rocksteady.internal.runtime.Functions.Brand;
import ie.gaus.rocksteady.internal.runtime.Functions.Builtin;
import ie.gaus.rocksteady.internal.runtime.Functions.Closure;
import ie.gaus.rocksteady.internal.runtime.Functions.DerivedThis;
import ie.gaus.rocksteady.internal.runtime.Functions.TargetConstructor;
import java.math.BigInteger;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/// The instructions that make and change objects: literals, property reads, writes, definitions and
/// deletions, functions, classes, `this`, `super` and private names. Construction of a framed call
/// starts here too, because it shares the base constructor call with `super`. Optimized code
/// without a frame calls the `frameless` methods for literals.
///
/// Generated code calls the `opNAME` method of an instruction through the target that
/// `BytecodeLinkage.operation` gives. Baseline code calls it for each instruction, and optimized
/// code for each instruction that it does not specialize. Each method takes the step of its
/// instruction with [RuntimeRealm#next]. The methods are static and take the realm first. Thus a
/// call has the same size as a call of a realm method, and the JIT inlines the same methods.
public final class ObjectOps {
  private ObjectOps() {}

  public static void opTEMPLATE(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    Template t = (Template) i.data();
    // Instances that share a module body must not share its tagged template sites.
    Map<Template, JsObject> sites;
    if (t.module()) {
      var origin = (Origin) f.env.resolve("@origin").value;
      if (origin.sites == null) origin.sites = new IdentityHashMap<>();
      sites = origin.sites;
    } else {
      if (realm.templateSites == null) realm.templateSites = new IdentityHashMap<>();
      sites = realm.templateSites;
    }
    JsObject array = sites.get(t);
    if (array == null) {
      array = realm.elements(t.cooked().toArray());
      JsObject raw = realm.elements(t.raw().toArray());
      ObjectBuiltins.integrity(realm, raw, true, false);
      array.properties.put("raw", raw);
      array.setAttributes("raw", PropertyAttributes.FIXED);
      ObjectBuiltins.integrity(realm, array, true, false);
      sites.put(t, array);
    }
    f.regs[i.dest()] = array;
  }

  public static void opREGEXP(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    realm.regexes();
    f.regs[i.dest()] = new RegExp(realm, (RegExp.Literal) i.data());
  }

  public static void opARRAY(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    f.regs[i.dest()] = literal(realm, i);
  }

  public static void opOBJECT(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    f.regs[i.dest()] = literal(realm, i);
  }

  // The value of an OBJECT or ARRAY instruction.
  private static JsObject literal(RuntimeRealm realm, Instruction i) {
    var data = i.data();
    if (i.op() == Op.OBJECT)
      return data instanceof Layout initial
          ? initial.instantiate(realm)
          : data instanceof Keys keys ? keys.instantiate(realm) : new Literal(realm);
    if (data instanceof Elements initial) {
      if (realm.arrayConstructor == null) ArrayBuiltins.arrays(realm);
      var result = new JsObject(realm, realm.arrayPrototype, initial.instantiate(realm));
      result.array = true;
      return result;
    }
    return realm.array((Integer) data);
  }

  // Instructions that take nothing from a frame but their operands and their position.
  private static Instruction step(RuntimeRealm realm, Activation f, int pc) {
    f.pc = pc;
    if (realm.exact) Steps.payStep(realm, f);
    f.pc = pc + 1;
    return f.callee.code.instructions().get(pc);
  }

  public static Object framelessLiteral(RuntimeRealm realm, Activation f, int pc) {
    return literal(realm, step(realm, f, pc));
  }

  public static void opDEFINE(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    var a = i.left();
    var b = i.right();
    var data = i.data();
    var r = f.regs;
    define(realm, i, r[a], data instanceof Integer slot ? r[slot] : null, r[b]);
  }

  private static void define(
      RuntimeRealm realm, Instruction i, Object target, Object computed, Object value) {
    Object data = i.data();
    if (data instanceof Double index) {
      // An element of an array literal. The array is new and has no holes before realm index
      // unless the literal has an elision. Thus the element usually goes at the end of the dense
      // part.
      var array = (JsObject) target;
      if (array.properties instanceof ArrayMap elements
          && elements.appendAt(index.longValue(), value)) return;
      array.write(Values.integerString(index.longValue()), value);
      return;
    }
    Object key = data instanceof Integer ? propertyKey(computed) : data;
    ((JsObject) target).write(key, value);
  }

  public static void framelessDefine(
      RuntimeRealm realm, Activation f, Object target, Object computed, Object value, int pc) {
    define(realm, step(realm, f, pc), target, computed, value);
  }

  public static void opAPPEND(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    append(realm, i, (JsObject) f.regs[i.left()], f.regs[i.right()]);
  }

  private static void append(RuntimeRealm realm, Instruction i, JsObject array, Object value) {
    int index = integer(array.get("length"));
    switch ((int) i.data()) {
      case 0 -> array.write(Values.integerString(index), value);
      case 1 -> {
        Cursor it = new Cursor(realm, value, false);
        while (!it.done) {
          Object item = it.step(false);
          if (!it.done) array.write(Values.integerString(index++), item);
        }
      }
      case 2 -> array.write("length", index + 1d);
    }
  }

  public static void framelessAppend(
      RuntimeRealm realm, Activation f, Object array, Object value, int pc) {
    append(realm, step(realm, f, pc), (JsObject) array, value);
  }

  public static void opGETTER(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    var a = i.left();
    var b = i.right();
    var data = i.data();
    var r = f.regs;

    if (data instanceof Integer slot) data = propertyKey(r[slot]);
    var props = ((JsObject) r[a]).properties;
    PropertyAccessor prior =
        props.get(data) instanceof PropertyAccessor acc ? acc : new PropertyAccessor(null, null);
    Closure fn = (Closure) r[b];
    props.put(
        data,
        i.op() == Op.GETTER
            ? new PropertyAccessor(fn, prior.write())
            : new PropertyAccessor(prior.read(), fn));
  }

  public static void opPUT(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    var a = i.left();
    var b = i.right();
    var data = i.data();
    var r = f.regs;

    if (r[a] == null || r[a] == UNDEFINED) throw new GuestException("TypeError", "Nullish base");
    // An element of an array or a typed array does not need a string key.
    if (data instanceof Integer slot
        && i.dest() == 0
        && r[slot] instanceof Double n
        && ElementSites.target(r[a], n, r[b]) instanceof Object target) {
      ElementSites.store(target, n.intValue(), r[b]);
      return;
    }
    Object key = data instanceof Integer slot ? propertyKey(r[slot]) : data;
    if (key instanceof PrivateName p) {
      key = f.env.resolve(p.id()).value;
      if (!(r[a] instanceof JsObject receiver) || !receiver.properties.containsKey(key))
        throw new GuestException("TypeError", "Invalid private receiver");
    }
    // Sloppy code ignores a failed assignment. It reads its mode only where strict code throws.
    if (i.dest() > 0 || !(r[a] instanceof JsObject)) {
      Object receiver = i.dest() > 0 ? r[i.dest() - 1] : r[a];
      JsObject base = i.dest() > 0 ? realm.requireObject(r[a]) : realm.box(r[a]).prototype;
      if (!JsProxy.put(realm, base, key, r[b], receiver) && i.strict())
        throw new GuestException("TypeError", "Property assignment rejected");
      return;
    }
    JsObject o = (JsObject) r[a];
    if (!(key instanceof Brand) && o instanceof JsProxy proxy) {
      if (!JsProxy.put(realm, proxy, key, r[b], proxy) && i.strict())
        throw new GuestException("TypeError", "Proxy rejected assignment");
      return;
    }
    if (o instanceof TypedArray t && t.indexed(key)) {
      if (!t.store(key, r[b]) && i.strict())
        throw new GuestException("TypeError", "Immutable typed array");
      return;
    }
    if (o instanceof ModuleNamespace) {
      if (!i.strict()) return;
      throw new GuestException("TypeError", "Read-only namespace");
    }
    if (!(key instanceof Brand) && !o.properties.containsKey(key)) {
      JsObject proto = o.prototype;
      for (; proto != null; proto = proto.prototype) {
        if (proto instanceof JsProxy || proto instanceof TypedArray typed && typed.indexed(key)) {
          if (!JsProxy.put(realm, proto, key, r[b], o) && i.strict())
            throw new GuestException("TypeError", "Property assignment rejected");
          return;
        }
        if (proto instanceof ModuleNamespace || proto.properties.containsKey(key)) break;
      }
      // A first expando with no inherited descriptor needs only one prototype walk.
      if (proto == null && o.properties == JsObject.EMPTY_PROPERTIES && o.extensible) {
        o.putOwn(key, r[b]);
        return;
      }
    }
    Object current = key instanceof Brand ? o.properties.get(key) : o.get(key);
    if (current instanceof BindingCell mapped) {
      if (mapped.constant) {
        if (!i.strict()) return;
        throw new GuestException("TypeError", "Read-only property");
      }
      if (o.properties.containsKey(key)) mapped.set(r[b], true);
      else o.write(key, r[b]);
      return;
    }
    if (current instanceof PropertyAccessor acc) {
      if (acc.write() == null) {
        if (!i.strict()) return;
        throw new GuestException("TypeError", "No setter");
      }
      if (!(acc.write() instanceof Closure setterFn) || setterFn.owner != realm) {
        realm.invokeCallback(acc.write(), o, r[b]);
        return;
      }
      Frame setter = Calls.frame(realm, acc.write(), new Object[] {r[b]}, Frame.DISCARD);
      setter.receiver = o;
      {
        setter.caller = f;
        f.child = setter;
      }
    } else if (key instanceof Brand) {
      if (!o.attributes(key).writable()) throw new GuestException("TypeError", "Private method");
      o.properties.put(key, r[b]);
    } else if ((o.extensible || o.properties.containsKey(key)) && o.writable(key)) {
      if (o.array) {
        if (!o.write(key, r[b], false) && i.strict())
          throw new GuestException("TypeError", "Read-only array length");
      } else o.write(key, r[b]);
    } else if (i.strict()) throw new GuestException("TypeError", "Read-only property");
  }

  public static void opPROTO(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    var a = i.left();
    var b = i.right();
    var r = f.regs;

    if (r[b] == null || r[b] instanceof JsObject) ((JsObject) r[a]).prototype = (JsObject) r[b];
  }

  public static void opPROPERTY_KEY(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    Object base = f.regs[i.right()];
    if (base == null || base == UNDEFINED) throw new GuestException("TypeError", "Nullish base");
    // A number stays a number, so the read and the write that follow use the elements. Its
    // conversion to a key has no effects, so they can do it.
    Object key = f.regs[i.left()];
    f.regs[i.dest()] = key instanceof Double ? key : propertyKey(key);
  }

  public static void opPROPERTY(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    var a = i.left();
    var d = i.dest();
    var data = i.data();
    var r = f.regs;

    if (r[a] == null || r[a] == UNDEFINED) throw new GuestException("TypeError", "Nullish base");
    // The flat string replaces the rope in the register, so that later reads take the fast path.
    if (r[a] instanceof Rope rope) r[a] = rope.toString();
    Object key = data instanceof Integer slot ? propertyKey(r[slot]) : data;
    if (key instanceof PrivateName p) {
      key = f.env.resolve(p.id()).value;
      if (!(r[a] instanceof JsObject receiver) || !receiver.properties.containsKey(key))
        throw new GuestException("TypeError", "Invalid private receiver");
    }
    if (r[a] instanceof GuestException err) {
      if (key.equals("constructor")) {
        var ctor = realm.globals.cells.get(err.kind().jsName());
        r[d] = ctor == null ? UNDEFINED : ctor.get();
        return;
      }
      if (key.equals("name")) r[d] = err.kind().jsName();
      else if (key.equals("message")) r[d] = err.detail();
      else {
        ErrorBuiltins.errors(realm);
        r[d] = realm.baseError.proto.get(key);
      }
      return;
    }
    if (r[a] instanceof Double || r[a] instanceof Boolean || r[a] instanceof Symbol) {
      if (r[a] instanceof Symbol) SymbolBuiltins.symbols(realm);
      else NumberBuiltins.numbers(realm);
      r[d] =
          realm.primitiveRead(
              (r[a] instanceof Double
                      ? realm.numberPrototype
                      : r[a] instanceof Boolean ? realm.booleanPrototype : realm.symbolPrototype)
                  .lookup(key, r[a]),
              r[a]);
      return;
    }
    if (r[a] instanceof BigInteger) {
      NumberBuiltins.numbers(realm);
      r[d] = realm.primitiveRead(realm.bigIntPrototype.lookup(key, r[a]), r[a]);
      return;
    }
    if (r[a] instanceof String text) {
      long index = JsObject.index(key);
      if (key.equals("length")) r[d] = (double) text.length();
      else
        r[d] =
            index >= 0 && index < text.length()
                ? String.valueOf(text.charAt((int) index))
                : realm.primitiveRead(StringBuiltins.stringMethod(realm, key, r[a]), r[a]);
      return;
    }
    if (r[a] instanceof JsObject o) {
      // Only a read from a function tests the key. Thus other reads do not do the realm test.
      if (o instanceof Closure fn && LegacyFunctionReflection.reads(fn, key)) {
        Object value =
            key.equals("caller")
                ? LegacyFunctionReflection.caller(f, fn)
                : LegacyFunctionReflection.arguments(realm, f, fn);
        if (value == LegacyFunctionReflection.PARTIAL) Handover.rerun(realm, f);
        else r[d] = value;
        return;
      }
      Object value =
          key instanceof Brand
              ? o.properties.get(key)
              : i.right() > 0 ? o.lookup(key, r[i.right() - 1]) : o.get(key);
      if (value instanceof BindingCell mapped) {
        r[d] = mapped.get();
        return;
      }
      if (value instanceof PropertyAccessor acc) {
        if (acc.read() == null && key instanceof Brand)
          throw new GuestException("TypeError", "Private accessor has no getter");
        if (acc.read() == null) r[d] = UNDEFINED;
        else {
          if (!(acc.read() instanceof Closure getterFn) || getterFn.owner != realm) {
            r[d] = realm.invokeCallback(acc.read(), i.right() > 0 ? r[i.right() - 1] : o);
            return;
          }
          Frame getter = Calls.frame(realm, acc.read(), new Object[0], d);
          getter.receiver = i.right() > 0 ? r[i.right() - 1] : o;
          {
            getter.caller = f;
            f.child = getter;
          }
        }
      } else r[d] = value;
      return;
    }
    if (!(r[a] instanceof HostNamespace ns))
      throw new GuestException("TypeError", "Expected host namespace");
    r[d] = ns.methods().get(key);
    if (r[d] == null) r[d] = UNDEFINED;
  }

  public static void opDELETE(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    var a = i.left();
    var d = i.dest();
    var data = i.data();
    var r = f.regs;

    // The compiler emits identifier deletion only for non-strict code.
    if (a < 0) {
      r[d] = Scopes.delete(realm, f.env, (String) data);
      return;
    }
    if (i.right() > 0) throw new GuestException("ReferenceError", "Cannot delete super property");
    Object key = data instanceof Integer slot ? propertyKey(r[slot]) : data;
    if (key instanceof PrivateName p) {
      key = f.env.resolve(p.id()).value;
      if (!(r[a] instanceof JsObject receiver) || !receiver.properties.containsKey(key))
        throw new GuestException("TypeError", "Invalid private receiver");
    }
    if (r[a] == null || r[a] == UNDEFINED)
      throw new GuestException("TypeError", "Missing receiver");
    // Sloppy code answers false where strict code throws, and reads its mode only there.
    if (r[a] instanceof JsProxy proxy) {
      boolean ok = JsProxy.delete(proxy, key);
      if (!ok && i.strict()) throw new GuestException("TypeError", "Proxy rejected deletion");
      r[d] = ok;
      return;
    }
    if (r[a] instanceof Rope rope) r[a] = rope.toString();
    if (r[a] instanceof String text
        && (key.equals("length")
            || JsObject.index(key) >= 0 && JsObject.index(key) < text.length())) {
      if (i.strict()) throw new GuestException("TypeError", "String property is not configurable");
      r[d] = false;
      return;
    }
    if (r[a] instanceof JsObject target) {
      boolean ok = deleteProperty(realm, target, key);
      if (!ok && i.strict()) throw new GuestException("TypeError", "Cannot delete property");
      r[d] = ok;
    } else r[d] = true;
  }

  // [[Delete]]: whether the property is gone.
  static boolean deleteProperty(RuntimeRealm realm, JsObject target, Object key) {
    if (target instanceof JsProxy proxy) return JsProxy.delete(proxy, key);
    target.materializePrototype(key);
    if (target instanceof TypedArray t && t.validIndex(key)
        || !target.attributes(key).configurable()
        || target == realm.globalObject
            && target.properties.get(key) instanceof BindingCell c
            && !c.intrinsic) return false;
    if (target == realm.globalObject) {
      realm.globals.cells.remove(key);
      Scopes.bindingsChanged(realm);
      if (realm.probe != null && key instanceof String name)
        Probes.variablesChanged(realm, Probes.CHANGE_DELETE, name);
    }
    target.remove(key);
    return true;
  }

  public static void opCOERCE(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    Object value = f.regs[i.left()];
    if (value == null || value == UNDEFINED)
      throw new GuestException("TypeError", "Missing binding source");
  }

  public static void opCOPY(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    var r = f.regs;
    Set<Object> skip = new HashSet<>();
    for (Object key : (List<?>) i.data())
      skip.add(key instanceof Integer n ? propertyKey(r[n]) : key);
    JsObject copy =
        i.right() == 1 ? (JsObject) r[i.dest()] : new JsObject(realm, realm.objectPrototype);
    Object source = r[i.left()];
    if (source != null && source != UNDEFINED) {
      JsObject src = realm.box(source);
      for (Object key : JsProxy.keys(src))
        if (!skip.contains(key) && src.enumerable(key)) copy.write(key, realm.read(src, key));
    }
    r[i.dest()] = copy;
  }

  public static void opFUNCTION(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    var d = i.dest();
    var data = i.data();
    var r = f.regs;

    Closure fn;
    if (data instanceof NamedFunction named) {
      Environment lexical = new Environment(f.env);
      fn = new Closure(realm, named.code(), lexical);
      BindingCell self = new BindingCell(true, fn);
      self.silent = true;
      lexical.cells.put(named.id(), self);
      fn.properties.put("name", named.id());
    } else fn = new Closure(realm, (Code) data, f.env);
    fn.method = i.right() != 0;
    if (fn.method) fn.home = (JsObject) r[i.left()];
    if (fn.code.arrow()) {
      if (!(f.receiver instanceof JsObject)) CallEntry.boxThis(realm, f);
      fn.lexicalThis = f.receiver;
      fn.lexicalTarget = f.newTarget;
      fn.home = f.home();
    }
    r[d] = fn;
  }

  public static void opNAME(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    Closure fn = (Closure) f.regs[i.left()];
    if (!"".equals(fn.properties.get("name"))) return;
    Object key = ClassDefinition.nameKey(realm, f, i.data());
    String name = Values.functionName(key);
    fn.properties.put("name", (i.right() == 1 ? "get " : i.right() == 2 ? "set " : "") + name);
  }

  public static void opCLASS(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    var d = i.dest();
    var data = i.data();
    var r = f.regs;
    r[d] = ClassDefinition.createClass(realm, (ClassBody) data, f, i.left() != 0);
    if (i.left() != 0) f.env = f.env.parent;
  }

  public static void opTHIS(RuntimeRealm realm, Frame f) {
    Object receiver = f.receiver instanceof DerivedThis binding ? binding.value : f.receiver;
    if (receiver == EMPTY) throw new GuestException("ReferenceError", "Must call super first");
    var i = realm.next(f);
    var d = i.dest();
    var r = f.regs;
    if (i.data() == Boolean.TRUE && !(receiver instanceof JsObject)) {
      CallEntry.boxThis(realm, f);
      receiver = f.receiver;
    }
    r[d] = receiver;
  }

  public static void opNEW_TARGET(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    f.regs[i.dest()] = f.newTarget == null ? UNDEFINED : f.newTarget;
  }

  public static void opSUPER(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    if ((boolean) i.data()) {
      if (f.receiver instanceof DerivedThis binding && binding.value == EMPTY)
        throw new GuestException("ReferenceError", "Missing super call").completionOf(f.callee);
      if (f.home() == null) throw new GuestException("ReferenceError", "Missing home object");
      f.regs[i.dest()] = f.home().prototype;
    } else {
      JsObject base =
          f.receiver instanceof DerivedThis binding ? binding.constructor.prototype : null;
      f.regs[i.dest()] = new Builtin(realm, "super", 0, (s, a) -> superCall(realm, f, a, base));
    }
  }

  static void prepareConstruction(RuntimeRealm realm, Frame f, Object[] args, JsObject target) {
    f.constructing = true;
    f.newTarget = target;
    if (f.callee.derived) {
      f.receiver = new DerivedThis(f.callee, target);

      if (f.callee.implicit) superCall(realm, f, args, f.callee.prototype);
    } else {
      Object proto = realm.read(target, "prototype");
      // Shaped storage lets the inline caches and frameless writes use the slots of the object.
      f.receiver =
          new JsObject(
              realm,
              proto instanceof JsObject o ? o : functionRealm(target).objectPrototype,
              new ShapedMap(f.callee.constructedSize));
      ClassDefinition.initialize(realm, (JsObject) f.receiver, f.callee.initializers);
    }
  }

  private static Object superCall(RuntimeRealm realm, Frame f, Object[] args, JsObject base) {
    if (!(f.receiver instanceof DerivedThis binding))
      throw new GuestException("ReferenceError", "Invalid super call");
    JsObject target = binding.target;
    Object value;
    if (base instanceof JsProxy || base instanceof Bound || base != null && base.owner != realm) {
      if (!realm.constructor(base))
        throw new GuestException("TypeError", "Invalid base constructor");
      value = realm.constructReflect(base, args, target);
    } else if (base instanceof Closure c) {
      if (realm.superDepth >= Limits.SUPER_DEPTH) throw tooDeep();
      realm.superDepth++;
      try {
        Frame call = Calls.frame(realm, c, args, Frame.DISCARD);
        prepareConstruction(realm, call, args, target);
        value = Trampoline.execute(realm, call);
      } finally {
        realm.superDepth--;
      }
    } else {
      if (base instanceof Builtin b) {
        Values.flatArguments(args);
        if (b.construct instanceof TargetConstructor) value = b.construct.apply(target, args);
        else if (b.construct != null) value = b.construct.apply(UNDEFINED, args);
        else if (b == realm.arrayConstructor) value = b.body.apply(UNDEFINED, args);
        else if (b == realm.promiseConstructor)
          value = PromiseBuiltins.constructPromise(realm, arg(args, 0));
        else if (b == realm.objectConstructor || b.get("prototype") == realm.iteratorPrototype)
          value = new JsObject(realm, realm.objectPrototype);
        else throw new GuestException("TypeError", "Invalid base constructor");
      } else if (base instanceof ErrorConstructor error) {
        value = error.invoke(args);
      } else throw new GuestException("TypeError", "Missing base constructor");
      if (!(base instanceof Builtin b && b.construct instanceof TargetConstructor)
          && value instanceof JsObject obj
          && target.get("prototype") instanceof JsObject proto) obj.prototype = proto;
    }
    if (binding.value != EMPTY) throw new GuestException("ReferenceError", "Duplicate super call");
    binding.value = realm.requireObject(value);
    ClassDefinition.initialize(realm, (JsObject) value, binding.constructor.initializers);
    return value;
  }

  public static void opPRIVATE_IN(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    Object receiver = f.regs[i.left()];
    if (!(receiver instanceof JsObject
        || receiver instanceof HostFunction
        || receiver instanceof GuestException))
      throw new GuestException("TypeError", "Private membership requires an object");
    Object brand = f.env.resolve((String) i.data()).value;
    f.regs[i.dest()] = receiver instanceof JsObject obj && obj.properties.containsKey(brand);
  }
}
