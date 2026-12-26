package ie.gaus.rocksteady.internal.regexp;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.regexp.RegExp.FLAGS;
import static ie.gaus.rocksteady.internal.regexp.RegExp.NAMES;
import static ie.gaus.rocksteady.internal.regexp.RegExp.construct;
import static ie.gaus.rocksteady.internal.regexp.RegExp.create;
import static ie.gaus.rocksteady.internal.regexp.RegExp.invalid;
import static ie.gaus.rocksteady.internal.regexp.RegExp.isRegExp;
import static ie.gaus.rocksteady.internal.regexp.RegExp.require;
import static ie.gaus.rocksteady.internal.runtime.Values.arg;
import static ie.gaus.rocksteady.internal.runtime.Values.number;
import static ie.gaus.rocksteady.internal.runtime.Values.string;
import static ie.gaus.rocksteady.internal.runtime.Values.truth;
import static ie.gaus.rocksteady.internal.runtime.Values.typeOf;

import ie.gaus.rocksteady.internal.builtins.IntrinsicIterators;
import ie.gaus.rocksteady.internal.builtins.ObjectBuiltins;
import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.objects.PropertyAccessor;
import ie.gaus.rocksteady.internal.objects.PropertyAttributes;
import ie.gaus.rocksteady.internal.objects.Symbol;
import ie.gaus.rocksteady.internal.regexp.RegExp.Legacy;
import ie.gaus.rocksteady.internal.runtime.Functions.Builtin;
import ie.gaus.rocksteady.internal.runtime.Functions.TargetConstructor;
import ie.gaus.rocksteady.internal.runtime.GuestException;
import ie.gaus.rocksteady.internal.runtime.Limits;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import java.util.*;
import java.util.regex.MatchResult;

public final class RegExpBuiltins {
  private static JsObject execute(RuntimeRealm r, JsObject rx, String text) {
    r.tick();
    Object exec = r.read(rx, "exec");
    Object item =
        typeOf(exec).equals("function")
            ? r.invokeCallback(exec, rx, text)
            : require(rx).exec(text, false);
    return item == null ? null : r.requireObject(item);
  }

  private static long advance(String text, long pos, boolean unicode) {
    return pos
        + (unicode && pos < text.length() ? Character.charCount(text.codePointAt((int) pos)) : 1);
  }

  private static Object match(RuntimeRealm r, JsObject rx, String text) {
    RegExp plain = r.regexState.plain(rx);
    String flags = plain != null ? plain.literal.flags() : string(r.read(rx, "flags"));
    if (!flags.contains("g")) return execute(r, rx, text);
    boolean unicode = flags.contains("u") || flags.contains("v");
    ObjectBuiltins.assign(r, rx, "lastIndex", 0d);
    JsObject matches = r.array(0);
    int n = 0;
    if (plain != null) {
      // No user code can run in this loop, so it needs no result objects.
      for (MatchResult m; ; ) {
        r.tick();
        if ((m = plain.next(text, plain.lastIndex())) == null) break;
        plain.chargeResult(m);
        r.createIndex(matches, n++, m.group());
        if (m.end() == m.start()) plain.index(advance(text, plain.lastIndex(), unicode));
      }
      return n == 0 ? null : matches;
    }
    for (JsObject item; (item = execute(r, rx, text)) != null; ) {
      String value = string(r.read(item, "0"));
      r.createIndex(matches, n++, value);
      if (value.isEmpty())
        ObjectBuiltins.assign(
            r, rx, "lastIndex", (double) advance(text, lastIndex(r, rx), unicode));
    }
    return n == 0 ? null : matches;
  }

  private static Object search(RuntimeRealm r, JsObject rx, String text) {
    Object previous = r.read(rx, "lastIndex");
    if (!Double.valueOf(0).equals(previous)) ObjectBuiltins.assign(r, rx, "lastIndex", 0d);
    JsObject match = execute(r, rx, text);
    if (!Objects.equals(previous, r.read(rx, "lastIndex")))
      ObjectBuiltins.assign(r, rx, "lastIndex", previous);
    return match == null ? -1d : r.read(match, "index");
  }

