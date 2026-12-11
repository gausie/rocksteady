package scriptajav;

import static scriptajav.Engine.*;

import java.util.*;
import scriptajav.Engine.Error;

final class Reflection extends Obj {
  private final Obj target;
  private Obj handler;
  final boolean callable;

  Obj functionTarget() {
    if (handler == null) throw invalid();
    return target;
  }

  boolean constructible() {
    return owner.constructor(target);
  }

  private static Error invalid() {
    return new Error("TypeError", "Invalid proxy or reflection operation");
  }

  private Reflection(Realm r, Object[] a) {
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

  private Object trap(Realm realm, String name) {
    realm.tick();
    if (handler == null) throw invalid();
    Object fn = realm.read(handler, name);
    if (fn == null || fn == UNDEFINED) return null;
    if (!typeOf(fn).equals("function")) throw invalid();
    return fn;
  }

  Object invoke(Realm caller, Object self, Object[] args, boolean construct, Obj newTarget) {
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
    if (v instanceof Accessor ac) {
      if (set ? ac.write() == null : ac.read() == null && value != UNDEFINED) throw invalid();
    } else if (!target.writable(key) && !Objects.equals(v, value)) throw invalid();
  }

  static Object read(Realm r, Obj o, Object key, Object receiver) {
    if (o instanceof Reflection proxy) return proxy.fetch(key, receiver);
    Object v = o.get(key);
    if (v instanceof Accessor a)
      return a.read() == null ? UNDEFINED : r.invokeCallback(a.read(), receiver);
    return r.read(o, key);
  }

  Object fetch(Object key, Object receiver) {
    Object fn = trap("get");
    if (fn == null) return read(owner, target, key, receiver);
    Object value = owner.invokeCallback(fn, handler, target, key, receiver);
    validate(key, value, false);
    return value;
  }

  @Override
  Object get(Object key) {
    return fetch(key, this);
  }

  @Override
  boolean has(Object key) {
    Object fn = trap("has");
    if (fn == null) return target.has(key);
    boolean present = truth(owner.invokeCallback(fn, handler, target, key));
    if (!present && protectedKey(key)) throw invalid();
    return present;
  }

  static boolean put(Realm r, Obj obj, Object key, Object value, Object receiver) {
    if (obj instanceof Reflection proxy) {
      Object fn = proxy.trap(r, "set");
      if (fn != null) {
        boolean ok = truth(r.invokeCallback(fn, proxy.handler, proxy.target, key, value, receiver));
        if (ok) proxy.validate(key, value, true);
        return ok;
      }
      return put(r, proxy.target, key, value, receiver);
    }
    if (obj instanceof BinaryData.Typed t && t.indexed(key)) {
      if (t.buffer.immutable) return false;
      if (obj != receiver) {
        if (!t.validIndex(key)) return true;
      } else {
        t.write(key, value);
        return true;
      }
    }
    if (obj instanceof Realm.ModuleNamespace) return false;
    if (!obj.owns(key) && obj.prototype != null) return put(r, obj.prototype, key, value, receiver);
    Object current = obj.get(key);
    if (current instanceof Accessor ac) {
      if (ac.write() == null) return false;
      r.invokeCallback(ac.write(), receiver, value);
      return true;
    }
    if (!obj.writable(key) || !(receiver instanceof Obj out)) return false;
    if (out instanceof Realm.ModuleNamespace ns) {
      ns.owns(key);
      return false;
    }
    if (out instanceof Reflection proxy) {
      Obj desc = new Obj(r, r.objectPrototype);
      desc.write("value", value);
      if (!proxy.owns(key)) r.describeNumber(desc, value);
      return proxy.defineKey(r, key, desc);
    }
    if (out instanceof BinaryData.Typed typed && typed.indexed(key) && !typed.validIndex(key))
      return false;
    if (out.owns(key) && !out.writable(key)
        || !out.extensible && !out.owns(key)
        || out.properties.get(key) instanceof Accessor) return false;
    if (out.array && key.equals("length")) return out.writeLength(value, false);
    out.write(key, value);
    return true;
  }

  boolean store(Object key, Object value) {
    return put(owner, this, key, value, this);
  }

  @Override
  void write(Object key, Object value) {
    if (!store(key, value)) throw invalid();
  }

  static boolean delete(Obj obj, Object key) {
    if (obj instanceof Reflection p) {
      Object fn = p.trap("deleteProperty");
      if (fn == null) return delete(p.target, key);
      boolean ok = truth(p.owner.invokeCallback(fn, p.handler, p.target, key));
      if (ok && p.protectedKey(key)) throw invalid();
      return ok;
    }
    obj.materializePrototype(key);
    if (obj instanceof BinaryData.Typed t && t.validIndex(key)
        || !obj.attributes(key).configurable()) return false;
    obj.remove(key);
    return true;
  }

  @Override
  void remove(Object key) {
    if (!delete(this, key)) throw invalid();
  }

  static Object desc(Obj o, Object key) {
    if (o instanceof Reflection p) {
      Object fn = p.trap("getOwnPropertyDescriptor");
      if (fn == null) return desc(p.target, key);
      Object result = p.owner.invokeCallback(fn, p.handler, p.target, key);
      if (result == UNDEFINED) {
        if (p.protectedKey(key)) throw invalid();
        return UNDEFINED;
      }
      Obj d = p.owner.requireObject(result);
      Object existing = desc(p.target, key);
      boolean extensible = extensions(p.target, false);
      Obj temp = new Obj(p.owner, null);
      p.owner.define(temp, key, d);
      Obj complete = (Obj) p.owner.descriptor(temp, key);
      validateDescriptor(p.owner, key, complete, existing, extensible);
      return complete;
    }
    if (o instanceof BinaryData.Typed t && t.indexed(key))
      return t.validIndex(key) ? t.describe(key) : UNDEFINED;
    o.materializePrototype(key);
    return o.owns(key) ? o.owner.descriptor(o, key) : UNDEFINED;
  }

  @Override
  boolean owns(Object key) {
    return desc(this, key) != UNDEFINED;
  }

  @Override
  boolean enumerable(Object key) {
    Object d = desc(this, key);
    return d instanceof Obj o && truth(o.get("enumerable"));
  }

  private static void validateDescriptor(
      Realm r, Object key, Obj proposed, Object existing, boolean extensible) {
    boolean fixed = Boolean.FALSE.equals(proposed.properties.get("configurable"));
    if (existing == UNDEFINED) {
      if (fixed || !extensible) throw invalid();
      return;
    }
    Obj current = (Obj) existing;
    if (Boolean.TRUE.equals(current.get("configurable"))) {
      if (fixed) throw invalid();
      return;
    }
    if (Boolean.TRUE.equals(current.get("writable"))
        && Boolean.FALSE.equals(proposed.properties.get("writable"))) throw invalid();
    // Use the ordinary descriptor compatibility rules without mutating the target.
    Obj probe = new Obj(r, null);
    r.define(probe, key, current);
    r.define(probe, key, proposed);
  }

  boolean defineKey(Realm r, Object key, Obj input) {
    Obj d = r.copyDescriptor(input);
    Object fn = trap(r, "defineProperty");
    if (fn == null) return define(r, target, key, d);
    if (!truth(r.invokeCallback(fn, handler, target, key, r.copyDescriptor(d)))) return false;
    validateDescriptor(r, key, d, desc(target, key), extensions(target, false));
    return true;
  }

  private static boolean define(Realm r, Obj o, Object key, Obj d) {
    if (o instanceof Reflection p) return p.defineKey(r, key, d);
    o.materializePrototype(key);
    if (!o.owns(key) && !o.extensible) return false;
    try {
      r.define(o, key, d);
      return true;
    } catch (Error e) {
      if (e.kind.equals("TypeError")
          && (e.getMessage().contains("Cannot redefine")
              || e.getMessage().equals("TypeError: Invalid numeric property"))) return false;
      throw e;
    }
  }

  static List<Object> keys(Obj o) {
    if (o instanceof Reflection p) {
      Object fn = p.trap("ownKeys");
      if (fn == null) return keys(p.target);
      Object[] values = args(p.owner, p.owner.invokeCallback(fn, p.handler, p.target));
      Set<Object> seen = new LinkedHashSet<>();
      for (Object v : values)
        if (!(v instanceof String || v instanceof Symbol) || !seen.add(v)) throw invalid();
      List<Object> actual = keys(p.target);
      for (Object k : actual) if (p.protectedKey(k) && !seen.contains(k)) throw invalid();
      if (!p.target.extensible && actual.size() != seen.size()) throw invalid();
      return new ArrayList<>(seen);
    }
    List<Object> keys = new ArrayList<>(o.ownNames());
    for (Object key : o.properties.keySet()) if (key instanceof Symbol) keys.add(key);
    return keys;
  }

  @Override
  List<String> ownNames() {
    return keys(this).stream().filter(String.class::isInstance).map(String.class::cast).toList();
  }

  static Obj proto(Obj o) {
    if (o instanceof Reflection p) {
      Object fn = p.trap("getPrototypeOf");
      if (fn == null) return proto(p.target);
      Object result = p.owner.invokeCallback(fn, p.handler, p.target);
      if (result != null && !(result instanceof Obj)
          || !extensions(p.target, false) && result != proto(p.target)) throw invalid();
      return (Obj) result;
    }
    return o.prototype;
  }

  static boolean setProto(Obj o, Object proto) {
    if (proto != null && !(proto instanceof Obj)) throw invalid();
    if (o instanceof Reflection p) {
      Object fn = p.trap("setPrototypeOf");
      if (fn == null) return setProto(p.target, proto);
      boolean ok = truth(p.owner.invokeCallback(fn, p.handler, p.target, proto));
      if (ok && !extensions(p.target, false) && proto != proto(p.target)) throw invalid();
      return ok;
    }
    if (o.prototype == proto) return true;
    if (!o.extensible || o == o.owner.objectPrototype) return false;
    for (Obj a = (Obj) proto; a != null; a = a.prototype) if (a == o) return false;
    o.prototype = (Obj) proto;
    return true;
  }

  static boolean extensions(Obj o, boolean prevent) {
    if (o instanceof Reflection p) {
      Object fn = p.trap(prevent ? "preventExtensions" : "isExtensible");
      if (fn == null) return extensions(p.target, prevent);
      boolean result = truth(p.owner.invokeCallback(fn, p.handler, p.target));
      if (prevent ? result && extensions(p.target, false) : result != extensions(p.target, false))
        throw invalid();
      return result;
    }
    if (prevent
        && o instanceof BinaryData.Typed t
        && t.buffer.maximum >= 0
        && (!t.buffer.shared || t.fixed < 0)) return false;
    if (prevent) o.extensible = false;
    return prevent || o.extensible;
  }

  static boolean isArray(Object o) {
    while (o instanceof Reflection p) {
      if (p.handler == null) throw invalid();
      o = p.target;
    }
    return o instanceof Obj obj && obj.array;
  }

  private static Object[] args(Realm r, Object source) {
    Obj o = r.requireObject(source);
    long n = r.lengthOf(o);
    if (n > 65536) throw new Error("RangeError", "Too many arguments");
    Object[] a = new Object[(int) n];
    for (int i = 0; i < n; i++) {
      r.tick();
      a[i] = r.read(o, Integer.toString(i));
    }
    return a;
  }

  static void install(Realm r) {
    Obj reflect = new Obj(r, r.objectPrototype);
    r.install("Reflect", reflect);
    reflect.properties.put(r.tagKey, "Reflect");
    reflect.setAttributes(r.tagKey, Attributes.INFO);
    Builtin proxy =
        new Builtin(
            r,
            "Proxy",
            2,
            (s, a) -> {
              throw invalid();
            });
    proxy.construct = (s, a) -> new Reflection(r, a);
    r.install("Proxy", proxy);
    r.method(
        proxy,
        "revocable",
        2,
        (s, a) -> {
          Reflection p = new Reflection(r, a);
          Obj result = new Obj(r, r.objectPrototype);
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
    for (String name :
        List.of(
            "apply",
            "construct",
            "get",
            "set",
            "has",
            "getPrototypeOf",
            "setPrototypeOf",
            "isExtensible",
            "preventExtensions",
            "defineProperty",
            "deleteProperty",
            "ownKeys",
            "getOwnPropertyDescriptor")) {
      int n =
          switch (name) {
            case "apply", "defineProperty", "set" -> 3;
            case "getPrototypeOf", "isExtensible", "preventExtensions", "ownKeys" -> 1;
            default -> 2;
          };
      r.method(
          reflect,
          name,
          n,
          (s, a) -> {
            Object v = arg(a, 0), key = arg(a, 1), value = arg(a, 2);
            if (name.equals("apply")) {
              if (!typeOf(v).equals("function")) throw invalid();
              return r.invokeCallback(v, key, args(r, value));
            }
            Obj o = r.requireObject(v);
            return switch (name) {
              case "construct" -> {
                if (!r.constructor(o)) throw invalid();
                Obj nt = a.length > 2 ? r.requireObject(value) : o;
                if (!r.constructor(nt)) throw invalid();
                yield r.constructReflect(o, args(r, key), nt);
              }
              case "get" -> read(r, o, propertyKey(key), a.length > 2 ? value : o);
              case "set" -> put(r, o, propertyKey(key), value, a.length > 3 ? a[3] : o);
              case "has" -> o.has(propertyKey(key));
              case "getPrototypeOf" -> proto(o);
              case "setPrototypeOf" -> setProto(o, key);
              case "isExtensible", "preventExtensions" ->
                  extensions(o, name.equals("preventExtensions"));
              case "ownKeys" -> r.elements(keys(o).toArray());
              case "getOwnPropertyDescriptor" -> desc(o, propertyKey(key));
              case "deleteProperty" -> delete(o, propertyKey(key));
              case "defineProperty" -> define(r, o, propertyKey(key), r.requireObject(value));
              default -> throw invalid();
            };
          });
    }
  }
}
