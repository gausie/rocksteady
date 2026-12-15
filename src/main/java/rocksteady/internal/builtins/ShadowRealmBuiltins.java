package rocksteady.internal.builtins;

import static rocksteady.Engine.UNDEFINED;
import static rocksteady.internal.runtime.RuntimeRealm.tagKey;
import static rocksteady.internal.runtime.Values.arg;
import static rocksteady.internal.runtime.Values.string;
import static rocksteady.internal.runtime.Values.typeOf;

import java.math.BigInteger;
import java.util.Map;
import java.util.function.*;
import rocksteady.ModuleResolver.Kind;
import rocksteady.ModuleResolver.Request;
import rocksteady.internal.compiler.Instructions.Code;
import rocksteady.internal.compiler.ScriptCompiler;
import rocksteady.internal.modules.ModuleInstance;
import rocksteady.internal.objects.JsObject;
import rocksteady.internal.objects.PropertyAttributes;
import rocksteady.internal.objects.Symbol;
import rocksteady.internal.runtime.BindingCell;
import rocksteady.internal.runtime.Environment;
import rocksteady.internal.runtime.Frame;
import rocksteady.internal.runtime.Functions.Builtin;
import rocksteady.internal.runtime.GuestException;
import rocksteady.internal.runtime.RuntimeRealm;
import rocksteady.internal.runtime.RuntimeRealm.Promise;
import rocksteady.internal.runtime.RuntimeRealm.Shadow;

public final class ShadowRealmBuiltins {
  private static GuestException shadowType() {
    return new GuestException("TypeError", "Invalid ShadowRealm operation");
  }

  // Only primitives and newly wrapped callables may cross the boundary.
  static Object wrapShadow(RuntimeRealm realm, RuntimeRealm source, Object value) {
    try {
      return wrapShadowValue(realm, source, value);
    } catch (GuestException e) {
      if (e.kind.equals("Cancelled")) throw e;
      throw shadowType();
    }
  }

  static Object wrapShadowValue(RuntimeRealm realm, RuntimeRealm source, Object value) {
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
            name instanceof String s ? s : "",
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
    other.remaining = realm.remaining;
    try {
      return other.boundary(() -> wrapShadow(realm, other, action.get()));
    } catch (GuestException e) {
      if (e.kind.equals("Cancelled")) realm.cancel();

      throw shadowType();
    } finally {
      realm.remaining = other.remaining;
      other.nesting = suspended;
    }
  }

  static Object shadowEval(RuntimeRealm realm, Code code, boolean global) {
    Frame frame =
        new Frame(code, global ? realm.globals : new Environment(realm.globals), Frame.SCRIPT);
    frame.receiver = realm.globalObject;
    frame.pc = 1;
    realm.enter(frame, code.instructions().getFirst());
    return realm.execute(frame);
  }

  public static JsObject shadowRealms(RuntimeRealm realm) {
    if (realm.shadowPrototype != null) return realm.shadowPrototype;
    JsObject proto = realm.shadowPrototype = new JsObject(realm, realm.objectPrototype);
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
          Code code =
              new ScriptCompiler(
                      text,
                      false,
                      realm.legacyShadowForTests != null
                          && realm.legacyShadowForTests.getAsBoolean())
                  .compile();
          boolean global =
              realm.globalEvalForTests != null && realm.globalEvalForTests.test(text, code);
          return shadowCall(realm, shadow.child, () -> shadowEval(shadow.child, code, global));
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
          Promise result = realm.new Promise();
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
                  if (e.kind.equals("Cancelled")) throw e;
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
