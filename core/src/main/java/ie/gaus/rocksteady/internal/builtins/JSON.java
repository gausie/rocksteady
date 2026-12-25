package ie.gaus.rocksteady.internal.builtins;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.Engine.display;
import static ie.gaus.rocksteady.internal.runtime.Values.arg;
import static ie.gaus.rocksteady.internal.runtime.Values.number;
import static ie.gaus.rocksteady.internal.runtime.Values.string;
import static ie.gaus.rocksteady.internal.runtime.Values.typeOf;

import ie.gaus.rocksteady.internal.objects.ArrayMap;
import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.objects.PropertyAttributes;
import ie.gaus.rocksteady.internal.objects.PropertyCache;
import ie.gaus.rocksteady.internal.objects.ShapedMap;
import ie.gaus.rocksteady.internal.objects.Symbol;
import ie.gaus.rocksteady.internal.runtime.GuestException;
import ie.gaus.rocksteady.internal.runtime.Limits;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import ie.gaus.rocksteady.internal.runtime.Values;
import java.math.BigInteger;
import java.util.*;

public final class JSON extends JsonReader<JsObject> {
  private final RuntimeRealm r;
  private final Map<JsObject, Map<String, Source>> sources = new IdentityHashMap<>();

  private record Source(Object value, String text) {}

  private static final class Raw extends JsObject {
    Raw(RuntimeRealm r, String text) {
      super(r, null);
      write("rawJSON", text);
      setAttributes("rawJSON", new PropertyAttributes(false, true, false));
      extensible = false;
    }
  }

  private JSON(RuntimeRealm r, String text) {
    super(text);
    this.r = r;
  }

  @Override
  void step() {
    r.tick();
  }

  @Override
  JsObject container(boolean array) {
    return array ? r.array(0) : new PropertyCache.Literal(r);
  }

  @Override
  void put(JsObject parent, String key, Object value) {
    if (!(parent.properties instanceof ArrayMap elements)
        || !elements.appendAt(elements.count(), value)) parent.write(key, value);
  }

  @Override
  void record(JsObject holder, String key, Object result, int start) {
    sources
        .computeIfAbsent(holder, k -> new HashMap<>())
        .put(
            key,
            new Source(result, result instanceof JsObject ? null : text.substring(start, pos)));
  }

  /** Decode bounded host metadata without touching a guest realm, including after a hard abort. */
  public static Object document(String text) {
    var reader =
        new JsonReader<Object>(text) {
          private int remaining = 500_000;

          @Override
          void step() {
            if (--remaining < 0) throw limit();
          }

          @Override
          Object container(boolean array) {
            return array ? new ArrayList<>() : new HashMap<>();
          }

          @Override
          @SuppressWarnings("unchecked")
          void put(Object parent, String key, Object value) {
            if (parent instanceof List<?>) ((List<Object>) parent).add(value);
            else ((Map<String, Object>) parent).put(key, value);
          }
        };
    Object result = reader.parseValue(0, null, null, false);
    reader.ws();
    if (reader.pos != text.length()) throw syntax();
    return result;
  }

  private Object revive(JsObject holder, String key, Object fn, int depth) {
    r.tick();
    if (depth > Limits.JSON_DEPTH) throw limit();
    Object v = r.read(holder, key);
    JsObject ctx = new JsObject(r, r.objectPrototype);
    Source src = sources.getOrDefault(holder, Collections.emptyMap()).get(key);
    if (v instanceof JsObject o) {
      boolean array = JsProxy.isArray(o);
      List<String> keys = array ? List.of() : o.ownNames().stream().filter(o::enumerable).toList();
      long count = array ? r.lengthOf(o) : keys.size();
      for (int i = 0; i < count; i++) {
        String k = array ? Integer.toString(i) : keys.get(i);
        Object value = revive(o, k, fn, depth + 1);
        if (value == UNDEFINED) JsProxy.delete(o, k);
        else if (o.attributes(k).configurable() && (o.extensible || o.owns(k))) {
          o.write(k, value);
          o.setAttributes(k, PropertyAttributes.DEFAULT);
        }
      }
    } else if (src != null && Values.sameValue(src.value, v)) ctx.write("source", src.text);
    return r.invokeCallback(fn, holder, key, v, ctx);
  }

  public static Object module(RuntimeRealm r, String source) {
    return new JSON(r, source).parse(UNDEFINED, false);
  }

  private Object parse(Object fn, boolean raw) {
    JsObject root = new JsObject(r, r.objectPrototype);
    boolean revive = typeOf(fn).equals("function");
    Object value = parseValue(0, root, "", revive);
    if (raw && (value instanceof JsObject || pos != text.length() || text.charAt(0) <= 32))
      throw syntax();
    ws();
    if (pos != text.length()) throw syntax();
    if (raw) return new Raw(r, text);
    if (!revive) return value;
    root.write("", value);
    return revive(root, "", fn, 0);
  }

  private static String quote(String s) {
    return quote(new StringBuilder(s.length() + 2), s).toString();
  }

