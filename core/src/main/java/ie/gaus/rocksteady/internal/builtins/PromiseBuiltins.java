package ie.gaus.rocksteady.internal.builtins;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.runtime.RuntimeRealm.speciesKey;
import static ie.gaus.rocksteady.internal.runtime.RuntimeRealm.tagKey;
import static ie.gaus.rocksteady.internal.runtime.Values.arg;
import static ie.gaus.rocksteady.internal.runtime.Values.string;
import static ie.gaus.rocksteady.internal.runtime.Values.typeOf;

import ie.gaus.rocksteady.JsException;
import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.objects.PropertyAccessor;
import ie.gaus.rocksteady.internal.objects.PropertyAttributes;
import ie.gaus.rocksteady.internal.runtime.Errors.ErrorValue;
import ie.gaus.rocksteady.internal.runtime.Functions.Builtin;
import ie.gaus.rocksteady.internal.runtime.GuestException;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm.Cursor;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm.Promise;
import java.util.*;

public final class PromiseBuiltins {
  public static JsObject promiseSpecies(RuntimeRealm realm, JsObject promise) {
    Object c = realm.read(promise, "constructor");
    if (c == UNDEFINED) return realm.promiseConstructor;
    Object species = realm.read(realm.requireObject(c), speciesKey);
    if (species == null || species == UNDEFINED) return realm.promiseConstructor;
    if (!(species instanceof JsObject ctor) || !realm.constructor(ctor))
      throw new GuestException("TypeError", "Invalid Promise species");
    return ctor;
  }

  static Object promiseCapability(
      RuntimeRealm realm, Object receiver, Object value, boolean failure) {
    if (!(receiver instanceof JsObject ctor))
      throw new GuestException("TypeError", "Expected promise constructor");
    if (!failure && value instanceof Promise p && realm.read(p, "constructor") == ctor) return p;
    if (ctor == realm.promiseConstructor) {
      Promise result = realm.new Promise();
      result.resolve(value, failure);
      return result;
    }
    Capability cap = capability(realm, ctor);
    realm.callback(failure ? cap.reject() : cap.resolve(), value);
    return cap.result();
  }

  public record Capability(Object result, Object resolve, Object reject) {}

  public static Capability capability(RuntimeRealm realm, Object ctor) {
    if (!(ctor instanceof JsObject obj) || !realm.constructor(obj))
      throw new GuestException("TypeError", "Expected promise constructor");
    Object[] pair = {UNDEFINED, UNDEFINED};
    Builtin executor =
        new Builtin(
            realm,
            "",
            2,
            (s, a) -> {
              if (pair[0] != UNDEFINED || pair[1] != UNDEFINED)
                throw new GuestException("TypeError", "Executor already called");
              pair[0] = arg(a, 0);
              pair[1] = arg(a, 1);
              return UNDEFINED;
            });
    Object result = realm.constructReflect(obj, new Object[] {executor}, obj);
    if (!typeOf(pair[0]).equals("function") || !typeOf(pair[1]).equals("function"))
      throw new GuestException("TypeError", "Expected resolvers");
    return new Capability(result, pair[0], pair[1]);
  }

