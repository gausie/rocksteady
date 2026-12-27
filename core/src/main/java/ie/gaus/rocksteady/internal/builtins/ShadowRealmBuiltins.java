package ie.gaus.rocksteady.internal.builtins;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.runtime.RuntimeRealm.tagKey;
import static ie.gaus.rocksteady.internal.runtime.Values.arg;
import static ie.gaus.rocksteady.internal.runtime.Values.string;
import static ie.gaus.rocksteady.internal.runtime.Values.typeOf;

import ie.gaus.rocksteady.JsException;
import ie.gaus.rocksteady.ModuleResolver.Kind;
import ie.gaus.rocksteady.ModuleResolver.Request;
import ie.gaus.rocksteady.internal.ir.Instructions.Code;
import ie.gaus.rocksteady.internal.modules.ModuleGraph;
import ie.gaus.rocksteady.internal.modules.ModuleInstance;
import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.objects.PropertyAttributes;
import ie.gaus.rocksteady.internal.objects.Symbol;
import ie.gaus.rocksteady.internal.runtime.BindingCell;
import ie.gaus.rocksteady.internal.runtime.EvalScope;
import ie.gaus.rocksteady.internal.runtime.Frame;
import ie.gaus.rocksteady.internal.runtime.Functions.Builtin;
import ie.gaus.rocksteady.internal.runtime.GuestException;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import ie.gaus.rocksteady.internal.runtime.Steps;
import ie.gaus.rocksteady.internal.runtime.Trampoline;
import ie.gaus.rocksteady.internal.runtime.Values;
import java.math.BigInteger;
import java.util.Map;
import java.util.function.*;

public final class ShadowRealmBuiltins {
  /// A ShadowRealm object. It holds a separate realm and the module graph of that realm.
  public static final class Shadow extends JsObject {
    public final RuntimeRealm child;
    public final ModuleGraph graph;

    public Shadow(RuntimeRealm parent, JsObject proto) {
      super(parent, proto);
      child = parent.shadowChild();
      graph = child.scriptResolver == null ? null : new ModuleGraph(child, child.scriptResolver);
    }
  }

  private static GuestException shadowType() {
    return new GuestException("TypeError", "Invalid ShadowRealm operation");
  }

  // Only primitives and newly wrapped callables may cross the boundary.
  static Object wrapShadow(RuntimeRealm realm, RuntimeRealm source, Object value) {
    try {
      return wrapShadowValue(realm, source, value);
    } catch (GuestException e) {
      if (e.kind() == JsException.Kind.CANCELLED) throw e;
      throw shadowType();
    }
  }

  static Object wrapShadowValue(RuntimeRealm realm, RuntimeRealm source, Object value) {
    value = Values.flat(value);
    if (value == null
        || value == UNDEFINED
        || value instanceof Double
        || value instanceof Boolean
        || value instanceof String
        || value instanceof BigInteger
        || value instanceof Symbol) return value;
    if (!(value instanceof JsObject obj) || !typeOf(value).equals("function")) throw shadowType();
    Object size = obj.owns("length") ? source.read(obj, "length") : UNDEFINED;
    double length = size instanceof Double d && d > 0 ? Math.floor(d) : 0;
    Object name = source.read(obj, "name");
    Builtin wrapper =
        new Builtin(
            realm,
            Values.flat(name) instanceof String s ? s : "",
            0,
            (receiver, args) -> {
              Object self = wrapShadow(source, realm, receiver);
              Object[] wrapped = new Object[args.length];
              for (int i = 0; i < args.length; i++) wrapped[i] = wrapShadow(source, realm, args[i]);
              return shadowCall(realm, source, () -> source.invokeCallback(obj, self, wrapped));
            });
    wrapper.properties.put("length", length);
    return wrapper;
  }

  static Object shadowCall(RuntimeRealm realm, RuntimeRealm other, Supplier<Object> action) {
    int suspended = other.nesting;
    other.nesting = realm.nesting;
    Steps.inheritSteps(other, realm);
    try {
      return other.boundary(() -> wrapShadow(realm, other, action.get()));
    } catch (GuestException e) {
      if (e.kind() == JsException.Kind.CANCELLED) realm.cancel();

      throw shadowType();
    } finally {
      Steps.inheritSteps(realm, other);
      other.nesting = suspended;
    }
  }

  static Object shadowEval(RuntimeRealm realm, Code code) {
    Frame frame = EvalScope.frame(realm, code, null);
    frame.receiver = realm.globalObject;
    return Trampoline.execute(realm, frame);
  }

  public static JsObject shadowRealms(RuntimeRealm realm) {
    if (realm.shadowPrototype != null) return realm.shadowPrototype;
    JsObject proto = realm.shadowPrototype = new JsObject(realm, realm.objectPrototype);
    realm.relinkSelf();
    Builtin ctor =
        new Builtin(
            realm,
            "ShadowRealm",
            0,
            (s, a) -> {
              throw shadowType();
            });
    ctor.construct = (s, a) -> new Shadow(realm, proto);
    ctor.properties.put("prototype", proto);
    ctor.setAttributes("prototype", PropertyAttributes.FIXED);
    proto.properties.put("constructor", ctor);
    proto.setAttributes("constructor", PropertyAttributes.METHOD);
    proto.properties.put(tagKey, "ShadowRealm");
    proto.setAttributes(tagKey, PropertyAttributes.INFO);
    realm.method(
        proto,
        "evaluate",
        1,
        (s, a) -> {
          if (!(s instanceof Shadow shadow) || !(arg(a, 0) instanceof String text))
            throw shadowType();
          Code code = shadow.child.scriptCode(text);
          return shadowCall(realm, shadow.child, () -> shadowEval(shadow.child, code));
        });
    realm.method(
        proto,
        "importValue",
        2,
        (s, a) -> {
          if (!(s instanceof Shadow shadow)) throw shadowType();
          String spec = string(arg(a, 0));
          if (!(arg(a, 1) instanceof String name)) throw shadowType();
          PromiseBuiltins.promises(realm);
          JsPromise result = new JsPromise(realm);
          realm.jobs.addLast(
              () -> {
                try {
                  Object value =
                      shadowCall(
                          realm,
                          shadow.child,
                          () -> {
                            if (shadow.graph == null) throw shadowType();
                            ModuleInstance module =
                                shadow.graph.load(
                                    new Request(
                                        shadow.child.scriptId, spec, Kind.SHADOW_IMPORT, Map.of()));
                            BindingCell binding = module.exports.get(name);
                            if (binding == null) throw shadowType();
                            return binding.get();
                          });
                  result.resolve(value, false);
                } catch (GuestException e) {
                  if (e.kind() == JsException.Kind.CANCELLED) throw e;
                  ErrorBuiltins.errors(realm);
                  result.resolve(
                      realm.typeErrorConstructor.invoke("ShadowRealm import failed"), true);
                }
              });
          return result;
        });
    realm.install("ShadowRealm", ctor);
    return proto;
  }

  // Only the embedding harness can link realms. Independent Java hosts keep
  // the existing ownership checks for imports, exports and calls.
}