  private static JsObject split(RuntimeRealm r, JsObject rx, String text, Object limit) {
    RegExp plain = r.regexState.plain(rx);
    // A limit that is not a number could run user code between the steps that this skips.
    if (plain != null
        && plain.captures != null
        && (limit == UNDEFINED || limit instanceof Double)
        && r.regexState.plainSpecies()) return split(r, plain, text, limit);
    JsObject ctor = species(r, rx);
    String flags = string(r.read(rx, "flags"));
    boolean unicode = flags.contains("u") || flags.contains("v");
    JsObject matcher = cloneWithFlags(r, rx, ctor, flags.contains("y") ? flags : flags + "y");
    long max =
        limit == UNDEFINED
            ? 4294967295L
            : Integer.toUnsignedLong(RuntimeRealm.int32(number(limit)));
    JsObject out = r.array(0);
    if (max == 0) return out;
    if (text.isEmpty()) {
      if (execute(r, matcher, text) == null) r.createIndex(out, 0, text);
      return out;
    }
    int pos = 0, last = 0;
    long n = 0;
    while (pos < text.length()) {
      ObjectBuiltins.assign(r, matcher, "lastIndex", (double) pos);
      JsObject result = execute(r, matcher, text);
      int end = result == null ? last : (int) Math.min(text.length(), lastIndex(r, matcher));
      if (end == last) {
        pos = (int) advance(text, pos, unicode);
        continue;
      }
      r.createIndex(out, n++, text.substring(last, pos));
      if (n == max) return out;
      last = end;
      long count = r.lengthOf(result);
      for (long i = 1; i < count; i++) {
        r.tick();
        r.createIndex(out, n++, r.read(result, Long.toString(i)));
        if (n == max) return out;
      }
      pos = last;
    }
    r.createIndex(out, n, text.substring(last));
    return out;
  }

  // Split with the matcher of an unmodified RegExp. No user code can see the copy that split
  // makes or its lastIndex, so a search from each position takes the place of a sticky match at
  // each position. The matches are the same.
  private static JsObject split(RuntimeRealm r, RegExp rx, String text, Object limit) {
    boolean unicode = rx.flag('u');
    long max =
        limit == UNDEFINED
            ? 4294967295L
            : Integer.toUnsignedLong(RuntimeRealm.int32(number(limit)));
    JsObject out = r.array(0);
    if (max == 0) return out;
    if (text.isEmpty()) {
      r.tick();
      MatchResult m = rx.find(text, 0, true);
      if (m == null) r.createIndex(out, 0, text);
      else r.regexLegacy.update(text, m, true);
      return out;
    }
    int pos = 0, last = 0;
    long n = 0;
    while (pos < text.length()) {
      r.tick();
      MatchResult m = rx.find(text, pos, false);
      if (m == null || m.start() >= text.length()) break;
      r.regexLegacy.update(text, m, true);
      int end = Math.min(text.length(), m.end());
      if (end == last) {
        pos = (int) advance(text, m.start(), unicode);
        continue;
      }
      r.createIndex(out, n++, text.substring(last, m.start()));
      if (n == max) return out;
      last = end;
      for (int i = 1; i <= m.groupCount(); i++) {
        r.tick();
        r.createIndex(out, n++, rx.capture(m, text, i));
        if (n == max) return out;
      }
      pos = last;
    }
    r.createIndex(out, n, text.substring(last));
    return out;
  }

