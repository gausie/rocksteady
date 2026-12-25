package ie.gaus.rocksteady.internal.builtins;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.runtime.RuntimeRealm.hasInstanceKey;
import static ie.gaus.rocksteady.internal.runtime.RuntimeRealm.tagKey;
import static ie.gaus.rocksteady.internal.runtime.Values.arg;
import static ie.gaus.rocksteady.internal.runtime.Values.propertyKey;
import static ie.gaus.rocksteady.internal.runtime.Values.truth;
import static ie.gaus.rocksteady.internal.runtime.Values.typeOf;

import ie.gaus.rocksteady.internal.binary.TypedArray;
import ie.gaus.rocksteady.internal.modules.ModuleNamespace;
import ie.gaus.rocksteady.internal.objects.ArgumentsObject;
import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.objects.PropertyAccessor;
import ie.gaus.rocksteady.internal.objects.PropertyAttributes;
import ie.gaus.rocksteady.internal.objects.PropertyDescriptors;
import ie.gaus.rocksteady.internal.objects.PropertyDescriptors.Description;
import ie.gaus.rocksteady.internal.objects.ShapedMap;
import ie.gaus.rocksteady.internal.objects.Symbol;
import ie.gaus.rocksteady.internal.regexp.RegExp;
import ie.gaus.rocksteady.internal.runtime.Errors.ErrorConstructor;
import ie.gaus.rocksteady.internal.runtime.Errors.ErrorValue;
import ie.gaus.rocksteady.internal.runtime.Functions.Bound;
import ie.gaus.rocksteady.internal.runtime.Functions.Builtin;
import ie.gaus.rocksteady.internal.runtime.Functions.Closure;
import ie.gaus.rocksteady.internal.runtime.GuestException;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm.Box;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm.Cursor;
import ie.gaus.rocksteady.internal.runtime.Values;
import java.util.*;

public final class ObjectBuiltins {
  static JsObject defineMany(RuntimeRealm realm, JsObject target, Object descriptors) {
    JsObject obj = realm.box(descriptors);
    Map<Object, Description> pending = new LinkedHashMap<>();
    for (Object key : realm.keys(obj))
      if (obj.enumerable(key))
        pending.put(
            key, PropertyDescriptors.description(realm, realm.requireObject(realm.read(obj, key))));
    pending.forEach((key, d) -> PropertyDescriptors.applyDescription(realm, target, key, d));
    return target;
  }

  public static Object integrity(RuntimeRealm realm, Object value, boolean freeze, boolean test) {
    if (!(value instanceof JsObject o)) return test ? true : value;
    if (o instanceof JsProxy || o instanceof TypedArray) {
      boolean result = JsProxy.extensions(o, !test);
      if (test && result) return false;
      if (!test && !result) throw new GuestException("TypeError", "Cannot prevent extensions");
      if (o instanceof TypedArray t && t.count() > 0) {
        if (test) return false;
        throw new GuestException("TypeError", "Cannot reconfigure typed array elements");
      }
      for (Object key : realm.keys(o)) {
        Object current = test || freeze ? JsProxy.desc(o, key) : UNDEFINED;
        if ((test || freeze) && current == UNDEFINED) continue;
        if (test) {
          JsObject desc = (JsObject) current;
          if (truth(desc.get("configurable")) || freeze && truth(desc.get("writable")))
            return false;
        } else {
          JsObject desc = new JsObject(realm, null);
          desc.properties.put("configurable", false);
          if (freeze && ((JsObject) current).owns("value")) desc.properties.put("writable", false);
          PropertyDescriptors.define(realm, o, key, desc);
        }
      }
      return test ? true : o;
    }
    if (test && o.extensible) return false;
    o.extensible = false;
    for (Object key : realm.keys(o)) {
      if (o instanceof ModuleNamespace && freeze && !test && key instanceof String)
        throw new GuestException("TypeError", "Cannot freeze namespace with exports");
      var attr = o.attributes(key);
      boolean data = !(o.properties.get(key) instanceof PropertyAccessor);
      if (test) {
        if (attr.configurable() || freeze && data && attr.writable()) return false;
      } else
        o.setAttributes(
            key, new PropertyAttributes(!freeze && attr.writable(), attr.enumerable(), false));
    }
    return test ? true : o;
  }

