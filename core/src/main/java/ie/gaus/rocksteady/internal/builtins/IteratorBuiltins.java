package ie.gaus.rocksteady.internal.builtins;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.builtins.IteratorHelper.closeAfter;
import static ie.gaus.rocksteady.internal.builtins.IteratorHelper.helper;
import static ie.gaus.rocksteady.internal.builtins.IteratorHelper.invalid;
import static ie.gaus.rocksteady.internal.runtime.Values.arg;
import static ie.gaus.rocksteady.internal.runtime.Values.number;
import static ie.gaus.rocksteady.internal.runtime.Values.string;
import static ie.gaus.rocksteady.internal.runtime.Values.truth;
import static ie.gaus.rocksteady.internal.runtime.Values.typeOf;

import ie.gaus.rocksteady.JsException;
import ie.gaus.rocksteady.internal.builtins.IteratorHelper.Zip;
import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.objects.PropertyAccessor;
import ie.gaus.rocksteady.internal.objects.PropertyAttributes;
import ie.gaus.rocksteady.internal.runtime.Functions.Builtin;
import ie.gaus.rocksteady.internal.runtime.GuestException;
import ie.gaus.rocksteady.internal.runtime.Limits;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm.Cursor;
import java.util.*;

public final class IteratorBuiltins {
  static RuntimeRealm.Cursor cursor(RuntimeRealm r, Object input) {
    if (input instanceof String) {
      Object method = r.primitiveRead(r.box(input).get(r.iteratorKey), input);
      return r.new Cursor(r.requireObject(r.invokeCallback(method, input)));
    }
    JsObject o = r.requireObject(input);
    Object fn = r.read(o, r.iteratorKey);
    return r
    .new Cursor(fn == null || fn == UNDEFINED ? o : r.requireObject(r.invokeCallback(fn, o)));
  }

  private static void inherited(
      RuntimeRealm r, JsObject p, Object key, String label, Object value) {
    Builtin get = new Builtin(r, "get " + label, 0, (s, a) -> value);
    Builtin set =
        new Builtin(
            r,
            "set " + label,
            1,
            (s, a) -> {
              JsObject target = r.requireObject(s);
              ErrorBuiltins.setIgnoringPrototype(r, p, target, key, arg(a, 0));
              return UNDEFINED;
            });
    p.properties.put(key, new PropertyAccessor(get, set));
    p.setAttributes(key, PropertyAttributes.INFO);
  }