  private static String replace(RuntimeRealm r, JsObject rx, String text, Object fn) {
    String replacement = typeOf(fn).equals("function") ? null : string(fn);
    RegExp plain = r.regexState.plain(rx);
    String flags = plain != null ? plain.literal.flags() : string(r.read(rx, "flags"));
    boolean global = flags.contains("g"), unicode = flags.contains("u") || flags.contains("v");
    if (global) ObjectBuiltins.assign(r, rx, "lastIndex", 0d);
    // Each item is a result object, or a match of a plain RegExp that needs no result object.
    List<Object> results = new ArrayList<>();
    // Collect before invoking replacers: a replacer may mutate or re-enter the regexp.
    if (plain != null) {
      for (MatchResult m; ; ) {
        r.tick();
        if ((m = plain.next(text, plain.lastIndex())) == null) break;
        plain.chargeResult(m);
        results.add(m);
        if (!global) break;
        if (m.end() == m.start()) plain.index(advance(text, plain.lastIndex(), unicode));
      }
    } else
      for (JsObject hit; (hit = execute(r, rx, text)) != null; ) {
        results.add(hit);
        if (!global) break;
        if (string(r.read(hit, "0")).isEmpty())
          ObjectBuiltins.assign(
              r, rx, "lastIndex", (double) advance(text, lastIndex(r, rx), unicode));
      }
    StringBuilder out = new StringBuilder();
    int last = 0;
    for (Object result : results) {
      r.tick();
      List<Object> captures = new ArrayList<>();
      String matched;
      int start, end;
      Object groups;
      if (result instanceof MatchResult m) {
        matched = m.group();
        start = m.start();
        end = m.end();
        captures.add(matched);
        for (int i = 1; i <= m.groupCount(); i++) {
          r.tick();
          captures.add(plain.capture(m, text, i));
        }
        groups = plain.groups(m, text);
      } else {
        JsObject hit = (JsObject) result;
        long length = r.lengthOf(hit);
        matched = string(r.read(hit, "0"));
        start = Math.clamp((long) number(r.read(hit, "index")), 0, text.length());
        end = (int) Math.min(text.length(), (long) start + matched.length());
        captures.add(matched);
        for (long i = 1; i < length; i++) {
          r.tick();
          Object capture = r.read(hit, Long.toString(i));
          captures.add(capture == UNDEFINED ? capture : string(capture));
        }
        groups = r.read(hit, "groups");
      }
      String insert;
      if (replacement == null) {
        captures.add((double) start);
        captures.add(text);
        if (groups != UNDEFINED) captures.add(groups);
        insert = string(r.invokeCallback(fn, UNDEFINED, captures.toArray()));
      } else
        insert =
            substitute(
                r,
                replacement,
                text,
                start,
                end,
                captures,
                groups == UNDEFINED ? null : r.box(groups));
      if (start >= last) {
        out.append(text, last, start).append(insert);
        last = end;
      }
      if (out.length() > Limits.MAX_STRING)
        throw new GuestException("RangeError", "Excessive output");
    }
    return out.append(text, last, text.length()).toString();
  }

  private static String substitute(
      RuntimeRealm r,
      String replacement,
      String text,
      int start,
      int end,
      List<Object> captures,
      JsObject groups) {
    if (replacement.indexOf('$') < 0) return replacement;
    StringBuilder out = new StringBuilder();
    for (int i = 0; i < replacement.length(); i++) {
      if (out.length() > Limits.MAX_STRING)
        throw new GuestException("RangeError", "Excessive output");
      char c = replacement.charAt(i);
      if (c != '$' || i + 1 == replacement.length()) {
        out.append(c);
        continue;
      }
      char code = replacement.charAt(++i);
      switch (code) {
        case '$' -> out.append('$');
        case '&' -> out.append(captures.getFirst());
        case '`' -> out.append(text, 0, start);
        case '\'' -> out.append(text, end, text.length());
        case '<' -> {
          int close = replacement.indexOf('>', i + 1);
          if (groups == null || close < 0) out.append("$<");
          else {
            Object value = r.read(groups, replacement.substring(i + 1, close));
            if (value != UNDEFINED) out.append(string(value));
            i = close;
          }
        }
        default -> {
          int n = code - '0';
          if (n < 0 || n > 9) {
            out.append('$').append(code);
            continue;
          }
          if (i + 1 < replacement.length()) {
            int digit = replacement.charAt(i + 1) - '0';
            if (digit >= 0
                && digit <= 9
                && n * 10 + digit > 0
                && n * 10 + digit < captures.size()) {
              n = n * 10 + digit;
              i++;
            }
          }
          if (n == 0 || n >= captures.size()) out.append('$').append(code);
          else if (captures.get(n) != UNDEFINED) out.append(captures.get(n));
        }
      }
    }
    return out.toString();
  }

  public static void strings(RuntimeRealm r, JsObject p) {
    for (String name : List.of("match", "search", "matchAll"))
      r.method(
          p,
          name,
          1,
          (s, a) -> {
            if (s == null || s == UNDEFINED) throw invalid();
            Object v = arg(a, 0);
            boolean all = name.equals("matchAll");
            if (v instanceof JsObject obj) {
              if (all && isRegExp(r, obj)) {
                Object flags = r.read(obj, "flags");
                if (flags == null || flags == UNDEFINED || !string(flags).contains("g"))
                  throw invalid();
              }
              Object method =
                  r.read(
                      obj, all ? r.matchAllKey : name.equals("match") ? r.matchKey : r.searchKey);
              if (method != null && method != UNDEFINED) return r.invokeCallback(method, v, s);
            }
            String text = string(s);
            RegExp re = create(r, v, all ? "g" : UNDEFINED);
            return r.invokeCallback(
                r.read(re, all ? r.matchAllKey : name.equals("match") ? r.matchKey : r.searchKey),
                re,
                text);
          });
  }