  public static void assign(RuntimeRealm realm, JsObject obj, Object key, Object value) {
    if (obj instanceof JsProxy) {
      obj.write(key, value);
      return;
    }
    Object current = obj.get(key);
    if (current instanceof PropertyAccessor acc) {
      if (acc.write() == null) throw new GuestException("TypeError", "Missing setter");
      realm.invokeCallback(acc.write(), obj, value);
      return;
    }
    if (!obj.writable(key) || !obj.extensible && !obj.properties.containsKey(key))
      throw new GuestException("TypeError", "Read-only property");
    obj.write(key, value);
  }

  static void moreObjects(RuntimeRealm realm) {
    realm.method(
        realm.objectConstructor,
        "defineProperties",
        2,
        (self, a) -> defineMany(realm, realm.requireObject(arg(a, 0)), arg(a, 1)));
    for (String name : List.of("seal", "freeze", "isSealed", "isFrozen"))
      realm.method(
          realm.objectConstructor,
          name,
          1,
          (self, a) ->
              integrity(
                  realm,
                  arg(a, 0),
                  name.equals("freeze") || name.equals("isFrozen"),
                  name.startsWith("is")));
    realm.method(
        realm.objectConstructor,
        "setPrototypeOf",
        2,
        (self, a) -> {
          Object v = arg(a, 0), proto = arg(a, 1);
          if (v == null || v == UNDEFINED || proto != null && !(proto instanceof JsObject))
            throw new GuestException("TypeError", "Invalid prototype");
          if (v instanceof JsObject object && !JsProxy.setProto(object, proto))
            throw new GuestException("TypeError", "Invalid prototype");
          return v;
        });
    realm.method(
        realm.objectPrototype,
        "toLocaleString",
        0,
        (s, a) -> {
          Object value = realm.box(s).get("toString");
          if (value instanceof PropertyAccessor acc)
            value = acc.read() == null ? UNDEFINED : realm.invokeCallback(acc.read(), s);
          return realm.invokeCallback(value, s);
        });
    realm.method(
        realm.objectPrototype,
        "isPrototypeOf",
        1,
        (self, a) -> {
          if (!(arg(a, 0) instanceof JsObject obj)) return false;
          JsObject proto = realm.box(self);
          for (JsObject p = JsProxy.proto(obj); p != null; p = JsProxy.proto(p)) {
            realm.tick();
            if (p == proto) return true;
          }
          return false;
        });
    realm.method(
        realm.objectConstructor,
        "assign",
        2,
        (self, a) -> {
          JsObject target = realm.box(arg(a, 0));
          for (int i = 1; i < a.length; i++)
            if (a[i] != null && a[i] != UNDEFINED) {
              JsObject src = realm.box(a[i]);
              for (Object key : realm.keys(src))
                if (src.enumerable(key)) assign(realm, target, key, realm.read(src, key));
            }
          return target;
        });
    realm.method(
        realm.objectConstructor,
        "getOwnPropertySymbols",
        1,
        (self, a) ->
            realm.elements(
                realm.keys(realm.box(arg(a, 0))).stream()
                    .filter(Symbol.class::isInstance)
                    .toArray()));
    realm.method(
        realm.objectConstructor,
        "getOwnPropertyDescriptors",
        1,
        (self, a) -> {
          JsObject src = realm.box(arg(a, 0)), out = new JsObject(realm, realm.objectPrototype);
          for (Object key : realm.keys(src)) {
            Object desc = JsProxy.desc(src, key);
            if (desc != UNDEFINED) out.properties.put(key, desc);
          }
          return out;
        });
    for (String name : List.of("entries", "values"))
      realm.method(
          realm.objectConstructor,
          name,
          1,
          (self, a) -> {
            JsObject src = realm.box(arg(a, 0));
            List<Object> values = new ArrayList<>();
            for (String key : src.ownNames())
              if (src.enumerable(key)) {
                Object v = realm.read(src, key);
                values.add(name.equals("entries") ? realm.elements(new Object[] {key, v}) : v);
              }
            return realm.elements(values.toArray());
          });
    realm.method(
        realm.objectConstructor,
        "groupBy",
        2,
        (s, args) -> KeyedCollection.group(realm, null, args));
    realm.method(
        realm.objectConstructor,
        "fromEntries",
        1,
        (self, a) -> {
          JsObject target = new JsObject(realm, realm.objectPrototype);
          Cursor iter = realm.new Cursor(arg(a, 0), false);
          try {
            while (!iter.done) {
              Object item = iter.step(false);
              if (!iter.done) {
                JsObject pair = realm.requireObject(item);
                Object key = realm.read(pair, "0"), value = realm.read(pair, "1");
                target.properties.put(propertyKey(key), value);
              }
            }
          } catch (GuestException e) {
            iter.closeAbrupt(e);
            throw e;
          }
          return target;
        });
  }

