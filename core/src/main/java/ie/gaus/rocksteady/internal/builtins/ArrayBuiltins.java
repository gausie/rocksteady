package ie.gaus.rocksteady.internal.builtins;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.runtime.RuntimeRealm.iteratorKey;
import static ie.gaus.rocksteady.internal.runtime.RuntimeRealm.speciesKey;
import static ie.gaus.rocksteady.internal.runtime.RuntimeRealm.unscopablesKey;
import static ie.gaus.rocksteady.internal.runtime.Values.EMPTY;
import static ie.gaus.rocksteady.internal.runtime.Values.NO_ARGUMENTS;
import static ie.gaus.rocksteady.internal.runtime.Values.arg;
import static ie.gaus.rocksteady.internal.runtime.Values.integer;
import static ie.gaus.rocksteady.internal.runtime.Values.number;
import static ie.gaus.rocksteady.internal.runtime.Values.relative;
import static ie.gaus.rocksteady.internal.runtime.Values.string;
import static ie.gaus.rocksteady.internal.runtime.Values.truth;
import static ie.gaus.rocksteady.internal.runtime.Values.typeOf;

import ie.gaus.rocksteady.JsException;
import ie.gaus.rocksteady.internal.binary.BinaryData;
import ie.gaus.rocksteady.internal.objects.ArrayMap;
import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.objects.PropertyAccessor;
import ie.gaus.rocksteady.internal.objects.PropertyAttributes;
import ie.gaus.rocksteady.internal.objects.Symbol;
import ie.gaus.rocksteady.internal.runtime.Frame;
import ie.gaus.rocksteady.internal.runtime.Functions.Builtin;
import ie.gaus.rocksteady.internal.runtime.GuestException;
import ie.gaus.rocksteady.internal.runtime.HostFunction;
import ie.gaus.rocksteady.internal.runtime.OptionalLibraries;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm.Cursor;
import ie.gaus.rocksteady.internal.runtime.Values;
import java.math.BigInteger;
import java.util.*;

public final class ArrayBuiltins {
  static Object arrayFrom(RuntimeRealm realm, Object self, Object[] args) {
    Object input = arg(args, 0), map = arg(args, 1);
    if (map != UNDEFINED && !typeOf(map).equals("function"))
      throw new GuestException("TypeError", "Invalid mapping callback");
    JsObject ctor =
        self instanceof JsObject c && realm.constructor(c) && c != realm.arrayConstructor
            ? c
            : null;
    JsObject src = realm.box(input);
    Object method = realm.read(src, iteratorKey, input);
    boolean iterable = method != UNDEFINED && method != null;
    if (iterable && !typeOf(method).equals("function") && !Values.htmlDda(method))
      throw new GuestException("TypeError", "Invalid iterator method");
    long length = iterable ? 0 : realm.lengthOf(src);
    if (ctor == null && length > 4294967295L)
      throw new GuestException("RangeError", "Array length");
    JsObject out =
        ctor == null
            ? realm.array(length)
            : realm.requireObject(
                realm.constructReflect(
                    ctor, iterable ? new Object[0] : new Object[] {(double) length}, ctor));
    Cursor cursor =
        iterable
            ? realm.new Cursor(realm.requireObject(realm.invokeCallback(method, input)))
            : null;
    long i = 0;
    try {
      while (iterable || i < length) {
        realm.tick();
        String key = Values.integerString(i);
        Object v = iterable ? cursor.step(false) : realm.read(src, key);
        if (iterable && cursor.done) break;
        if (map != UNDEFINED) v = realm.invokeCallback(map, arg(args, 2), v, Values.boxedNumber(i));
        realm.createIndex(out, i, v);
        i++;
      }
    } catch (GuestException e) {
      if (iterable && !cursor.stepping && e.kind() != JsException.Kind.CANCELLED) {
        try {
          cursor.close();
        } catch (GuestException close) {
          if (close.kind() == JsException.Kind.CANCELLED) throw close;
        }
      }
      throw e;
    }
    ObjectBuiltins.assign(realm, out, "length", Values.boxedNumber(i));
    return out;
  }

