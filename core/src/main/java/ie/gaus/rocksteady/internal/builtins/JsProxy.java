package ie.gaus.rocksteady.internal.builtins;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.runtime.Values.arg;
import static ie.gaus.rocksteady.internal.runtime.Values.truth;
import static ie.gaus.rocksteady.internal.runtime.Values.typeOf;

import ie.gaus.rocksteady.JsException;
import ie.gaus.rocksteady.internal.binary.TypedArray;
import ie.gaus.rocksteady.internal.modules.ModuleNamespace;
import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.objects.PropertyAccessor;
import ie.gaus.rocksteady.internal.objects.PropertyDescriptors;
import ie.gaus.rocksteady.internal.objects.Symbol;
import ie.gaus.rocksteady.internal.runtime.Functions.Builtin;
import ie.gaus.rocksteady.internal.runtime.GuestException;
import ie.gaus.rocksteady.internal.runtime.Limits;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import ie.gaus.rocksteady.internal.runtime.Values;
import java.util.*;

public final class JsProxy extends JsObject {
  private final JsObject target;
  private JsObject handler;
  public final boolean callable;

  public JsObject functionTarget() {
    if (handler == null) throw invalid();
    return target;
  }

  public boolean constructible() {
    return owner.constructor(target);
  }

  static GuestException invalid() {
    return new GuestException("TypeError", "Invalid proxy or reflection operation");
  }

  JsProxy(RuntimeRealm r, Object[] a) {
    super(r, null);
    target = r.requireObject(arg(a, 0));
    handler = r.requireObject(arg(a, 1));
    // A proxy has no ordinary prototype slot. Following a cached target prototype
    // here can form cycles even when the ordinary portion of the chain is acyclic.
    callable = typeOf(target).equals("function");
  }

  private Object trap(String name) {
    return trap(owner, name);
  }

  private Object trap(RuntimeRealm realm, String name) {
    realm.tick();
    if (handler == null) throw invalid();
    Object fn = realm.read(handler, name);
    if (fn == null || fn == UNDEFINED) return null;
    if (!typeOf(fn).equals("function")) throw invalid();
    return fn;
  }

  public Object invoke(
      RuntimeRealm caller, Object self, Object[] args, boolean construct, JsObject newTarget) {
    if (!caller.related(owner)) throw invalid();
    if (!callable || construct && !constructible()) throw invalid();
    Object fn = trap(caller, construct ? "construct" : "apply");
    if (fn == null)
      return construct
          ? caller.constructReflect(target, args, newTarget)
          : caller.invokeCallback(target, self, args);
    if (!construct) return caller.invokeCallback(fn, handler, target, self, caller.elements(args));
    return caller.requireObject(
        caller.invokeCallback(fn, handler, target, caller.elements(args), newTarget));
  }

  private boolean fixed(Object key) {
    return target.owns(key) && !target.attributes(key).configurable();
  }

  private boolean protectedKey(Object key) {
    return fixed(key) || !target.extensible && target.owns(key);
  }

  private void validate(Object key, Object value, boolean set) {
    if (!fixed(key)) return;
    Object v = target.get(key);
    if (v instanceof PropertyAccessor ac) {
      if (set ? ac.write() == null : ac.read() == null && value != UNDEFINED) throw invalid();
    } else if (!target.writable(key) && !Values.sameValue(v, value)) throw invalid();
  }

  static Object read(RuntimeRealm r, JsObject o, Object key, Object receiver) {
    if (o instanceof JsProxy proxy) return proxy.fetch(key, receiver);
    return r.read(o, key, receiver);
  }

  public Object fetch(Object key, Object receiver) {
    Object fn = trap("get");
    if (fn == null) return read(owner, target, key, receiver);
    Object value = owner.invokeCallback(fn, handler, target, key, receiver);
    validate(key, value, false);
    return value;
  }

  @Override
  public Object get(Object key) {
    return fetch(key, this);
  }

  @Override
  public boolean has(Object key) {
    Object fn = trap("has");
    if (fn == null) return target.has(key);
    boolean present = truth(owner.invokeCallback(fn, handler, target, key));
    if (!present && protectedKey(key)) throw invalid();
    return present;
  }