  public static void install(RuntimeRealm r, JsObject p) {
    Builtin ctor =
        new Builtin(
            r,
            "Iterator",
            0,
            (s, a) -> {
              throw invalid();
            });
    r.install("Iterator", ctor);
    ctor.properties.put("prototype", p);
    inherited(r, p, "constructor", "constructor", ctor);
    p.properties.put(
        r.disposeKey,
        new Builtin(
            r,
            "[Symbol.dispose]",
            0,
            (s, a) -> {
              Object close = r.read(r.box(s), "return");
              if (close != null && close != UNDEFINED) r.invokeCallback(close, s);
              return UNDEFINED;
            }));
    p.setAttributes(r.disposeKey, PropertyAttributes.METHOD);
    p.properties.put(r.iteratorKey, new Builtin(r, "[Symbol.iterator]", 0, (s, a) -> s));
    p.setAttributes(r.iteratorKey, PropertyAttributes.METHOD);
    inherited(r, p, r.tagKey, "[Symbol.toStringTag]", "Iterator");
    JsObject proto = new JsObject(r, p);
    proto.properties.put(r.tagKey, "Iterator Helper");
    proto.setAttributes(r.tagKey, PropertyAttributes.INFO);
    for (String name : List.of("next", "return"))
      r.method(
          proto,
          name,
          0,
          (s, a) -> {
            IteratorHelper h = helper(s);
            if (h.op.equals("from")) throw invalid();
            return h.next(name.equals("return"));
          });
    for (String name : List.of("zip", "zipKeyed"))
      r.method(
          ctor,
          name,
          1,
          (s, a) ->
              new IteratorHelper(r, proto, null, name, new Zip(r, name.equals("zipKeyed"), a), 0));
    r.method(
        ctor,
        "concat",
        0,
        (s, a) -> {
          Object[][] pairs = new Object[a.length][];
          for (int i = 0; i < a.length; i++) {
            JsObject o = r.requireObject(a[i]);
            Object method = r.read(o, r.iteratorKey);
            if (!typeOf(method).equals("function")) throw invalid();
            pairs[i] = new Object[] {o, method};
          }
          return new IteratorHelper(
              r, proto, r.new Cursor(r.elements(pairs), false), "concat", null, 0);
        });
    JsObject wrapper = new JsObject(r, p);
    for (String name : List.of("next", "return"))
      r.method(
          wrapper,
          name,
          0,
          (s, a) -> {
            IteratorHelper h = helper(s);
            if (!h.op.equals("from")) throw invalid();
            RuntimeRealm.Cursor it = h.outer;
            if (it.iterator == null) return h.next(name.equals("return"));
            Object fn = name.equals("next") ? it.advance : r.read(it.iterator, "return");
            if (name.equals("return") && (fn == null || fn == UNDEFINED))
              return r.iteration(UNDEFINED, true);
            return r.invokeCallback(fn, it.iterator);
          });
    r.method(
        ctor,
        "from",
        1,
        (s, a) -> {
          var it = cursor(r, arg(a, 0));
          if (it.iterator != null)
            for (JsObject o = JsProxy.proto(it.iterator); o != null; o = JsProxy.proto(o)) {
              r.tick();
              if (o == p) return it.iterator;
            }
          return new IteratorHelper(r, wrapper, it, "from", null, 0);
        });
    for (String name :
        List.of(
            "map",
            "filter",
            "drop",
            "take",
            "flatMap",
            "chunks",
            "windows",
            "reduce",
            "toArray",
            "forEach",
            "every",
            "some",
            "find",
            "includes",
            "join")) {
      r.method(
          p,
          name,
          name.equals("toArray") ? 0 : 1,
          (s, a) -> {
            JsObject obj = r.requireObject(s);
            Object fn = arg(a, 0);
            long count = 0;
            try {
              switch (name) {
                case "take", "drop", "chunks", "windows" -> {
                  if (name.equals("chunks") || name.equals("windows")) {
                    if (!(fn instanceof Double d) || !Double.isFinite(d) || d != Math.floor(d))
                      throw invalid();
                    if (d <= 0 || d > 4294967295L)
                      throw new GuestException("RangeError", "Invalid iterator size");
                    if (name.equals("windows")
                        && arg(a, 1) != UNDEFINED
                        && !"only-full".equals(a[1])
                        && !"allow-partial".equals(a[1])) throw invalid();
                  }
                  double n = number(fn);
                  count = (long) n;
                  if (Double.isNaN(n)
                      || count < 0
                      || Double.isFinite(n) && count > 9007199254740991L)
                    throw new GuestException("RangeError", "Invalid iterator limit");
                }
                case "join" -> fn = fn == UNDEFINED ? "," : string(fn);
                case "toArray" -> {}
                case "includes" -> {
                  Object skip = arg(a, 1);
                  if (skip != UNDEFINED) {
                    if (!(skip instanceof Double d) || d != Math.floor(d)) throw invalid();
                    if (d < 0 || Double.isFinite(d) && d > 9007199254740991L)
                      throw new GuestException("RangeError", "Invalid iterator skip count");
                    count = d.longValue();
                  }
                }
                default -> {
                  if (!typeOf(fn).equals("function")) throw invalid();
                }
              }
            } catch (GuestException e) {
              if (e.kind() == JsException.Kind.CANCELLED) throw e;
              try {
                Object close = r.read(obj, "return");
                if (typeOf(close).equals("function")) r.invokeCallback(close, obj);
              } catch (GuestException other) {
                if (other.kind() == JsException.Kind.CANCELLED) throw other;
              }
              throw e;
            }
            var it = r.new Cursor(obj);
            if (switch (name) {
              case "map", "filter", "take", "drop", "flatMap", "chunks", "windows" -> true;
              default -> false;
            })
              return new IteratorHelper(
                  r, proto, it, name, name.equals("windows") ? arg(a, 1) : fn, count);
            if (name.equals("includes")) while (count-- > 0 && !it.done) it.step(true);
            JsObject list = name.equals("toArray") ? r.array(0) : null;
            StringBuilder text = name.equals("join") ? new StringBuilder() : null;
            Object acc = arg(a, 1);
            long index = 0;
            while (true) {
              Object v = it.step(false);
              if (it.done)
                return switch (name) {
                  case "reduce" -> {
                    if (index == 0 && a.length < 2) throw invalid();
                    yield acc;
                  }
                  case "toArray" -> list;
                  case "join" -> text.toString();
                  case "every" -> true;
                  case "some", "includes" -> false;
                  default -> UNDEFINED;
                };
              try {
                switch (name) {
                  case "reduce" ->
                      acc =
                          index == 0 && a.length < 2
                              ? v
                              : r.invokeCallback(fn, UNDEFINED, acc, v, (double) index);
                  case "join" -> {
                    if (index > 0) text.append(fn);
                    if (v != null && v != UNDEFINED) text.append(string(v));
                    if (text.length() > Limits.MAX_STRING)
                      throw new GuestException("RangeError", "String length limit");
                  }
                  case "toArray" -> list.write(Long.toString(index), v);
                  case "includes" -> {
                    if (Objects.equals(fn, v)
                        || fn instanceof Double x
                            && v instanceof Double y
                            && x.doubleValue() == y.doubleValue()) {
                      it.close();
                      return true;
                    }
                  }
                  default -> {
                    boolean match = truth(r.invokeCallback(fn, UNDEFINED, v, (double) index));
                    if (!name.equals("forEach") && match != name.equals("every")) {
                      it.close();
                      return name.equals("find") ? v : match;
                    }
                  }
                }
              } catch (GuestException e) {
                closeAfter(it, e);
              }
              index++;
            }
          });
    }
  }
}