  public static Object arrayExtra(
      RuntimeRealm realm, JsObject source, String name, Object[] args, long length) {
    Object first = arg(args, 0), second = arg(args, 1);
    switch (name) {
      case "concat" -> {
        JsObject out = realm.speciesArray(source, 0);
        long n = 0;
        for (int a = -1; a < args.length; a++) {
          Object v = a < 0 ? source : args[a];
          Object spread = v instanceof JsObject part ? realm.read(part, spreadKey) : UNDEFINED;
          if (v instanceof JsObject part
              && (spread == UNDEFINED ? JsProxy.isArray(part) : truth(spread))) {
            long count = realm.lengthOf(part);
            if (n + count > 9007199254740991L)
              throw new GuestException("TypeError", "Too many items");
            for (long k = 0; k < count; k++, n++) {
              realm.tick();
              String key = Values.integerString(k);
              if (part.has(key)) realm.createIndex(out, n, realm.read(part, key));
            }
          } else realm.createIndex(out, n++, v);
        }
        ObjectBuiltins.assign(realm, out, "length", (double) n);
        return out;
      }
      case "fill" -> {
        long start = relative(second, length),
            end = arg(args, 2) == UNDEFINED ? length : relative(args[2], length);
        for (long i = start; i < end; i++) {
          realm.tick();
          ObjectBuiltins.assign(realm, source, Values.integerString(i), first);
        }
        return source;
      }
      case "copyWithin" -> {
        long target = relative(first, length),
            start = relative(second, length),
            end = arg(args, 2) == UNDEFINED ? length : relative(args[2], length);
        long count = Math.min(end - start, length - target);
        for (long k = 0; k < count; k++) {
          long offset = target > start ? count - 1 - k : k;
          realm.copyIndex(source, start + offset, source, target + offset, true);
        }
        return source;
      }
      case "reverse" -> {
        for (long i = 0; i < length / 2; i++) {
          realm.tick();
          long j = length - 1 - i;
          String a = Values.integerString(i), b = Values.integerString(j);
          boolean hasA = source.has(a);
          Object left = hasA ? realm.read(source, a) : UNDEFINED;
          boolean hasB = source.has(b);
          Object right = hasB ? realm.read(source, b) : UNDEFINED;
          if (hasB) ObjectBuiltins.assign(realm, source, a, right);
          else if (hasA) realm.removeIndex(source, i);
          if (hasA) ObjectBuiltins.assign(realm, source, b, left);
          else if (hasB) realm.removeIndex(source, j);
        }
        return source;
      }
      case "with", "toReversed" -> {
        if (length > 4294967295L) throw new GuestException("RangeError", "Array length");
        long change = (long) number(first);
        if (change < 0) change += length;
        boolean reverse = name.equals("toReversed");
        if (!reverse && (change < 0 || change >= length))
          throw new GuestException("RangeError", "Invalid index");
        JsObject out = realm.array(length);
        for (long i = 0; i < length; i++) {
          realm.tick();
          out.write(
              Values.integerString(i),
              !reverse && i == change
                  ? second
                  : realm.read(source, Values.integerString(reverse ? length - 1 - i : i)));
        }
        return out;
      }
      case "sort", "toSorted" -> {
        if (first != UNDEFINED
            && first != BinaryData.NUMERIC_SORT
            && !typeOf(first).equals("function"))
          throw new GuestException("TypeError", "Invalid comparator");
        boolean copy = name.equals("toSorted");
        if (!copy && length < 2) return source;
        JsObject out = copy ? realm.array(length) : source;
        List<Object> values = new ArrayList<>();
        for (long k = 0; k < length; k++) {
          realm.tick();
          Object own = RuntimeRealm.ownElement(source, k);
          if (own != null) {
            values.add(own);
            continue;
          }
          String key = Values.integerString(k);
          if (copy || source.has(key)) values.add(realm.read(source, key));
        }
        int subtract = realm.subtractingComparator(first);
        Callback comparator = new Callback(realm, first, UNDEFINED);
        // Until then the comparator runs in one activation reused for every comparison.
        Frame[] prepared = new Frame[1];
        int[] calls = new int[1];
        try {
          values.sort(
              (x, y) -> {
                realm.tick();
                if (x == UNDEFINED) return y == UNDEFINED ? 0 : 1;
                if (y == UNDEFINED) return -1;
                if (first == BinaryData.NUMERIC_SORT)
                  return x instanceof BigInteger big
                      ? big.compareTo((BigInteger) y)
                      : Double.compare((Double) x, (Double) y);
                if (first == UNDEFINED) return string(x).compareTo(string(y));
                if (subtract != 0
                    && x instanceof Double a
                    && y instanceof Double b
                    && realm.chargeComparator(first)) return (int) Math.signum(subtract * (a - b));
                int sign = comparator.compare(x, y);
                if (sign != Callback.DECLINED) return sign;
                if (prepared[0] == null && ++calls[0] == 2)
                  prepared[0] = realm.arrayCallback(first, UNDEFINED);
                Object order =
                    prepared[0] == null
                        ? realm.callback(first, x, y)
                        : realm.visitPair(prepared[0], x, y);
                return (int) Math.signum(number(order));
              });
        } catch (IllegalArgumentException invalid) {
          throw new GuestException("TypeError", "Inconsistent comparator");
        }
        int i = 0;
        for (Object v : values) {
          // Overwriting a plain element of an ordinary array is an ordinary assignment.
          if (realm.plainArray(out) instanceof ArrayMap elements
              && RuntimeRealm.ownElement(out, i) != null) elements.set(i++, v);
          else ObjectBuiltins.assign(realm, out, Values.integerString(i++), v);
        }
        while (i < length) realm.removeIndex(out, i++);
        return out;
      }
      case "flat", "flatMap" -> {
        if (name.equals("flatMap") && !typeOf(first).equals("function"))
          throw new GuestException("TypeError", "Expected callback");
        JsObject out = realm.speciesArray(source, 0);
        flatten(
            realm,
            source,
            length,
            out,
            name.equals("flatMap") ? 1 : first == UNDEFINED ? 1 : integer(first),
            name.equals("flatMap") ? first : UNDEFINED,
            second,
            0,
            0);
        return out;
      }
      default -> {
        boolean shift = name.equals("shift"),
            unshift = name.equals("unshift"),
            copy = name.equals("toSpliced");
        long start = shift || unshift ? 0 : relative(first, length);
        long removed =
            shift
                ? Math.min(length, 1)
                : unshift || args.length == 0
                    ? 0
                    : args.length == 1
                        ? length - start
                        : Math.clamp((long) number(second), 0, length - start);
        int offset = unshift ? 0 : shift ? args.length : Math.min(2, args.length);
        int added = args.length - offset;
        long newSize = length + added - removed;
        if (newSize > 9007199254740991L) throw new GuestException("TypeError", "Invalid length");
        if (copy && newSize > 4294967295L) throw new GuestException("RangeError", "Array length");
        JsObject out =
            copy
                ? realm.array(newSize)
                : shift || unshift ? realm.array(removed) : realm.speciesArray(source, removed);
        if (copy) {
          for (long i = 0; i < start; i++) realm.copyIndex(source, i, out, i, false);
          for (long i = start + removed; i < length; i++)
            realm.copyIndex(source, i, out, i - removed + added, false);
        } else {
          for (long i = 0; i < removed; i++) {
            realm.tick();
            String key = Values.integerString(start + i);
            if (shift || source.has(key)) realm.createIndex(out, i, realm.read(source, key));
          }
          ObjectBuiltins.assign(realm, out, "length", (double) removed);
          if (added < removed) {
            for (long k = start + removed; k < length; k++)
              realm.copyIndex(source, k, source, k - removed + added, true);
            for (long k = length; k > newSize; ) realm.removeIndex(source, --k);
          } else if (added > removed)
            for (long k = length; k > start + removed; ) {
              k--;
              realm.copyIndex(source, k, source, k - removed + added, true);
            }
        }
        for (int i = 0; i < added; i++)
          if (copy) realm.createIndex(out, start + i, args[offset + i]);
          else
            ObjectBuiltins.assign(realm, source, Values.integerString(start + i), args[offset + i]);
        if (copy) return out;
        ObjectBuiltins.assign(realm, source, "length", (double) newSize);
        if (shift) return out.get("0");
        if (unshift) return (double) newSize;
        return out;
      }
    }
  }