  static Object combine(RuntimeRealm realm, Object ctor, String name, Object input) {
    Capability cap = capability(realm, ctor);
    boolean keyed = name.endsWith("Keyed"),
        settled = name.startsWith("allSettled"),
        any = name.equals("any"),
        race = name.equals("race");
    Cursor it = null;
    try {
      Object resolve = realm.read((JsObject) ctor, "resolve");
      if (!typeOf(resolve).equals("function"))
        throw new GuestException("TypeError", "Expected resolve");
      JsObject out = keyed ? new JsObject(realm, null) : realm.array(0);
      int[] remaining = {1};
      Runnable finish =
          () -> {
            if (--remaining[0] == 0 && !race) {
              if (any) {
                JsObject error = new ErrorValue(realm, realm.aggregatePrototype, "AggregateError");
                error.write("errors", out);
                error.write("message", "All promises were rejected");
                realm.callback(cap.reject(), error);
              } else realm.callback(cap.resolve(), out);
            }
          };
      JsObject bag = keyed ? realm.requireObject(input) : null;
      Iterator<Object> names = keyed ? JsProxy.keys(bag).iterator() : null;
      if (!keyed) it = realm.new Cursor(input, false);
      for (int i = 0; ; i++) {
        realm.tick();
        Object value, key;
        if (keyed) {
          if (!names.hasNext()) break;
          key = names.next();
          if (!bag.enumerable(key)) continue;
          value = realm.read(bag, key);
        } else {
          key = Integer.toString(i);
          value = it.step(false);
          if (it.done) break;
        }
        if (!race) out.write(key, UNDEFINED);
        JsObject p = realm.requireObject(realm.invokeCallback(resolve, ctor, value));
        boolean[] used = {false};
        remaining[0]++;
        Object[] callbacks = {cap.resolve(), cap.reject()};
        for (int j = 0; j < 2 && !race; j++) {
          boolean failure = j == 1;
          if (!settled && failure != any) continue;
          callbacks[j] =
              new Builtin(
                  realm,
                  "",
                  1,
                  (s, a) -> {
                    if (used[0]) return UNDEFINED;
                    used[0] = true;
                    Object v = arg(a, 0);
                    if (settled) {
                      JsObject record = new JsObject(realm, realm.objectPrototype);
                      record.write("status", failure ? "rejected" : "fulfilled");
                      record.write(failure ? "reason" : "value", v);
                      v = record;
                    }
                    out.write(key, v);
                    finish.run();
                    return UNDEFINED;
                  });
        }
        realm.invokeCallback(realm.read(p, "then"), p, callbacks);
      }
      finish.run();
    } catch (GuestException e) {
      if (e.kind() == JsException.Kind.CANCELLED) throw e;
      if (it != null) it.closeAbrupt(e);
      realm.callback(cap.reject(), realm.reason(e));
    }
    return cap.result();
  }