  static String objectString(RuntimeRealm realm, Object self) {
    if (self == null) return "[object Null]";
    if (self == UNDEFINED) return "[object Undefined]";
    JsObject target = realm.box(self);
    Object v =
        self == realm.stringPrototype
            ? ""
            : self == realm.numberPrototype
                ? 0d
                : self == realm.booleanPrototype ? false : self instanceof Box b ? b.value : self;
    String name =
        JsProxy.isArray(target)
            ? "Array"
            : switch (v) {
              case ArgumentsObject a -> "Arguments";
              case ErrorValue e -> "Error";
              case RegExp re -> "RegExp";
              case JsDate date -> "Date";
              case String text -> "String";
              case Double n -> "Number";
              case Boolean b -> "Boolean";
              default -> typeOf(v).equals("function") ? "Function" : "Object";
            };
    Object tag = realm.read(target, tagKey);
    if (Values.flat(tag) instanceof String text) name = text;
    return "[object " + name + "]";
  }

  public static void objects(RuntimeRealm realm) {
    realm.objectConstructor =
        new Builtin(
            realm,
            "Object",
            1,
            (self, args) ->
                arg(args, 0) == null || arg(args, 0) == UNDEFINED
                    ? new JsObject(realm, realm.objectPrototype, new ShapedMap())
                    : realm.box(args[0]));
    realm.bind("Object", realm.objectConstructor);
    moreObjects(realm);
    realm.method(
        realm.objectConstructor,
        "preventExtensions",
        1,
        (self, args) -> {
          Object input = arg(args, 0);
          if (input instanceof JsObject obj && !JsProxy.extensions(obj, true))
            throw new GuestException("TypeError", "Unable to prevent extensions");
          return input;
        });
    realm.method(
        realm.objectConstructor,
        "isExtensible",
        1,
        (self, args) -> arg(args, 0) instanceof JsObject obj && JsProxy.extensions(obj, false));
    realm.objectConstructor.properties.put("prototype", realm.objectPrototype);
    realm.objectPrototype.properties.put("constructor", realm.objectConstructor);
    realm.objectPrototype.setAttributes("constructor", PropertyAttributes.METHOD);
    realm.method(
        realm.objectPrototype,
        "hasOwnProperty",
        1,
        (self, args) -> {
          Object key = propertyKey(arg(args, 0));
          return realm.box(self).owns(key);
        });
    realm.method(
        realm.objectPrototype,
        "propertyIsEnumerable",
        1,
        (self, args) -> {
          Object key = propertyKey(arg(args, 0));
          return realm.box(self).enumerable(key);
        });
    realm.objectPrototype.properties.put(
        "__proto__",
        new PropertyAccessor(
            new Builtin(realm, "get __proto__", 0, (s, a) -> JsProxy.proto(realm.box(s))),
            new Builtin(
                realm,
                "set __proto__",
                1,
                (s, a) -> {
                  if (s == null || s == UNDEFINED)
                    throw new GuestException("TypeError", "Missing receiver");
                  Object proto = arg(a, 0);
                  if (s instanceof JsObject object
                      && (proto == null || proto instanceof JsObject)
                      && !JsProxy.setProto(object, proto))
                    throw new GuestException("TypeError", "Invalid prototype");
                  return UNDEFINED;
                })));
    realm.objectPrototype.setAttributes("__proto__", PropertyAttributes.INFO);
    for (boolean getter : List.of(true, false)) {
      realm.method(
          realm.objectPrototype,
          getter ? "__defineGetter__" : "__defineSetter__",
          2,
          (s, args) -> {
            JsObject object = realm.box(s);
            Object fn = arg(args, 1);
            if (!typeOf(fn).equals("function"))
              throw new GuestException("TypeError", "Invalid accessor");
            Object key = propertyKey(arg(args, 0));
            JsObject desc = new JsObject(realm, null);
            desc.properties.put(getter ? "get" : "set", fn);
            desc.properties.put("enumerable", true);
            desc.properties.put("configurable", true);
            PropertyDescriptors.define(realm, object, key, desc);
            return UNDEFINED;
          });
      realm.method(
          realm.objectPrototype,
          getter ? "__lookupGetter__" : "__lookupSetter__",
          1,
          (self, args) -> {
            JsObject object = realm.box(self);
            Object key = propertyKey(arg(args, 0));
            for (JsObject proto = object; proto != null; proto = JsProxy.proto(proto)) {
              Object descriptor = JsProxy.desc(proto, key);
              if (descriptor instanceof JsObject desc) return desc.get(getter ? "get" : "set");
            }
            return UNDEFINED;
          });
    }
    realm.method(realm.objectPrototype, "valueOf", 0, (self, args) -> realm.box(self));
    realm.method(
        realm.objectPrototype,
        "toString",
        0,
        (self, args) -> {
          return objectString(realm, self);
        });
    realm.method(
        realm.objectConstructor,
        "hasOwn",
        2,
        (s, a) -> realm.box(arg(a, 0)).owns(propertyKey(arg(a, 1))));
    realm.method(
        realm.objectConstructor, "is", 2, (s, a) -> Values.sameValue(arg(a, 0), arg(a, 1)));
    realm.method(
        realm.objectConstructor,
        "getPrototypeOf",
        1,
        (s, a) -> JsProxy.proto(realm.box(arg(a, 0))));
    realm.method(
        realm.objectConstructor,
        "getOwnPropertyNames",
        1,
        (s, a) -> realm.elements(realm.box(arg(a, 0)).ownNames().toArray()));
    realm.method(
        realm.objectConstructor,
        "keys",
        1,
        (s, a) -> {
          JsObject obj = realm.box(arg(a, 0));
          return realm.elements(obj.ownNames().stream().filter(obj::enumerable).toArray());
        });
    realm.method(
        realm.objectConstructor,
        "getOwnPropertyDescriptor",
        2,
        (s, a) -> {
          JsObject obj = realm.box(arg(a, 0));
          Object key = propertyKey(arg(a, 1));
          if (obj instanceof TypedArray t && t.indexed(key)) {
            return t.validIndex(key) ? t.describe(key) : UNDEFINED;
          }
          return JsProxy.desc(obj, key);
        });
    realm.method(
        realm.objectConstructor,
        "defineProperty",
        3,
        (s, a) -> {
          JsObject obj = realm.requireObject(arg(a, 0));
          PropertyDescriptors.define(
              realm, obj, propertyKey(arg(a, 1)), realm.requireObject(arg(a, 2)));
          return obj;
        });
    realm.method(
        realm.objectConstructor,
        "create",
        2,
        (s, a) -> {
          Object proto = arg(a, 0);
          // Shaped, as an object from a literal, so that property sites cache its keys. A
          // prototype made this way is shaped too.
          JsObject obj =
              new JsObject(
                  realm, proto == null ? null : realm.requireObject(proto), new ShapedMap());
          if (arg(a, 1) != UNDEFINED) defineMany(realm, obj, a[1]);
          return obj;
        });
    Builtin functionConstructor = realm.intrinsicFunction = realm.dynamicConstructor(false, false);
    Builtin reject =
        new Builtin(
            realm,
            "",
            0,
            (self, args) -> {
              throw new GuestException("TypeError", "Restricted function property");
            });
    reject.extensible = false;
    reject.setAttributes("name", PropertyAttributes.FIXED);
    reject.setAttributes("length", PropertyAttributes.FIXED);
    realm.restrictedCallee = new PropertyAccessor(reject, reject);
    realm.defaultHasInstance =
        new Builtin(
            realm,
            "[Symbol.hasInstance]",
            1,
            (self, args) ->
                typeOf(self).equals("function") && Values.ordinaryHasInstance(self, arg(args, 0)));
    realm.functionPrototype.properties.put(hasInstanceKey, realm.defaultHasInstance);
    realm.functionPrototype.setAttributes(hasInstanceKey, PropertyAttributes.FIXED);
    for (String key : List.of("arguments", "caller")) {
      realm.functionPrototype.properties.put(key, realm.restrictedCallee);
      realm.functionPrototype.setAttributes(key, PropertyAttributes.INFO);
    }
    realm.method(
        realm.functionPrototype,
        "toString",
        0,
        (s, a) -> {
          if (!typeOf(s).equals("function") && s != realm.functionPrototype)
            throw new GuestException("TypeError", "Not callable");
          if (s instanceof Closure fn && fn.code.span() != null) return fn.code.span().text();
          String name =
              s instanceof Builtin b && !(b instanceof Bound)
                  ? b.initialName
                  : s instanceof ErrorConstructor e ? e.kind : "";
          if (!name.matches("(?:get |set )?(?:[a-zA-Z_$][a-zA-Z_$0-9]*|\\[Symbol\\.[A-Za-z]+\\])"))
            name = "";
          return "function " + name + "() { [native code] }";
        });
    realm.bind("Function", functionConstructor);
    functionConstructor.properties.put("prototype", realm.functionPrototype);
    realm.functionPrototype.properties.put("constructor", functionConstructor);
    realm.functionPrototype.setAttributes("constructor", PropertyAttributes.METHOD);
    realm.method(
        realm.functionPrototype,
        "apply",
        2,
        (fn, a) -> {
          if (!typeOf(fn).equals("function"))
            throw new GuestException("TypeError", "Expected callable");
          return realm.invokeCallback(fn, arg(a, 0), applied(realm, arg(a, 1)));
        });
    realm.method(
        realm.functionPrototype,
        "call",
        1,
        (fn, args) -> realm.invokeCallback(fn, arg(args, 0), called(args)));
    ((Builtin) realm.functionPrototype.properties.get("apply")).callsThrough = Builtin.APPLY;
    ((Builtin) realm.functionPrototype.properties.get("call")).callsThrough = Builtin.CALL;
    realm.method(
        realm.functionPrototype,
        "bind",
        1,
        (fn, args) -> {
          if (!typeOf(fn).equals("function"))
            throw new GuestException("TypeError", "Expected callable");
          Object receiver = arg(args, 0);
          int count = Math.max(0, args.length - 1);
          java.util.function.Function<Object[], Object[]> combine =
              rest -> {
                Object[] values = new Object[count + rest.length];
                if (count != 0) System.arraycopy(args, 1, values, 0, count);
                System.arraycopy(rest, 0, values, count, rest.length);
                return values;
              };
          Bound bound =
              new Bound(
                  realm,
                  fn,
                  combine,
                  (ignored, rest) -> realm.invokeCallback(fn, receiver, combine.apply(rest)));

          double length = 0;
          String name = "";
          if (fn instanceof JsObject obj) {
            bound.prototype = JsProxy.proto(obj);
            if (obj.owns("length") && realm.read(obj, "length") instanceof Double n && !n.isNaN())
              length = Math.max(0d, Math.floor(n) - count);
            if (Values.flat(realm.read(obj, "name")) instanceof String text) name = text;
          }
          bound.properties.put("name", "bound " + name);
          bound.properties.put("length", length);
          if (fn instanceof JsObject target && realm.constructor(target))
            bound.construct =
                (ignored, rest) -> realm.constructReflect(target, combine.apply(rest), target);
          return bound;
        });
  }

  /** The arguments Function.prototype.apply passes on from its second argument. */
  public static Object[] applied(RuntimeRealm realm, Object input) {
    if (input == null || input == UNDEFINED) return new Object[0];
    return JsProxy.args(realm, input);
  }

  /** The arguments Function.prototype.call passes on from its own. */
  public static Object[] called(Object[] args) {
    return args.length < 2 ? new Object[0] : Arrays.copyOfRange(args, 1, args.length);
  }
}