  static long flatten(
      RuntimeRealm realm,
      JsObject src,
      long length,
      JsObject out,
      int depth,
      Object mapper,
      Object receiver,
      int nesting,
      long index) {
    if (nesting > 128) throw new GuestException("RangeError", "Flatten depth");
    for (long i = 0; i < length; i++) {
      realm.tick();
      String key = Values.integerString(i);
      if (!src.has(key)) continue;
      Object item = realm.read(src, key);
      if (mapper != UNDEFINED)
        item = realm.invokeCallback(mapper, receiver, item, Values.boxedNumber(i), src);
      if (depth > 0 && item instanceof JsObject o && JsProxy.isArray(o))
        index =
            flatten(
                realm,
                o,
                realm.lengthOf(o),
                out,
                depth - 1,
                UNDEFINED,
                UNDEFINED,
                nesting + 1,
                index);
      else realm.createIndex(out, index++, item);
    }
    return index;
  }

  public static int arrayArity(String name) {
    return switch (name) {
      case "flat", "values", "keys", "entries", "pop", "reverse", "toReversed", "shift" -> 0;
      case "slice", "copyWithin", "with", "splice", "toSpliced" -> 2;
      default -> 1;
    };
  }

  static final Symbol spreadKey = new Symbol("Symbol.isConcatSpreadable");