  private static long lastIndex(RuntimeRealm r, JsObject source) {
    return Math.min(9007199254740991L, Math.max(0L, (long) number(r.read(source, "lastIndex"))));
  }

  private static JsObject species(RuntimeRealm r, JsObject source) {
    Object ctor = r.read(source, "constructor");
    JsObject species = null;
    if (ctor != UNDEFINED) {
      Object selected = r.read(r.requireObject(ctor), r.speciesKey);
      if (selected != null && selected != UNDEFINED) {
        species = r.requireObject(selected);
        if (!r.constructor(species)) throw invalid();
      }
    }
    return species;
  }

  private static JsObject cloneWithFlags(
      RuntimeRealm r, JsObject source, JsObject species, String flags) {
    return species == null
        ? (JsObject) construct(r, source, flags, false)
        : r.requireObject(r.constructReflect(species, new Object[] {source, flags}, species));
  }

  private static JsObject matchAll(RuntimeRealm r, JsObject source, String text) {
    JsObject ctor = species(r, source);
    String flags = string(r.read(source, "flags"));
    JsObject matcher = cloneWithFlags(r, source, ctor, flags);
    ObjectBuiltins.assign(r, matcher, "lastIndex", (double) lastIndex(r, source));
    boolean global = flags.contains("g"), unicode = flags.contains("u") || flags.contains("v");
    boolean[] done = {false};
    return IntrinsicIterators.textIterator(
        r,
        true,
        () -> {
          if (done[0]) return r.iteration(UNDEFINED, true);
          JsObject result = execute(r, matcher, text);
          if (result == null) {
            done[0] = true;
            return r.iteration(UNDEFINED, true);
          }
          JsObject match = result;
          if (!global) done[0] = true;
          else if (string(r.read(match, "0")).isEmpty()) {
            ObjectBuiltins.assign(
                r, matcher, "lastIndex", (double) advance(text, lastIndex(r, matcher), unicode));
          }
          return r.iteration(match, false);
        });
  }

  // Keep the last match in its realm. Materialize captured substrings on demand.
  private static String escape(Object input) {
    if (!(input instanceof String text)) throw new GuestException("TypeError", "Expected a string");
    StringBuilder result = new StringBuilder(text.length());
    for (int i = 0; i < text.length(); ) {
      int cp = text.codePointAt(i);
      int control = "\t\n\013\f\r".indexOf(cp);
      if (control >= 0) result.append('\\').append("tnvfr".charAt(control));
      else if ("^$\\.*+?()[]{}|/".indexOf(cp) >= 0) result.append('\\').append((char) cp);
      else if (i == 0 && cp < 128 && Character.isLetterOrDigit(cp)
          || ",-=<>#&!%:;@~'\"".indexOf(cp) >= 0
          || cp == 96
          || Character.isSpaceChar(cp)
          || cp == 0xfeff
          || cp >= 0xd800 && cp <= 0xdfff) {
        if (cp < 256) result.append("\\x").append(HexFormat.of().toHexDigits((byte) cp));
        else result.append("\\u").append(HexFormat.of().toHexDigits((char) cp));
      } else result.appendCodePoint(cp);
      i += Character.charCount(cp);
    }
    return result.toString();
  }