  public static boolean put(
      RuntimeRealm r, JsObject obj, Object key, Object value, Object receiver) {
    if (obj instanceof JsProxy proxy) {
      Object fn = proxy.trap(r, "set");
      if (fn != null) {
        boolean ok = truth(r.invokeCallback(fn, proxy.handler, proxy.target, key, value, receiver));
        if (ok) proxy.validate(key, value, true);
        return ok;
      }
      return put(r, proxy.target, key, value, receiver);
    }
    if (obj instanceof TypedArray t && t.indexed(key)) {
      if (t.buffer.immutable) return false;
      if (obj != receiver) {
        if (!t.validIndex(key)) return true;
      } else {
        t.write(key, value);
        return true;
      }
    }
    if (obj instanceof ModuleNamespace) return false;
    if (!obj.owns(key) && obj.prototype != null) return put(r, obj.prototype, key, value, receiver);
    Object current = obj.get(key);
    if (current instanceof PropertyAccessor ac) {
      if (ac.write() == null) return false;
      r.invokeCallback(ac.write(), receiver, value);
      return true;
    }
    if (!obj.writable(key) || !(receiver instanceof JsObject out)) return false;
    if (out instanceof ModuleNamespace ns) {
      ns.owns(key);
      return false;
    }
    if (out instanceof JsProxy proxy) {
      JsObject desc = new JsObject(r, r.objectPrototype);
      desc.write("value", value);
      Object existing = desc(proxy, key);
      if (existing == UNDEFINED) PropertyDescriptors.describeNumber(r, desc, value);
      else if (!truth(((JsObject) existing).get("writable"))) return false;
      return proxy.defineKey(r, key, desc);
    }
    if (out instanceof TypedArray typed && typed.indexed(key) && !typed.validIndex(key))
      return false;
    if (out.owns(key) && !out.writable(key)
        || !out.extensible && !out.owns(key)
        || out.ownGet(key) instanceof PropertyAccessor) return false;
    if (out.array && key.equals("length")) return out.writeLength(value, false);
    out.write(key, value);
    return true;
  }

  boolean store(Object key, Object value) {
    return put(owner, this, key, value, this);
  }

  @Override
  public void write(Object key, Object value) {
    if (!store(key, value)) throw invalid();
  }

  public static boolean delete(JsObject obj, Object key) {
    if (obj instanceof JsProxy p) {
      Object fn = p.trap("deleteProperty");
      if (fn == null) return delete(p.target, key);
      boolean ok = truth(p.owner.invokeCallback(fn, p.handler, p.target, key));
      if (ok && p.protectedKey(key)) throw invalid();
      return ok;
    }
    obj.materializePrototype(key);
    if (obj instanceof TypedArray t && t.validIndex(key) || !obj.attributes(key).configurable())
      return false;
    obj.remove(key);
    return true;
  }

  @Override
  public void remove(Object key) {
    if (!delete(this, key)) throw invalid();
  }

  static Object desc(JsObject o, Object key) {
    if (o instanceof JsProxy p) {
      Object fn = p.trap("getOwnPropertyDescriptor");
      if (fn == null) return desc(p.target, key);
      Object result = p.owner.invokeCallback(fn, p.handler, p.target, key);
      if (result == UNDEFINED) {
        if (p.protectedKey(key)) throw invalid();
        return UNDEFINED;
      }
      JsObject d = p.owner.requireObject(result);
      Object existing = desc(p.target, key);
      boolean extensible = extensions(p.target, false);
      JsObject temp = new JsObject(p.owner, null);
      PropertyDescriptors.define(p.owner, temp, key, d);
      JsObject complete = (JsObject) PropertyDescriptors.descriptor(p.owner, temp, key);
      validateDescriptor(p.owner, key, complete, existing, extensible);
      return complete;
    }
    if (o instanceof TypedArray t && t.indexed(key))
      return t.validIndex(key) ? t.describe(key) : UNDEFINED;
    o.materializePrototype(key);
    return o.owns(key) ? PropertyDescriptors.descriptor(o.owner, o, key) : UNDEFINED;
  }

  @Override
  public boolean owns(Object key) {
    return desc(this, key) != UNDEFINED;
  }

  @Override
  public boolean enumerable(Object key) {
    Object d = desc(this, key);
    return d instanceof JsObject o && truth(o.get("enumerable"));
  }

  private static void validateDescriptor(
      RuntimeRealm r, Object key, JsObject proposed, Object existing, boolean extensible) {
    boolean fixed = Boolean.FALSE.equals(proposed.ownGet("configurable"));
    if (existing == UNDEFINED) {
      if (fixed || !extensible) throw invalid();
      return;
    }
    JsObject current = (JsObject) existing;
    if (Boolean.TRUE.equals(current.get("configurable"))) {
      if (fixed) throw invalid();
      return;
    }
    if (Boolean.TRUE.equals(current.get("writable"))
        && Boolean.FALSE.equals(proposed.ownGet("writable"))) throw invalid();
    // Use the ordinary descriptor compatibility rules without mutating the target.
    JsObject probe = new JsObject(r, null);
    PropertyDescriptors.define(r, probe, key, current);
    PropertyDescriptors.define(r, probe, key, proposed);
  }

  public boolean defineKey(RuntimeRealm r, Object key, JsObject input) {
    JsObject d = PropertyDescriptors.copyDescriptor(r, input);
    Object fn = trap(r, "defineProperty");
    if (fn == null) return define(r, target, key, d);
    if (!truth(
        r.invokeCallback(fn, handler, target, key, PropertyDescriptors.copyDescriptor(r, d))))
      return false;
    validateDescriptor(r, key, d, desc(target, key), extensions(target, false));
    return true;
  }

