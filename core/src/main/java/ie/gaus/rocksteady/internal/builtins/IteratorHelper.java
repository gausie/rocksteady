package ie.gaus.rocksteady.internal.builtins;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.runtime.Values.arg;
import static ie.gaus.rocksteady.internal.runtime.Values.truth;

import ie.gaus.rocksteady.JsException;
import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.runtime.GuestException;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm.Cursor;
import java.util.*;

final class IteratorHelper extends JsObject {
  final RuntimeRealm.Cursor outer;
  private RuntimeRealm.Cursor inner;
  final String op;
  private final Object arg;
  private long left, index;
  private boolean closed, busy, started;
  private final List<Object> window = new ArrayList<>();

  IteratorHelper(
      RuntimeRealm r,
      JsObject proto,
      RuntimeRealm.Cursor source,
      String op,
      Object arg,
      long count) {
    super(r, proto);
    outer = source;
    this.op = op;
    this.arg = arg;
    left = count;
  }

  static GuestException invalid() {
    return new GuestException("TypeError", "Invalid iterator operation");
  }

  static IteratorHelper helper(Object v) {
    if (v instanceof IteratorHelper h) return h;
    throw invalid();
  }

  static void closeAfter(RuntimeRealm.Cursor it, GuestException e) {
    if (e.kind() != JsException.Kind.CANCELLED)
      try {
        it.close();
      } catch (GuestException other) {
        if (other.kind() == JsException.Kind.CANCELLED) throw other;
      }
    throw e;
  }

  static final class Zip {
    final List<RuntimeRealm.Cursor> inputs = new ArrayList<>();
    final List<Object> keys;
    final String mode;
    final Object[] padding;

    Zip(RuntimeRealm r, boolean keyed, Object[] a) {
      JsObject collection = r.requireObject(arg(a, 0));
      Object opts = arg(a, 1);
      JsObject options = opts == UNDEFINED ? null : r.requireObject(opts);
      Object m = options == null ? UNDEFINED : r.read(options, "mode");
      if (m == UNDEFINED) m = "shortest";
      if (!(m instanceof String s) || !Set.of("shortest", "strict", "longest").contains(s))
        throw invalid();
      mode = s;
      Object pad =
          mode.equals("longest") && options != null ? r.read(options, "padding") : UNDEFINED;
      if (pad != UNDEFINED) r.requireObject(pad);
      keys = keyed ? new ArrayList<>() : null;
      RuntimeRealm.Cursor source = keyed ? null : r.new Cursor(collection, false);
      try {
        if (keyed) {
          for (Object key : JsProxy.keys(collection)) {
            if (!collection.enumerable(key)) continue;
            Object value = r.read(collection, key);
            if (value == UNDEFINED) continue;
            keys.add(key);
            inputs.add(IteratorBuiltins.cursor(r, r.requireObject(value)));
          }
        } else {
          while (true) {
            Object item = source.step(false);
            if (source.done) break;
            inputs.add(IteratorBuiltins.cursor(r, r.requireObject(item)));
          }
        }
        padding = new Object[inputs.size()];
        Arrays.fill(padding, UNDEFINED);
        if (pad != UNDEFINED) {
          if (keyed) {
            for (int i = 0; i < keys.size(); i++) padding[i] = r.read((JsObject) pad, keys.get(i));
          } else {
            RuntimeRealm.Cursor it = r.new Cursor(pad, false);
            for (int i = 0; i < padding.length && !it.done; i++) padding[i] = it.step(false);
            it.close();
          }
        }
      } catch (GuestException e) {
        close(e);
        if (source != null && !source.stepping) closeAfter(source, e);
        throw e;
      }
    }

    void close(GuestException failure) {
      if (failure != null && failure.kind() == JsException.Kind.CANCELLED) throw failure;
      GuestException pending = failure;
      for (RuntimeRealm.Cursor it : inputs.reversed()) {
        if (it.stepping) continue;
        try {
          it.close();
        } catch (GuestException e) {
          if (e.kind() == JsException.Kind.CANCELLED) throw e;
          if (pending == null) pending = e;
        }
      }
      if (failure == null && pending != null) throw pending;
    }

    JsObject step(RuntimeRealm r) {
      boolean any = false;
      JsObject row = keys == null ? r.array(inputs.size()) : new JsObject(r, null);
      for (int i = 0; i < inputs.size(); i++) {
        RuntimeRealm.Cursor it = inputs.get(i);
        Object value = it.step(false);
        if (it.done) {
          if (mode.equals("shortest")) {
            close(null);
            return null;
          }
          if (mode.equals("strict")) {
            if (i != 0) throw invalid();
            for (int j = 1; j < inputs.size(); j++) {
              RuntimeRealm.Cursor remaining = inputs.get(j);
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

  JsObject next(boolean stop) {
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
        JsObject row = stop ? null : zip.step(owner);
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
            inner = IteratorBuiltins.cursor(owner, owner.requireObject(value));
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
    } catch (GuestException e) {
      closed = true;
      if (arg instanceof Zip zip) zip.close(e);
      else if (!outer.stepping) closeAfter(outer, e);
      throw e;
    } finally {
      busy = false;
    }
  }
}