  public static void arrays(RuntimeRealm realm) {
    if (realm.arrayConstructor != null) return;
    realm.arrayPrototype.array = true;
    realm.arrayPrototype.properties.put("length", 0d);
    JsObject unscopables = new JsObject(realm, null);
    for (String key :
        "at copyWithin entries fill find findIndex findLast findLastIndex flat flatMap includes keys toReversed toSorted toSpliced values"
            .split(" ")) unscopables.write(key, true);
    realm.arrayPrototype.properties.put(unscopablesKey, unscopables);
    realm.arrayPrototype.setAttributes(unscopablesKey, PropertyAttributes.INFO);
    realm.arrayConstructor =
        new Builtin(
            realm,
            "Array",
            1,
            (receiver, args) -> {
              if (args.length != 1 || !(args[0] instanceof Double)) return realm.elements(args);
              JsObject result = realm.array(0);
              result.write("length", args[0]);
              return result;
            });
    realm.install("Array", realm.arrayConstructor);
    realm.arrayConstructor.properties.put(
        speciesKey,
        new PropertyAccessor(
            new Builtin(realm, "get [Symbol.species]", 0, (self, a) -> self), null));
    realm.arrayConstructor.setAttributes(speciesKey, PropertyAttributes.INFO);
    realm.arrayConstructor.properties.put("prototype", realm.arrayPrototype);
    realm.arrayPrototype.properties.put("constructor", realm.arrayConstructor);
    realm.arrayPrototype.setAttributes("constructor", PropertyAttributes.METHOD);
    realm.method(
        realm.arrayConstructor, "isArray", 1, (self, args) -> JsProxy.isArray(arg(args, 0)));
    realm.method(realm.arrayConstructor, "of", 0, realm::arrayOf);
    realm.method(realm.arrayConstructor, "from", 1, (self, args) -> arrayFrom(realm, self, args));
    realm.method(
        realm.arrayConstructor,
        "fromAsync",
        1,
        (s, a) -> new ArrayFromAsync(realm, a).start(s, arg(a, 0)));
    for (String kind : List.of("keys", "values", "entries"))
      realm.method(realm.arrayPrototype, kind, 0, (self, args) -> realm.arrayIterator(self, kind));
    realm.arrayValues = (Builtin) realm.arrayPrototype.get("values");
    realm.arrayPrototype.properties.put(iteratorKey, realm.arrayValues);
    realm.arrayPrototype.setAttributes(iteratorKey, PropertyAttributes.METHOD);
    realm.method(
        realm.arrayPrototype,
        "toString",
        0,
        (self, args) -> {
          JsObject o = realm.box(self);
          Object join = realm.read(o, "join");
          return typeOf(join).equals("function")
              ? realm.invokeCallback(join, o)
              : ObjectBuiltins.objectString(realm, o);
        });
    realm.method(
        realm.arrayPrototype,
        "toLocaleString",
        0,
        (s, a) -> {
          JsObject o = realm.box(s);
          return localeJoin(realm, o, realm.lengthOf(o), a);
        });
    realm.arrayToString = (Builtin) realm.arrayPrototype.get("toString");
    for (String name :
        List.of(
            "concat",
            "fill",
            "copyWithin",
            "reverse",
            "toReversed",
            "with",
            "shift",
            "unshift",
            "splice",
            "toSpliced",
            "sort",
            "toSorted",
            "flat",
            "flatMap")) {
      int arity = arrayArity(name);
      realm.method(
          realm.arrayPrototype,
          name,
          arity,
          (self, args) -> {
            JsObject o = realm.box(self);
            if ((name.equals("sort") || name.equals("toSorted"))
                && arg(args, 0) != UNDEFINED
                && !typeOf(args[0]).equals("function"))
              throw new GuestException("TypeError", "Invalid comparator");
            return arrayExtra(realm, o, name, args, name.equals("concat") ? 0 : realm.lengthOf(o));
          });
    }

    for (String name :
        List.of(
            "map",
            "filter",
            "forEach",
            "every",
            "some",
            "find",
            "findIndex",
            "includes",
            "indexOf",
            "at",
            "push",
            "pop",
            "join",
            "slice",
            "findLast",
            "findLastIndex",
            "lastIndexOf",
            "reduceRight",
            "reduce")) {
      int arity = arrayArity(name);
      realm.method(
          realm.arrayPrototype,
          name,
          arity,
          (self, args) -> {
            JsObject o = realm.box(self);
            return arrayMethod(realm, o, name, args);
          });
    }
  }