  static boolean define(RuntimeRealm r, JsObject o, Object key, JsObject d) {
    if (o instanceof JsProxy p) return p.defineKey(r, key, d);
    o.materializePrototype(key);
    if (!o.owns(key) && !o.extensible) return false;
    try {
      PropertyDescriptors.define(r, o, key, d);
      return true;
    } catch (GuestException e) {
      if (e.kind() == JsException.Kind.TYPE_ERROR
          && (e.getMessage().contains("Cannot redefine")
              || e.getMessage().equals("TypeError: Invalid numeric property"))) return false;
      throw e;
    }
  }

  public static List<Object> keys(JsObject o) {
    if (o instanceof JsProxy p) {
      Object fn = p.trap("ownKeys");
      if (fn == null) return keys(p.target);
      Object[] values = args(p.owner, p.owner.invokeCallback(fn, p.handler, p.target));
      Set<Object> seen = new LinkedHashSet<>();
      for (Object raw : values) {
        Object v = Values.flat(raw);
        if (!(v instanceof String || v instanceof Symbol) || !seen.add(v)) throw invalid();
      }
      List<Object> actual = keys(p.target);
      for (Object k : actual) if (p.protectedKey(k) && !seen.contains(k)) throw invalid();
      if (!p.target.extensible && actual.size() != seen.size()) throw invalid();
      return new ArrayList<>(seen);
    }
    List<Object> keys = new ArrayList<>(o.ownNames());
    // An object without a map has no symbol keys.
    if (o.storage() != null)
      for (Object key : o.storage().keySet()) if (key instanceof Symbol) keys.add(key);
    return keys;
  }

  @Override
  public List<String> ownNames() {
    return keys(this).stream().filter(String.class::isInstance).map(String.class::cast).toList();
  }

  public static JsObject proto(JsObject o) {
    if (o instanceof JsProxy p) {
      Object fn = p.trap("getPrototypeOf");
      if (fn == null) return proto(p.target);
      Object result = p.owner.invokeCallback(fn, p.handler, p.target);
      if (result != null && !(result instanceof JsObject)
          || !extensions(p.target, false) && result != proto(p.target)) throw invalid();
      return (JsObject) result;
    }
    return o.prototype;
  }

  static boolean setProto(JsObject o, Object proto) {
    if (proto != null && !(proto instanceof JsObject)) throw invalid();
    if (o instanceof JsProxy p) {
      Object fn = p.trap("setPrototypeOf");
      if (fn == null) return setProto(p.target, proto);
      boolean ok = truth(p.owner.invokeCallback(fn, p.handler, p.target, proto));
      if (ok && !extensions(p.target, false) && proto != proto(p.target)) throw invalid();
      return ok;
    }
    if (o.prototype == proto) return true;
    if (!o.extensible || o == o.owner.objectPrototype) return false;
    for (JsObject a = (JsObject) proto; a != null; a = a.prototype) if (a == o) return false;
    o.prototype = (JsObject) proto;
    return true;
  }

  static boolean extensions(JsObject o, boolean prevent) {
    if (o instanceof JsProxy p) {
      Object fn = p.trap(prevent ? "preventExtensions" : "isExtensible");
      if (fn == null) return extensions(p.target, prevent);
      boolean result = truth(p.owner.invokeCallback(fn, p.handler, p.target));
      if (prevent ? result && extensions(p.target, false) : result != extensions(p.target, false))
        throw invalid();
      return result;
    }
    if (prevent
        && o instanceof TypedArray t
        && t.buffer.maximum >= 0
        && (!t.buffer.shared || t.fixed < 0)) return false;
    if (prevent) o.extensible = false;
    return prevent || o.extensible;
  }

  public static boolean isArray(Object o) {
    while (o instanceof JsProxy p) {
      if (p.handler == null) throw invalid();
      o = p.target;
    }
    return o instanceof JsObject obj && obj.array;
  }

  public static Object[] args(RuntimeRealm r, Object source) {
    JsObject o = r.requireObject(source);
    long n = r.lengthOf(o);
    if (n > Limits.MAX_APPLY_ARGUMENTS)
      throw new GuestException("RangeError", "Too many arguments");
    Object[] a = new Object[(int) n];
    for (int i = 0; i < n; i++) {
      r.tick();
      a[i] = r.read(o, Integer.toString(i));
    }
    return a;
  }

  public static void install(RuntimeRealm r) {
    Reflect.install(r);
    Builtin proxy =
        new Builtin(
            r,
            "Proxy",
            2,
            (s, a) -> {
              throw invalid();
            });
    proxy.construct = (s, a) -> new JsProxy(r, a);
    r.install("Proxy", proxy);
    r.method(
        proxy,
        "revocable",
        2,
        (s, a) -> {
          JsProxy p = new JsProxy(r, a);
          JsObject result = new JsObject(r, r.objectPrototype);
          result.write("proxy", p);
          result.write(
              "revoke",
              new Builtin(
                  r,
                  "",
                  0,
                  (ignored, b) -> {
                    p.handler = null;
                    return UNDEFINED;
                  }));
          return result;
        });
  }
}