  private static boolean plain(String s) {
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c < 32 || c == '"' || c == 92 || Character.isSurrogate(c)) return false;
    }
    return true;
  }

  private static StringBuilder quote(StringBuilder out, String s) {
    if (plain(s)) return out.append('"').append(s).append('"');
    out.append('"');
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      switch (c) {
        case '"', 92 -> out.append((char) 92).append(c);
        case 8 -> out.append("\\b");
        case 9 -> out.append("\\t");
        case 10 -> out.append("\\n");
        case 12 -> out.append("\\f");
        case 13 -> out.append("\\r");
        default -> {
          if (Character.isHighSurrogate(c) && Character.isSupplementaryCodePoint(s.codePointAt(i)))
            out.append(c).append(s.charAt(++i));
          else if (c < 32 || Character.isSurrogate(c))
            out.append("\\u").append(HexFormat.of().toHexDigits(c));
          else out.append(c);
        }
      }
    }
    return out.append('"');
  }

  private String gap = "";
  private Object replacer;
  private List<String> list;
  private final Set<JsObject> stack = Collections.newSetFromMap(new IdentityHashMap<>());

  private Object unbox(Object v) {
    if (v instanceof RuntimeRealm.Box box) {
      if (box.value instanceof String) return string(v);
      if (box.value instanceof Double) return number(v);
      if (!(box.value instanceof Symbol)) return box.value;
    }
    return v;
  }

  private Object stringify(Object[] args) {
    Object rep = arg(args, 1);
    if (typeOf(rep).equals("function")) replacer = rep;
    else if (JsProxy.isArray(rep)) {
      JsObject a = (JsObject) rep;
      long count = r.lengthOf(a);
      Set<String> keys = new LinkedHashSet<>();
      for (int i = 0; i < count; i++) {
        r.tick();
        Object key = Values.flat(r.read(a, Integer.toString(i)));
        Object primitive = key instanceof RuntimeRealm.Box box ? box.value : key;
        if (primitive instanceof String || primitive instanceof Double) keys.add(string(key));
      }
      list = new ArrayList<>(keys);
    }
    Object space = unbox(arg(args, 2));
    if (space instanceof Double n) gap = " ".repeat(Math.clamp(n.intValue(), 0, 10));
    if (space instanceof String s) gap = s.substring(0, Math.min(10, s.length()));
    JsObject root = new JsObject(r, r.objectPrototype);
    root.write("", arg(args, 0));
    StringBuilder out = new StringBuilder();
    return encode(out, root, "", null, 0) ? out.toString() : UNDEFINED;
  }

  // Keys in the order stringify visits them, which for a shaped literal with default
  // attributes is its shape, since shapes hold no index keys.
  private static List<String> keys(JsObject o) {
    if (o instanceof PropertyCache.Literal
        && o.flags == null
        && o.properties instanceof ShapedMap map
        && map.shapedKeys() instanceof List<String> keys) return keys;
    return o.ownNames().stream().filter(o::enumerable).toList();
  }

  // Appends the value at key and returns true, or appends nothing and returns false if the
  // value has no JSON form. A value already read can be passed in.
  private boolean encode(StringBuilder out, JsObject parent, String key, Object v, int depth) {
    r.tick();
    if (depth > Limits.JSON_DEPTH) throw limit();
    if (v == null) v = r.read(parent, key);
    if (v instanceof JsObject || v instanceof BigInteger) {
      Object fn =
          v instanceof BigInteger
              ? JsProxy.read(r, r.box(v), "toJSON", v)
              : r.read((JsObject) v, "toJSON");
      if (typeOf(fn).equals("function")) v = r.invokeCallback(fn, v, key);
    }
    if (replacer != null) v = r.invokeCallback(replacer, parent, key, v);
    v = Values.flat(unbox(v));
    if (v == null) {
      out.append("null");
      return true;
    }
    if (v instanceof String s) {
      quote(out, s);
      return true;
    }
    if (v instanceof Boolean) {
      out.append(v);
      return true;
    }
    if (v instanceof Double n) {
      out.append(Double.isFinite(n) ? display(n) : "null");
      return true;
    }
    if (v instanceof BigInteger)
      throw new GuestException("TypeError", "BigInt is not a JSON value");
    if (v instanceof Raw raw) {
      out.append((String) raw.get("rawJSON"));
      return true;
    }
    if (!(v instanceof JsObject o) || typeOf(v).equals("function")) return false;
    if (!stack.add(o)) throw new GuestException("TypeError", "Cyclic JSON");
    boolean array = JsProxy.isArray(o);
    List<String> keys = array ? List.of() : list != null ? list : keys(o);
    long count = array ? r.lengthOf(o) : keys.size();
    out.append(array ? '[' : '{');
    boolean first = true;
    for (int i = 0; i < count; i++) {
      int mark = out.length();
      if (!first) out.append(',');
      if (!gap.isEmpty()) out.append((char) 10).append(gap.repeat(depth + 1));
      String k;
      Object item = null;
      if (array) {
        k = Values.integerString(i);
        item = RuntimeRealm.ownElement(o, i);
      } else {
        k = keys.get(i);
        quote(out, k).append(gap.isEmpty() ? ":" : ": ");
      }
      if (encode(out, o, k, item, depth + 1)) first = false;
      else if (array) {
        out.append("null");
        first = false;
      } else out.setLength(mark);
      if (out.length() > Limits.MAX_STRING) throw limit();
    }
    stack.remove(o);
    if (!first && !gap.isEmpty()) out.append((char) 10).append(gap.repeat(depth));
    out.append(array ? ']' : '}');
    return true;
  }

  // JSON imports use the parser directly. Only global access installs these functions.
  public static void install(RuntimeRealm r) {
    JsObject json = Intrinsics.namespace(r, "JSON");
    r.method(json, "parse", 2, (s, a) -> new JSON(r, string(arg(a, 0))).parse(arg(a, 1), false));
    r.method(json, "rawJSON", 1, (s, a) -> new JSON(r, string(arg(a, 0))).parse(UNDEFINED, true));
    r.method(json, "isRawJSON", 1, (s, a) -> arg(a, 0) instanceof Raw);
    r.method(json, "stringify", 3, (s, a) -> new JSON(r, null).stringify(a));
  }
}