  public static Object localeJoin(RuntimeRealm realm, JsObject source, long length, Object[] args) {
    StringBuilder out = new StringBuilder();
    for (long i = 0; i < length; i++) {
      realm.tick();
      if (i > 0) out.append(',');
      Object value = realm.read(source, Values.integerString(i));
      if (value == UNDEFINED || value == null) continue;
      Object fn = realm.read(realm.box(value), "toLocaleString", value);
      // Only ECMA-402 forwards locales and options. Host callbacks own their varargs.
      Object[] params;
      if (OptionalLibraries.INTL != null) params = new Object[] {arg(args, 0), arg(args, 1)};
      else if (fn instanceof HostFunction) params = new Object[0];
      else params = NO_ARGUMENTS;
      out.append(string(realm.invokeCallback(fn, value, params)));
      if (out.length() > 16777216) throw new GuestException("RangeError", "String length limit");
    }
    return out.toString();
  }

  public static Object arrayMethod(
      RuntimeRealm realm, JsObject source, String name, Object[] args) {
    return arrayMethod(realm, source, name, args, realm.lengthOf(source), false);
  }

  public static Object arrayMethod(
      RuntimeRealm realm, JsObject source, String name, Object[] args, long length, boolean typed) {
    boolean backward =
        switch (name) {
          case "lastIndexOf", "reduceRight", "findLast", "findLastIndex" -> true;
          default -> false;
        };
    name =
        switch (name) {
          case "lastIndexOf" -> "indexOf";
          case "reduceRight" -> "reduce";
          case "findLast" -> "find";
          case "findLastIndex" -> "findIndex";
          default -> name;
        };
    Object first = arg(args, 0), second = arg(args, 1);
    if (name.equals("push")) {
      // Appending to an array without holes cannot reach a setter or a read-only property.
      if (realm.plainArray(source) instanceof ArrayMap elements
          && elements.packed()
          && length == elements.count()) {
        for (Object value : args) elements.append(value);
        return Values.boxedNumber(elements.count());
      }
      if (length + args.length > 9007199254740991L)
        throw new GuestException("TypeError", "Array length");
      for (Object value : args)
        ObjectBuiltins.assign(realm, source, Values.integerString(length++), value);
      ObjectBuiltins.assign(realm, source, "length", (double) length);
      return (double) length;
    }
    if (name.equals("pop")) {
      // A read-only length still lets pop read and delete the last element before it throws.
      if (length == 0) {
        ObjectBuiltins.assign(realm, source, "length", 0d);
        return UNDEFINED;
      }
      String key = Values.integerString(--length);
      Object last = realm.read(source, key);
      realm.removeIndex(source, length);
      ObjectBuiltins.assign(realm, source, "length", (double) length);
      return last;
    }
    if (name.equals("at")) {
      long i = integer(first);
      if (i < 0) i += length;
      return i < 0 || i >= length ? UNDEFINED : realm.read(source, Values.integerString(i));
    }
    boolean slice = name.equals("slice"),
        search = name.equals("includes") || name.equals("indexOf");
    if (search && length == 0) {
      if (name.equals("includes")) return false;
      return -1d;
    }
    if (!slice && !search && !name.equals("join") && !typeOf(first).equals("function"))
      throw new GuestException("TypeError", "Expected callback");
    long from = slice ? relative(first, length) : 0;
    if (search) {
      long index = (long) number(second);
      if (backward) {
        long last =
            args.length <= 1
                ? length - 1
                : index < 0 ? length + index : Math.min(length - 1, index);
        if (last < 0) return -1d;
        from = length - 1 - last;
      } else from = index < 0 ? Math.max(0, length + index) : index;
    }

    long end = slice && second != UNDEFINED ? relative(second, length) : length;
    JsObject output =
        switch (name) {
          case "slice" -> realm.speciesArray(source, Math.max(0, end - from));
          case "map" -> realm.speciesArray(source, length);
          case "filter" -> realm.speciesArray(source, 0);
          default -> null;
        };
    StringBuilder joined = name.equals("join") ? new StringBuilder() : null;
    String separator = joined == null || first == UNDEFINED ? "," : string(first);
    Object acc = args.length > 1 ? second : EMPTY;
    boolean visitHoles =
        switch (name) {
          case "includes", "find", "findIndex", "join" -> true;
          default -> false;
        };
    Callback call = new Callback(realm, first, name.equals("reduce") ? UNDEFINED : second);
    Frame callback = null;
    int calls = 0;
    int kept = 0;
    for (long cursor = from; cursor < end; cursor++) {
      long i = backward ? length - 1 - cursor : cursor;
      realm.tick();
      Object value = RuntimeRealm.ownElement(source, i);
      if (value == null) {
        String key = Values.integerString(i);
        if ((!visitHoles && !typed || name.equals("indexOf")) && !source.has(key)) continue;
        value = realm.read(source, key);
      }
      switch (name) {
        case "slice" -> realm.createIndex(output, i - from, value);
        case "indexOf" -> {
          if (Values.strictEqual(value, first)) return Values.boxedNumber(i);
        }
        case "includes" -> {
          if (Values.strictEqual(value, first)
              || Objects.equals(Double.NaN, value) && Objects.equals(Double.NaN, first))
            return true;
        }
        case "join" -> {
          if (i != 0) joined.append(separator);
          if (value != null && value != UNDEFINED) joined.append(string(value));
          if (joined.length() > 16_777_216)
            throw new GuestException("RangeError", "String length limit");
        }
        case "reduce" -> {
          if (acc == EMPTY) acc = value;
          else {
            Object next = call.reduce(acc, value, i, source);
            if (next != EMPTY) acc = next;
            else {
              if (callback == null && ++calls == 2)
                callback = realm.arrayCallback(first, UNDEFINED);
              acc =
                  callback == null
                      ? realm.callback(first, acc, value, Values.boxedNumber(i), source)
                      : realm.visitArray(callback, acc, value, i, source);
            }
          }
        }
        default -> {
          Object answer = value instanceof String text ? realm.tryStringTest(first, text) : EMPTY;
          if (answer == EMPTY) {
            answer = call.visit(value, i, source);
            if (answer == EMPTY) {
              // Many predicates stop at the first element. Prepare a frame on the second visit.
              if (callback == null && ++calls == 2) callback = realm.arrayCallback(first, second);
              answer =
                  callback == null
                      ? realm.invokeCallback(first, second, value, Values.boxedNumber(i), source)
                      : realm.visitArray(callback, EMPTY, value, i, source);
            }
            if (value instanceof String && answer instanceof Boolean)
              realm.observeStringTest(first);
          }
          switch (name) {
            case "map" -> realm.createIndex(output, i, answer);
            case "filter" -> {
              if (truth(answer)) realm.createIndex(output, kept++, value);
            }
            case "every" -> {
              if (!truth(answer)) return false;
            }
            case "some" -> {
              if (truth(answer)) return true;
            }
            case "find" -> {
              if (truth(answer)) return value;
            }
            case "findIndex" -> {
              if (truth(answer)) return Values.boxedNumber(i);
            }
          }
        }
      }
    }
    return switch (name) {
      case "join" -> joined.toString();
      case "slice" -> {
        ObjectBuiltins.assign(realm, output, "length", (double) Math.max(0, end - from));
        yield output;
      }
      case "map", "filter" -> output;
      case "includes", "some" -> false;
      case "every" -> true;
      case "indexOf", "findIndex" -> -1d;
      case "reduce" -> {
        if (acc == EMPTY) throw new GuestException("TypeError", "Empty reduction");
        yield acc;
      }
      default -> UNDEFINED;
    };
  }
}