  public static void install(RuntimeRealm r, JsObject p) {
    Builtin c = new Builtin(r, "RegExp", 2, (s, a) -> construct(r, arg(a, 0), arg(a, 1), true));
    c.construct =
        (TargetConstructor)
            (s, a) -> {
              return construct(r, arg(a, 0), arg(a, 1), false, s);
            };
    Legacy legacy = r.regexLegacy = new Legacy();
    r.regexState = new RegExpState(r);
    for (String[] pair :
        new String[][] {
          {"input", "$_"},
          {"lastMatch", "$&"},
          {"lastParen", "$+"},
          {"leftContext", "$`"},
          {"rightContext", "$'"}
        }) {
      for (String key : pair) legacy.property(r, c, pair[0], key);
    }
    for (int i = 1; i <= 9; i++) legacy.property(r, c, "$" + i, "$" + i);
    r.method(
        p,
        "compile",
        2,
        (self, args) -> {
          RegExp rx = require(self);
          if (rx.owner != r || !rx.legacyEnabled) throw invalid();
          Object src = arg(args, 0), flags = arg(args, 1);
          if (src instanceof RegExp && flags != UNDEFINED) throw invalid();
          rx.use(create(r, src, flags).literal);
          rx.index(0);
          return rx;
        });
    r.regexpConstructor = c;
    r.install("RegExp", c);
    r.method(c, "escape", 1, (self, args) -> escape(arg(args, 0)));
    c.properties.put("prototype", p);
    p.properties.put("constructor", c);
    p.setAttributes("constructor", PropertyAttributes.METHOD);
    c.properties.put(
        r.speciesKey,
        new PropertyAccessor(new Builtin(r, "get [Symbol.species]", 0, (s, a) -> s), null));
    c.setAttributes(r.speciesKey, PropertyAttributes.INFO);
    for (String key :
        List.of(
            "source",
            "flags",
            "hasIndices",
            "global",
            "ignoreCase",
            "multiline",
            "dotAll",
            "unicode",
            "unicodeSets",
            "sticky")) {
      p.properties.put(
          key,
          new PropertyAccessor(
              new Builtin(
                  r,
                  "get " + key,
                  0,
                  (s, a) -> {
                    if (key.equals("flags")) {
                      JsObject obj = r.requireObject(s);
                      StringBuilder b = new StringBuilder();
                      for (int i = 0; i < NAMES.size(); i++)
                        if (truth(r.read(obj, NAMES.get(i)))) b.append(FLAGS.charAt(i));
                      return b.toString();
                    }
                    if (s == p) return key.equals("source") ? "(?:)" : UNDEFINED;
                    RegExp re = require(s);
                    return key.equals("source")
                        ? re.source()
                        : re.flag(FLAGS.charAt(NAMES.indexOf(key)));
                  }),
              null));
      p.setAttributes(key, PropertyAttributes.INFO);
    }
    r.method(
        p,
        "toString",
        0,
        (s, a) -> {
          JsObject obj = r.requireObject(s);
          return "/" + string(r.read(obj, "source")) + "/" + string(r.read(obj, "flags"));
        });
    r.method(p, "exec", 1, (s, a) -> require(s).exec(string(arg(a, 0)), false));
    Object intrinsicExec = p.get("exec");
    r.method(
        p,
        "test",
        1,
        (s, a) -> {
          JsObject obj = r.requireObject(s);
          String text = string(arg(a, 0));
          Object fn = r.read(obj, "exec");
          if ((fn == intrinsicExec || !typeOf(fn).equals("function")) && s instanceof RegExp re)
            return re.exec(text, true);
          Object item = r.invokeCallback(fn, obj, text);
          if (item != null && !(item instanceof JsObject)) throw invalid();
          return item != null;
        });
    for (Symbol sym : List.of(r.matchKey, r.matchAllKey, r.searchKey, r.replaceKey, r.splitKey)) {
      String name = sym.description.substring(7);
      p.properties.put(
          sym,
          new Builtin(
              r,
              "[Symbol." + name + "]",
              name.equals("replace") || name.equals("split") ? 2 : 1,
              (s, a) -> {
                JsObject receiver = r.requireObject(s);
                String text = string(arg(a, 0));
                return switch (name) {
                  case "matchAll" -> matchAll(r, receiver, text);
                  case "match" -> match(r, receiver, text);
                  case "search" -> search(r, receiver, text);
                  case "split" -> split(r, receiver, text, arg(a, 1));
                  case "replace" -> replace(r, receiver, text, arg(a, 1));
                  default -> throw invalid();
                };
              }));
      p.setAttributes(sym, PropertyAttributes.METHOD);
    }
    List<Object> read = new ArrayList<>(List.of("exec", "flags", r.matchKey));
    read.addAll(NAMES);
    r.regexState.original(p, read, c.properties.get(r.speciesKey));
  }
}
