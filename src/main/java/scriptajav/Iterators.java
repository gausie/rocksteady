package scriptajav;

import static scriptajav.Engine.*;

import java.util.*;
import scriptajav.Engine.Error;

final class Iterators extends Obj {
  private final Realm.Cursor outer;
  private Realm.Cursor inner;
  private final String op;
  private final Object arg;
  private long left, index;
  private boolean closed, busy;
  private final List<Object> window = new ArrayList<>();

  private Iterators(Realm r, Obj proto, Realm.Cursor source, String op, Object arg, long count) {
    super(r, proto);
    outer = source;
    this.op = op;
    this.arg = arg;
    left = count;
  }

  private static Error invalid() {
    return new Error("TypeError", "Invalid iterator operation");
  }

  private static Iterators helper(Object v) {
    if (v instanceof Iterators h) return h;
    throw invalid();
  }

  private static void closeAfter(Realm.Cursor it, Error e) {
    if (!e.kind.equals("Cancelled"))
      try {
        it.close();
      } catch (Error other) {
        if (other.kind.equals("Cancelled")) throw other;
      }
    throw e;
  }

  private Obj next(boolean stop) {
    if (busy) throw invalid();
    if (closed) return owner.iteration(UNDEFINED, true);
    busy = true;
    try {
      if (stop || op.equals("take") && left == 0) {
        closed = true;
        try {
          if (inner != null) inner.close();
        } finally {
          outer.close();
        }
        return owner.iteration(UNDEFINED, true);
      }
      while (true) {
        if (inner != null) {
          Object v = inner.step(false);
          if (!inner.done) return owner.iteration(v, false);
          inner = null;
        }
        if (op.equals("drop") && left > 0) {
          left--;
          outer.step(true);
          if (!outer.done) continue;
        }
        Object v = outer.step(false);
        if (outer.done) {
          closed = true;
          if (op.equals("chunks") && !window.isEmpty())
            return owner.iteration(owner.elements(window.toArray()), false);
          return owner.iteration(UNDEFINED, true);
        }
        switch (op) {
          case "concat" -> {
            Object[] pair = (Object[]) v;
            inner = owner.new Cursor(owner.requireObject(owner.invokeCallback(pair[1], pair[0])));
            continue;
          }
          case "take" -> left--;
          case "map" -> v = owner.invokeCallback(arg, UNDEFINED, v, (double) index++);
          case "filter" -> {
            if (!truth(owner.invokeCallback(arg, UNDEFINED, v, (double) index++))) continue;
          }
          case "flatMap" -> {
            Object value = owner.invokeCallback(arg, UNDEFINED, v, (double) index++);
            inner = cursor(owner, owner.requireObject(value));
            continue;
          }
          case "chunks", "windows" -> {
            window.add(v);
            if (window.size() < left) continue;
            v = owner.elements(window.toArray());
            if (op.equals("chunks")) window.clear();
            else window.removeFirst();
          }
        }
        return owner.iteration(v, false);
      }
    } catch (Error e) {
      closed = true;
      closeAfter(outer, e);
      throw e;
    } finally {
      busy = false;
    }
  }

  private static Realm.Cursor cursor(Realm r, Object input) {
    if (input instanceof String) return r.new Cursor(input, false);
    Obj o = r.requireObject(input);
    Object fn = r.read(o, r.iteratorKey);
    return r
    .new Cursor(fn == null || fn == UNDEFINED ? o : r.requireObject(r.invokeCallback(fn, o)));
  }

  static void install(Realm r, Obj p) {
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
    p.properties.put("constructor", ctor);
    p.setAttributes("constructor", Attributes.METHOD);
    p.properties.put(r.iteratorKey, new Builtin(r, "[Symbol.iterator]", 0, (s, a) -> s));
    p.setAttributes(r.iteratorKey, Attributes.METHOD);
    p.properties.put(r.tagKey, "Iterator");
    p.setAttributes(r.tagKey, Attributes.INFO);
    Obj proto = new Obj(r, p);
    proto.properties.put(r.tagKey, "Iterator Helper");
    proto.setAttributes(r.tagKey, Attributes.INFO);
    for (String name : List.of("next", "return"))
      r.method(proto, name, 0, (s, a) -> helper(s).next(name.equals("return")));
    r.method(
        ctor,
        "concat",
        0,
        (s, a) -> {
          Object[][] pairs = new Object[a.length][];
          for (int i = 0; i < a.length; i++) {
            Obj o = r.requireObject(a[i]);
            Object method = r.read(o, r.iteratorKey);
            if (!typeOf(method).equals("function")) throw invalid();
            pairs[i] = new Object[] {o, method};
          }
          return new Iterators(r, proto, r.new Cursor(r.elements(pairs), false), "concat", null, 0);
        });
    r.method(
        ctor,
        "from",
        1,
        (s, a) -> {
          var it = cursor(r, arg(a, 0));
          if (it.iterator != null)
            for (Obj o = it.iterator.prototype; o != null; o = o.prototype)
              if (o == p) return it.iterator;
          return new Iterators(r, proto, it, "from", null, 0);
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
            Obj obj = r.requireObject(s);
            Object fn = arg(a, 0);
            long count = 0;
            try {
              switch (name) {
                case "take", "drop", "chunks", "windows" -> {
                  if (name.equals("chunks") || name.equals("windows")) {
                    if (!(fn instanceof Double d) || !Double.isFinite(d) || d != Math.floor(d))
                      throw invalid();
                    if (name.equals("windows")
                        && arg(a, 1) != UNDEFINED
                        && !"only-full".equals(a[1])
                        && !"allow-partial".equals(a[1])) throw invalid();
                  }
                  double n = number(fn);
                  count = (long) n;
                  if (Double.isNaN(n)
                      || count < 0
                      || ((name.equals("chunks") || name.equals("windows"))
                          && (count == 0 || count > 4294967295L)))
                    throw new Error("RangeError", "Invalid iterator limit");
                }
                case "join" -> fn = fn == UNDEFINED ? "," : string(fn);
                case "toArray", "includes" -> {}
                default -> {
                  if (!typeOf(fn).equals("function")) throw invalid();
                }
              }
            } catch (Error e) {
              Object close = r.read(obj, "return");
              if (typeOf(close).equals("function")) r.invokeCallback(close, obj);
              throw e;
            }
            var it = r.new Cursor(obj);
            if (switch (name) {
              case "map", "filter", "take", "drop", "flatMap", "chunks", "windows" -> true;
              default -> false;
            }) return new Iterators(r, proto, it, name, fn, count);
            Obj list = name.equals("toArray") ? r.array(0) : null;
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
                    if (text.length() > 16777216)
                      throw new Error("RangeError", "String length limit");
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
              } catch (Error e) {
                closeAfter(it, e);
              }
              index++;
            }
          });
    }
  }
}
