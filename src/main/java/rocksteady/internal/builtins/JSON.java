package rocksteady.internal.builtins;

import static rocksteady.Engine.UNDEFINED;
import static rocksteady.Engine.display;
import static rocksteady.internal.runtime.Values.arg;
import static rocksteady.internal.runtime.Values.number;
import static rocksteady.internal.runtime.Values.string;
import static rocksteady.internal.runtime.Values.typeOf;

import java.math.BigInteger;
import java.util.*;
import java.util.regex.*;
import rocksteady.internal.objects.JsObject;
import rocksteady.internal.objects.PropertyAttributes;
import rocksteady.internal.objects.Symbol;
import rocksteady.internal.runtime.GuestException;
import rocksteady.internal.runtime.RuntimeRealm;

public final class JSON {
  private static GuestException syntax() {
    return new GuestException("SyntaxError", "Invalid JSON");
  }

  private static GuestException limit() {
    return new GuestException("RangeError", "JSON size or depth limit");
  }

  private static final Pattern NUMBER =
      Pattern.compile("-?(?:0|[1-9][0-9]*+)(?:[.][0-9]++)?(?:[Ee][+-]?[0-9]++)?");
  private final RuntimeRealm r;
  private final String text;
  private int pos;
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
    this.r = r;
    this.text = text;
  }

  private void ws() {
    while (pos < text.length() && " \r\n\t".indexOf(text.charAt(pos)) >= 0) pos++;
  }

  private boolean take(char c) {
    if (pos >= text.length() || text.charAt(pos) != c) return false;
    pos++;
    return true;
  }

  private String quoted() {
    if (!take('"')) throw syntax();
    StringBuilder b = new StringBuilder();
    while (pos < text.length()) {
      char c = text.charAt(pos++);
      if (c == '"') return b.toString();
      if (c < 32) throw syntax();
      if (c != 92) b.append(c);
      else {
        if (pos == text.length()) throw syntax();
        char escape = text.charAt(pos++);
        switch (escape) {
          case '"', 92, '/' -> b.append(escape);
          case 'b' -> b.append((char) 8);
          case 't' -> b.append((char) 9);
          case 'r' -> b.append((char) 13);
          case 'n' -> b.append((char) 10);
          case 'f' -> b.append((char) 12);
          case 'u' -> {
            int v = 0;
            for (int i = 0; i < 4; i++) {
              if (pos == text.length() || !HexFormat.isHexDigit(text.charAt(pos))) throw syntax();
              v = v * 16 + Character.digit(text.charAt(pos++), 16);
            }
            b.append((char) v);
          }
          default -> throw syntax();
        }
      }
    }
    throw syntax();
  }

  private Object parseValue(int depth, JsObject holder, String key, boolean save) {
    r.tick();
    if (depth > 256) throw limit();
    ws();
    if (pos == text.length()) throw syntax();
    int start = pos;
    Object result;
    char ch = text.charAt(pos);
    if (ch == '{' || ch == '[') {
      pos++;
      boolean array = ch == '[';
      char close = array ? ']' : '}';
      JsObject obj = array ? r.array(0) : new JsObject(r, r.objectPrototype);
      ws();
      int index = 0;
      if (!take(close)) {
        do {
          ws();
          String k = array ? Integer.toString(index++) : quoted();
          if (!array) {
            ws();
            if (!take(':')) throw syntax();
          }
          obj.write(k, parseValue(depth + 1, obj, k, save));
          ws();
          if (take(close)) break;
          if (!take(',')) throw syntax();
        } while (true);
      }
      result = obj;
    } else if (ch == '"') result = quoted();
    else if (text.startsWith("true", pos)) {
      pos += 4;
      result = true;
    } else if (text.startsWith("false", pos)) {
      pos += 5;
      result = false;
    } else if (text.startsWith("null", pos)) {
      pos += 4;
      result = null;
    } else {
      Matcher m = NUMBER.matcher(text).region(pos, text.length());
      if (!m.lookingAt()) throw syntax();
      pos = m.end();
      result = Double.parseDouble(m.group());
    }
    if (save)
      sources
          .computeIfAbsent(holder, k -> new HashMap<>())
          .put(
              key,
              new Source(result, result instanceof JsObject ? null : text.substring(start, pos)));
    return result;
  }

  private Object revive(JsObject holder, String key, Object fn, int depth) {
    r.tick();
    if (depth > 256) throw limit();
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
    } else if (src != null && Objects.equals(src.value, v)) ctx.write("source", src.text);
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
    StringBuilder out = new StringBuilder("\"");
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
    return out.append('"').toString();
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
        Object key = r.read(a, Integer.toString(i));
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
    String result = encode(root, "", 0);
    return result == null ? UNDEFINED : result;
  }

  private String encode(JsObject parent, String key, int depth) {
    r.tick();
    if (depth > 256) throw limit();
    Object v = r.read(parent, key);
    if (v instanceof JsObject || v instanceof BigInteger) {
      Object fn =
          v instanceof BigInteger
              ? JsProxy.read(r, r.box(v), "toJSON", v)
              : r.read((JsObject) v, "toJSON");
      if (typeOf(fn).equals("function")) v = r.invokeCallback(fn, v, key);
    }
    if (replacer != null) v = r.invokeCallback(replacer, parent, key, v);
    v = unbox(v);
    if (v == null) return "null";
    if (v instanceof String s) return quote(s);
    if (v instanceof Boolean) return v.toString();
    if (v instanceof Double n) return Double.isFinite(n) ? display(n) : "null";
    if (v instanceof BigInteger)
      throw new GuestException("TypeError", "BigInt is not a JSON value");
    if (v instanceof Raw raw) return (String) raw.get("rawJSON");
    if (!(v instanceof JsObject o) || typeOf(v).equals("function")) return null;
    if (!stack.add(o)) throw new GuestException("TypeError", "Cyclic JSON");
    boolean array = JsProxy.isArray(o);
    List<String> keys =
        array
            ? List.of()
            : list != null ? list : o.ownNames().stream().filter(o::enumerable).toList();
    long count = array ? r.lengthOf(o) : keys.size();
    StringBuilder out = new StringBuilder(array ? "[" : "{");
    boolean first = true;
    for (int i = 0; i < count; i++) {
      String k = array ? Integer.toString(i) : keys.get(i);
      String part = encode(o, k, depth + 1);
      if (part == null && !array) continue;
      if (!first) out.append(',');
      first = false;
      if (!gap.isEmpty()) out.append((char) 10).append(gap.repeat(depth + 1));
      if (!array) out.append(quote(k)).append(gap.isEmpty() ? ":" : ": ");
      out.append(part);
      if (out.length() > 16777216) throw limit();
    }
    stack.remove(o);
    if (!first && !gap.isEmpty()) out.append((char) 10).append(gap.repeat(depth));
    return out.append(array ? ']' : '}').toString();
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