  public static void promises(RuntimeRealm realm) {
    if (realm.promiseConstructor != null) return;
    realm.promiseConstructor =
        new Builtin(
            realm,
            "Promise",
            1,
            (self, args) -> {
              throw new GuestException("TypeError", "Promise requires new");
            });
    realm.install("Promise", realm.promiseConstructor);
    ErrorBuiltins.errors(realm);
    realm.aggregatePrototype = new JsObject(realm, realm.baseError.proto);
    realm.aggregatePrototype.write("name", "AggregateError");
    Builtin aggregate =
        new Builtin(
            realm,
            "AggregateError",
            2,
            (s, a) -> {
              ErrorValue error = new ErrorValue(realm, realm.aggregatePrototype, "AggregateError");
              if (arg(a, 1) != UNDEFINED) error.detail("message", string(a[1]));
              if (arg(a, 2) instanceof JsObject opts && opts.has("cause"))
                error.detail("cause", realm.read(opts, "cause"));
              error.write(
                  "errors", ArrayBuiltins.arrayFrom(realm, UNDEFINED, new Object[] {arg(a, 0)}));
              error.setAttributes("errors", PropertyAttributes.METHOD);
              return error;
            });
    aggregate.prototype = realm.baseError;
    aggregate.construct = aggregate.body;
    aggregate.properties.put("prototype", realm.aggregatePrototype);
    realm.aggregatePrototype.write("constructor", aggregate);
    realm.aggregatePrototype.write("message", "");
    for (String key : List.of("message", "name", "constructor"))
      realm.aggregatePrototype.setAttributes(key, PropertyAttributes.METHOD);
    realm.install("AggregateError", aggregate);
    realm.promisePrototype.properties.put(tagKey, "Promise");
    realm.promisePrototype.setAttributes(tagKey, PropertyAttributes.INFO);
    realm.promisePrototype.setAttributes("constructor", PropertyAttributes.METHOD);
    realm.promiseConstructor.properties.put(
        speciesKey,
        new PropertyAccessor(new Builtin(realm, "get [Symbol.species]", 0, (s, a) -> s), null));
    realm.promiseConstructor.setAttributes(speciesKey, PropertyAttributes.INFO);
    for (String name : List.of("all", "any", "race", "allSettled", "allKeyed", "allSettledKeyed"))
      realm.method(realm.promiseConstructor, name, 1, (s, a) -> combine(realm, s, name, arg(a, 0)));
    realm.method(
        realm.promiseConstructor,
        "withResolvers",
        0,
        (s, a) -> {
          Capability c = capability(realm, s);
          JsObject record = new JsObject(realm, realm.objectPrototype);
          record.write("promise", c.result());
          record.write("resolve", c.resolve());
          record.write("reject", c.reject());
          return record;
        });
    realm.method(
        realm.promiseConstructor,
        "try",
        1,
        (s, a) -> {
          realm.requireObject(s);
          Object value;
          try {
            value =
                realm.callback(
                    arg(a, 0), a.length < 2 ? new Object[0] : Arrays.copyOfRange(a, 1, a.length));
          } catch (GuestException e) {
            return promiseCapability(realm, s, realm.reason(e), true);
          }
          return promiseCapability(realm, s, value, false);
        });
    realm.method(
        realm.promisePrototype,
        "finally",
        1,
        (s, a) -> {
          JsObject self = realm.requireObject(s);
          JsObject ctor = promiseSpecies(realm, self);
          Object fn = arg(a, 0);
          Object[] pair = {fn, fn};
          if (typeOf(fn).equals("function"))
            for (int j = 0; j < 2; j++) {
              boolean failure = j == 1;
              pair[j] =
                  new Builtin(
                      realm,
                      "",
                      1,
                      (ignored, args) -> {
                        Object value = arg(args, 0);
                        JsObject result =
                            realm.requireObject(
                                promiseCapability(realm, ctor, realm.callback(fn), false));
                        return realm.invokeCallback(
                            realm.read(result, "then"),
                            result,
                            new Builtin(
                                realm,
                                "",
                                0,
                                (receiver, unused) -> {
                                  if (failure) throw GuestException.guest(value);
                                  return value;
                                }));
                      });
            }
          return realm.invokeCallback(realm.read(self, "then"), self, pair);
        });

    realm.promiseConstructor.properties.put("prototype", realm.promisePrototype);
    realm.promisePrototype.properties.put("constructor", realm.promiseConstructor);
    realm.method(
        realm.promiseConstructor,
        "resolve",
        1,
        (self, args) -> promiseCapability(realm, self, arg(args, 0), false));
    realm.method(
        realm.promiseConstructor,
        "reject",
        1,
        (self, args) -> promiseCapability(realm, self, arg(args, 0), true));
    realm.method(
        realm.promisePrototype,
        "then",
        2,
        (self, args) -> {
          if (!(self instanceof Promise p))
            throw new GuestException("TypeError", "Expected promise");
          return p.chain(arg(args, 0), arg(args, 1));
        });
    realm.method(
        realm.promisePrototype,
        "catch",
        1,
        (self, args) -> {
          return realm.invokeCallback(
              realm.read(realm.box(self), "then"), self, UNDEFINED, arg(args, 0));
        });
  }

  public static Promise constructPromise(RuntimeRealm realm, Object executor) {
    if (!typeOf(executor).equals("function"))
      throw new GuestException("TypeError", "Expected executor");
    Promise p = realm.new Promise();
    Builtin resolve =
        new Builtin(
            realm,
            "",
            1,
            (self, args) -> {
              p.resolve(arg(args, 0), false);
              return UNDEFINED;
            });
    Builtin reject =
        new Builtin(
            realm,
            "",
            1,
            (self, args) -> {
              p.resolve(arg(args, 0), true);
              return UNDEFINED;
            });
    try {
      realm.callback(executor, resolve, reject);
    } catch (GuestException e) {
      realm.reject(p, e);
    }
    return p;
  }
}
