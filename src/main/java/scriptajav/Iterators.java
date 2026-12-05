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
  private boolean closed, busy, started;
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

  private static final class Zip {
    final List<Realm.Cursor> inputs = new ArrayList<>();
    final List<Object> keys;
    final String mode;
    final Object[] padding;

    Zip(Realm r, boolean keyed, Object[] a) {
      Obj collection = r.requireObject(Engine.arg(a, 0));
      Object opts = Engine.arg(a, 1);
      Obj options = opts == UNDEFINED ? null : r.requireObject(opts);
      Object m = options == null ? UNDEFINED : r.read(options, "mode");
      if (m == UNDEFINED) m = "shortest";
      if (!(m instanceof String s) || !Set.of("shortest", "strict", "longest").contains(s))
        throw invalid();
      mode = s;
      Object pad =
          mode.equals("longest") && options != null ? r.read(options, "padding") : UNDEFINED;
      if (pad != UNDEFINED) r.requireObject(pad);
      keys = keyed ? new ArrayList<>() : null;
      Realm.Cursor source = keyed ? null : r.new Cursor(collection, false);
      try {
        if (keyed) {
          for (Object key : Reflection.keys(collection)) {
            if (!collection.enumerable(key)) continue;
            Object value = r.read(collection, key);
            if (value == UNDEFINED) continue;
            keys.add(key);
            inputs.add(cursor(r, r.requireObject(value)));
          }
        } else {
          while (true) {
            Object item = source.step(false);
            if (source.done) break;
            inputs.add(cursor(r, r.requireObject(item)));
          }
        }
        padding = new Object[inputs.size()];
        Arrays.fill(padding, UNDEFINED);
        if (pad != UNDEFINED) {
          if (keyed) {
            for (int i = 0; i < keys.size(); i++) padding[i] = r.read((Obj) pad, keys.get(i));
          } else {
            Realm.Cursor it = r.new Cursor(pad, false);
            for (int i = 0; i < padding.length && !it.done; i++) padding[i] = it.step(false);
            it.close();
          }
        }
      } catch (Error e) {
        close(e);
        if (source != null && !source.stepping) closeAfter(source, e);
        throw e;
      }
    }

    void close(Error failure) {
      if (failure != null && failure.kind.equals("Cancelled")) throw failure;
      Error pending = failure;
      for (Realm.Cursor it : inputs.reversed()) {
        if (it.stepping) continue;
        try {
          it.close();
        } catch (Error e) {
          if (e.kind.equals("Cancelled")) throw e;
          if (pending == null) pending = e;
        }
      }
      if (failure == null && pending != null) throw pending;
    }

    Obj step(Realm r) {
      boolean any = false;
      Obj row = keys == null ? r.array(inputs.size()) : new Obj(r, null);
      for (int i = 0; i < inputs.size(); i++) {
        Realm.Cursor it = inputs.get(i);
        Object value = it.step(false);
        if (it.done) {
          if (mode.equals("shortest")) {
            close(null);
            return null;
          }
          if (mode.equals("strict")) {
            if (i != 0) throw invalid();
            for (int j = 1; j < inputs.size(); j++) {
              Realm.Cursor remaining = inputs.get(j);
              remaining.step(true);
              if (!remaining.done) throw invalid();
            }
            return null;
          }
          value = padding[i];
        } else any = true;
        row.write(keys == null ? Integer.toString(i) : keys.get(i), value);
      }
      return any ? row : null;
    }
  }

  private Obj next(boolean stop) {
    if (busy) throw invalid();
    if (closed) return owner.iteration(UNDEFINED, true);
    if (stop && !started) {
      closed = true;
      if (arg instanceof Zip zip) zip.close(null);
      else outer.close();
      return owner.iteration(UNDEFINED, true);
    }
    started = true;
    busy = true;
    try {
      if (arg instanceof Zip zip) {
        if (stop) zip.close(null);
        Obj row = stop ? null : zip.step(owner);
        closed = row == null;
        return owner.iteration(closed ? UNDEFINED : row, closed);
      }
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
          if ((op.equals("chunks")
                  || op.equals("windows") && "allow-partial".equals(arg) && index == 0)
              && !window.isEmpty()) return owner.iteration(owner.elements(window.toArray()), false);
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
            else {
              window.removeFirst();
              index++;
            }
          }
        }
        return owner.iteration(v, false);
      }
    } catch (Error e) {
      closed = true;
      if (arg instanceof Zip zip) zip.close(e);
      else if (!outer.stepping) closeAfter(outer, e);
      throw e;
    } finally {
      busy = false;
    }
  }

  private static Realm.Cursor cursor(Realm r, Object input) {
    if (input instanceof String) {
      Object method = r.primitiveRead(r.box(input).get(r.iteratorKey), input);
      return r.new Cursor(r.requireObject(r.invokeCallback(method, input)));
    }
    Obj o = r.requireObject(input);
    Object fn = r.read(o, r.iteratorKey);
    return r
    .new Cursor(fn == null || fn == UNDEFINED ? o : r.requireObject(r.invokeCallback(fn, o)));
  }

  private static void inherited(Realm r, Obj p, Object key, String label, Object value) {
    Builtin get = new Builtin(r, "get " + label, 0, (s, a) -> value);
    Builtin set =
        new Builtin(
            r,
            "set " + label,
            1,
            (s, a) -> {
              Obj target = r.requireObject(s);
              if (target == p) throw invalid();
              if (target.owns(key)) r.assign(target, key, arg(a, 0));
              else {
                if (!target.extensible) throw invalid();
                target.write(key, arg(a, 0));
              }
              return UNDEFINED;
            });
    p.properties.put(key, new Accessor(get, set));
    p.setAttributes(key, Attributes.INFO);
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
    p.setAttributes(r.disposeKey, Attributes.METHOD);
    p.properties.put(r.iteratorKey, new Builtin(r, "[Symbol.iterator]", 0, (s, a) -> s));
    p.setAttributes(r.iteratorKey, Attributes.METHOD);
    inherited(r, p, r.tagKey, "[Symbol.toStringTag]", "Iterator");
    Obj proto = new Obj(r, p);
    proto.properties.put(r.tagKey, "Iterator Helper");
    proto.setAttributes(r.tagKey, Attributes.INFO);
    for (String name : List.of("next", "return"))
      r.method(
          proto,
          name,
          0,
          (s, a) -> {
            Iterators h = helper(s);
            if (h.op.equals("from")) throw invalid();
            return h.next(name.equals("return"));
          });
    for (String name : List.of("zip", "zipKeyed"))
      r.method(
          ctor,
          name,
          1,
          (s, a) -> new Iterators(r, proto, null, name, new Zip(r, name.equals("zipKeyed"), a), 0));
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
    Obj wrapper = new Obj(r, p);
    for (String name : List.of("next", "return"))
      r.method(
          wrapper,
          name,
          0,
          (s, a) -> {
            Iterators h = helper(s);
            if (!h.op.equals("from")) throw invalid();
            Realm.Cursor it = h.outer;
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
            for (Obj o = it.iterator.prototype; o != null; o = o.prototype)
              if (o == p) return it.iterator;
          return new Iterators(r, wrapper, it, "from", null, 0);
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
                    if (d <= 0 || d > 4294967295L)
                      throw new Error("RangeError", "Invalid iterator size");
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
                    throw new Error("RangeError", "Invalid iterator limit");
                }
                case "join" -> fn = fn == UNDEFINED ? "," : string(fn);
                case "toArray" -> {}
                case "includes" -> {
                  Object skip = arg(a, 1);
                  if (skip != UNDEFINED) {
                    if (!(skip instanceof Double d) || d != Math.floor(d)) throw invalid();
                    if (d < 0 || Double.isFinite(d) && d > 9007199254740991L)
                      throw new Error("RangeError", "Invalid iterator skip count");
                    count = d.longValue();
                  }
                }
                default -> {
                  if (!typeOf(fn).equals("function")) throw invalid();
                }
              }
            } catch (Error e) {
              if (e.kind.equals("Cancelled")) throw e;
              try {
                Object close = r.read(obj, "return");
                if (typeOf(close).equals("function")) r.invokeCallback(close, obj);
              } catch (Error other) {
                if (other.kind.equals("Cancelled")) throw other;
              }
              throw e;
            }
            var it = r.new Cursor(obj);
            if (switch (name) {
              case "map", "filter", "take", "drop", "flatMap", "chunks", "windows" -> true;
              default -> false;
            })
              return new Iterators(
                  r, proto, it, name, name.equals("windows") ? arg(a, 1) : fn, count);
            if (name.equals("includes")) while (count-- > 0 && !it.done) it.step(true);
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
