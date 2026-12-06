package scriptajav;

import static scriptajav.Engine.*;

import java.util.*;
import java.util.regex.*;
import scriptajav.Engine.Error;

final class Regex extends Obj {
  private static final String FLAGS = "dgimsuvy";
  private static final List<String> NAMES =
      List.of(
          "hasIndices",
          "global",
          "ignoreCase",
          "multiline",
          "dotAll",
          "unicode",
          "unicodeSets",
          "sticky");

  private static Error invalid() {
    return new Error("TypeError", "Expected a regular expression");
  }

  private static Error syntax() {
    return new Error("SyntaxError", "Invalid regular expression");
  }

  record Literal(String source, String flags) {
    Literal {
      StringBuilder sorted = new StringBuilder();
      for (char c : FLAGS.toCharArray()) if (flags.indexOf(c) >= 0) sorted.append(c);
      if (sorted.length() != flags.length() || flags.contains("u") && flags.contains("v"))
        throw new Error("SyntaxError", "Invalid regular expression flags", Error.Origin.EARLY);
      flags = sorted.toString();
      if (source.length() > 65536) throw new Error("RangeError", "Pattern too large");
      RegexSyntax.validate(source, flags);
    }
  }

  private final Literal literal;
  private final Pattern pattern;

  // Legacy ignoreCase folds one UTF-16 unit and never maps non-ASCII to ASCII.
  private static final class LegacyCase {
    static final Map<Character, StringBuilder> variants = new HashMap<>();

    static {
      for (int n = 128; n <= Character.MAX_VALUE; n++) {
        char c = (char) n, upper = Character.toUpperCase(c);
        if (upper >= 128 && upper != c && String.valueOf(c).toUpperCase(Locale.ROOT).length() == 1)
          variants.computeIfAbsent(upper, k -> new StringBuilder().append(upper)).append(c);
      }
    }
  }

  // Java capture names have a smaller alphabet than ECMAScript identifiers.
  private final Map<String, String> groupNames;

  private String translate(String source, boolean unicode, boolean ignoreCase) {
    StringBuilder out = new StringBuilder();
    Map<String, List<String>> aliases = !source.contains("(?<") ? Map.of() : new HashMap<>();
    boolean cls = false;
    for (int i = 0; i < source.length(); i++) {
      char c = source.charAt(i);
      if (c == '[' && flag('v')) {
        i = new UnicodeSets(source, i, ignoreCase).appendClass(out);
        continue;
      }
      if (c == 92 && i + 1 < source.length()) {
        char next = source.charAt(++i);
        if (next == '0'
            && (i + 1 == source.length()
                || source.charAt(i + 1) < '0'
                || source.charAt(i + 1) > '9')) {
          out.append((char) 92).append("x00");
          continue;
        }
        if (!cls && next == 'k' && source.startsWith("<", i + 1)) {
          int end = source.indexOf('>', i + 2);
          if (end >= 0 && source.contains("(?<")) {
            String name = RegexSyntax.groupName(source, i + 2, end);
            List<String> choices = aliases.get(name);
            if (choices == null) out.append("(?:)");
            else {
              if (choices.size() > 1) out.append("(?:");
              for (int j = 0; j < choices.size(); j++) {
                if (j != 0) out.append('|');
                out.append((char) 92).append("k<").append(choices.get(j)).append('>');
              }
              if (choices.size() > 1) out.append(')');
            }
            i = end;
            continue;
          }
        }
        if (cls
            && unicode
            && "wWdDsS".indexOf(next) >= 0
            && ((i > 2
                    && source.charAt(i - 2) == '-'
                    && source.charAt(i - 3) != '['
                    && source.charAt(i - 3) != '-')
                || (i + 2 < source.length()
                    && source.charAt(i + 1) == '-'
                    && source.charAt(i + 2) != ']'
                    && source.charAt(i + 2) != '-'))) throw syntax();
        if (unicode
            && (next == 'p' || next == 'P' || next == 'u')
            && source.startsWith("{", i + 1)) {
          int end = source.indexOf('}', i + 1);
          if (end < 0) throw syntax();
          String value = source.substring(i + 2, end);
          if (next == 'u') out.append((char) 92).append("x{").append(value).append('}');
          else {
            UnicodeProperties prop = UnicodeProperties.lookup(value);
            if (flag('v') && (prop == null || ignoreCase))
              UnicodeSets.property(value, next == 'P', ignoreCase).appendTo(out);
            else {
              if (prop == null) throw syntax();
              prop.appendTo(out, next == 'P');
            }
          }
          i = end;
          continue;
        }
        out.append(c).append(next);
      } else if (!cls
          && source.startsWith("(?<", i)
          && !source.startsWith("(?<=", i)
          && !source.startsWith("(?<!", i)) {
        int end = source.indexOf('>', i + 3);
        String name = RegexSyntax.groupName(source, i + 3, end);
        String alias = "G" + groupNames.size();
        aliases.computeIfAbsent(name, key -> new ArrayList<>()).add(alias);
        groupNames.put(alias, name);
        out.append("(?<").append(alias).append('>');
        i = end;
      } else if (c == '[' && !cls && source.startsWith("[]", i)) {
        out.append("(?!)");
        i++;
      } else if (c == '[' && !cls && source.startsWith("[^]", i)) {
        out.append("(?s:.)");
        i += 2;
      } else {
        if (c == '[' && cls) out.append((char) 92);
        if (c == '[') cls = true;
        if (c == ']') cls = false;
        if (ignoreCase && !unicode && !cls && c >= 128) {
          char upper = Character.toUpperCase(c);
          var variants = LegacyCase.variants.get(upper);
          if (variants != null && variants.indexOf(String.valueOf(c)) >= 0) {
            out.append('[').append(variants).append(']');
            continue;
          }
        }
        out.append(c);
      }
    }
    return out.toString();
  }

  Regex(Realm r, Literal literal) {
    super(r, r.regexPrototype);
    this.literal = literal;
    groupNames = literal.source.contains("(?<") ? new LinkedHashMap<>() : Map.of();
    int flags =
        (flag('i')
                ? Pattern.CASE_INSENSITIVE | (flag('u') || flag('v') ? Pattern.UNICODE_CASE : 0)
                : 0)
            | (flag('s') ? Pattern.DOTALL : 0)
            | (flag('m') ? Pattern.MULTILINE : 0);
    try {
      pattern =
          Pattern.compile(translate(literal.source, flag('u') || flag('v'), flag('i')), flags);
    } catch (IllegalArgumentException e) {
      throw syntax();
    } catch (StackOverflowError e) {
      throw new Error("RangeError", "Pattern too deep");
    }
    properties.put("lastIndex", 0d);
    setAttributes("lastIndex", Attributes.LENGTH);
  }

  private boolean flag(char c) {
    return literal.flags.indexOf(c) >= 0;
  }

  private String source() {
    if (literal.source.isEmpty()) return "(?:)";
    StringBuilder s = new StringBuilder();
    boolean escaped = false, cls = false;
    for (char c : literal.source.toCharArray()) {
      if (!escaped) {
        if (c == '[') cls = true;
        if (c == ']') cls = false;
        if (c == '/' && !cls) s.append((char) 92);
      }
      switch (c) {
        case 10 -> s.append("\\n");
        case 13 -> s.append("\\r");
        case 0x2028 -> s.append("\\u2028");
        case 0x2029 -> s.append("\\u2029");
        default -> s.append(c);
      }
      escaped = !escaped && c == 92;
    }
    return s.toString();
  }

  private static Regex require(Object o) {
    if (o instanceof Regex re) return re;
    throw invalid();
  }

  private static boolean isRegExp(Realm r, Object source) {
    if (!(source instanceof Obj obj)) return false;
    Object match = r.read(obj, r.matchKey);
    return match == UNDEFINED ? obj instanceof Regex : truth(match);
  }

  private static Object construct(Realm r, Object source, Object flags, boolean asFunction) {
    boolean regex = isRegExp(r, source);
    if (regex) {
      Obj obj = (Obj) source;
      if (asFunction && flags == UNDEFINED && r.read(obj, "constructor") == r.regexpConstructor)
        return obj;
      if (!(source instanceof Regex)) {
        source = r.read(obj, "source");
        if (flags == UNDEFINED) flags = r.read(obj, "flags");
      }
    }
    return create(r, source, flags);
  }

  private static Regex create(Realm r, Object source, Object flags) {
    r.regexes();
    String text =
        source == UNDEFINED ? "" : source instanceof Regex re ? re.literal.source : string(source);
    String options =
        flags != UNDEFINED ? string(flags) : source instanceof Regex re ? re.literal.flags : "";
    return new Regex(r, new Literal(text, options));
  }

  // Meter matcher reads, including backtracking, against the guest execution budget.
  private record Input(Realm realm, String text) implements CharSequence {
    public int length() {
      return text.length();
    }

    public char charAt(int i) {
      realm.tick();
      return text.charAt(i);
    }

    public CharSequence subSequence(int a, int b) {
      return text.substring(a, b);
    }

    public String toString() {
      return text;
    }
  }

  private void index(double n) {
    if (!writable("lastIndex")) throw invalid();
    write("lastIndex", n);
  }

  private Matcher find(String text, int start, boolean sticky) {
    if (start > text.length()) return null;
    Matcher m = pattern.matcher(new Input(owner, text));
    try {
      if (!sticky) return m.find(start) ? m : null;
      return m.region(start, text.length())
              .useTransparentBounds(true)
              .useAnchoringBounds(false)
              .lookingAt()
          ? m
          : null;
    } catch (IndexOutOfBoundsException | StackOverflowError e) {
      throw new Error("RangeError", "Regular expression matching limit");
    }
  }

  // Avoid walking a chain of range predicates per character for whole-string
  // membership tests. Consume the same budget as a linear UTF-16 scan.
  private static final Pattern MEMBERSHIP =
      Pattern.compile("\\^" + "[\\\\]([pP])[{]([A-Za-z_0-9=]+)[}][+]\\$");

  private Object exec(String text, boolean test) {
    boolean update = flag('g') || flag('y');
    int start = Math.max(0, integer(get("lastIndex")));
    if (test
        && !update
        && !flag('m')
        && !flag('i')
        && (flag('u') || flag('v'))
        && literal.source.startsWith("^")) {
      var check = MEMBERSHIP.matcher(literal.source);
      if (check.matches() && UnicodeProperties.lookup(check.group(2)) != null) {
        BitSet set = UnicodeProperties.lookup(check.group(2)).characters();
        boolean negative = check.group(1).equals("P");
        for (int i = 0; i < text.length(); ) {
          int cp = text.codePointAt(i);
          owner.charge(Character.charCount(cp));
          if (set.get(cp) == negative) return false;
          i += Character.charCount(cp);
        }
        return !text.isEmpty();
      }
    }
    Matcher m = find(text, update ? start : 0, flag('y'));
    if (update) index(m == null ? 0 : m.end());
    if (test) return m != null;
    if (m == null) return null;
    return result(m, text);
  }

  private Obj result(Matcher m, String text) {
    Obj out = owner.array(0), indices = flag('d') ? owner.array(0) : null;
    for (int i = 0; i <= m.groupCount(); i++) {
      owner.tick();
      String k = Integer.toString(i);
      out.write(k, m.start(i) < 0 ? UNDEFINED : m.group(i));
      if (indices != null)
        indices.write(
            k,
            m.start(i) < 0
                ? UNDEFINED
                : owner.elements(new Object[] {(double) m.start(i), (double) m.end(i)}));
    }
    out.write("input", text);
    out.write("index", (double) m.start());
    Obj groups = null, spans = null;
    if (!pattern.namedGroups().isEmpty()) {
      groups = new Obj(owner, null);
      spans = new Obj(owner, null);
      for (var entry : groupNames.entrySet()) {
        String index = pattern.namedGroups().get(entry.getKey()).toString();
        if (groups.owns(entry.getValue()) && out.get(index) == UNDEFINED) continue;
        groups.write(entry.getValue(), out.get(index));
        if (indices != null) spans.write(entry.getValue(), indices.get(index));
      }
    }
    out.write("groups", groups == null ? UNDEFINED : groups);
    if (indices != null) {
      indices.write("groups", spans == null ? UNDEFINED : spans);
      out.write("indices", indices);
    }
    return out;
  }

  private static Obj execute(Realm r, Obj rx, String text) {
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

  private static Object match(Realm r, Obj rx, String text) {
    String flags = string(r.read(rx, "flags"));
    if (!flags.contains("g")) return execute(r, rx, text);
    boolean unicode = flags.contains("u") || flags.contains("v");
    r.assign(rx, "lastIndex", 0d);
    Obj matches = r.array(0);
    int n = 0;
    for (Obj item; (item = execute(r, rx, text)) != null; ) {
      String value = string(r.read(item, "0"));
      r.createIndex(matches, n++, value);
      if (value.isEmpty())
        r.assign(rx, "lastIndex", (double) advance(text, lastIndex(r, rx), unicode));
    }
    return n == 0 ? null : matches;
  }

  private static Object search(Realm r, Obj rx, String text) {
    Object previous = r.read(rx, "lastIndex");
    if (!Double.valueOf(0).equals(previous)) r.assign(rx, "lastIndex", 0d);
    Obj match = execute(r, rx, text);
    if (!Objects.equals(previous, r.read(rx, "lastIndex"))) r.assign(rx, "lastIndex", previous);
    return match == null ? -1d : r.read(match, "index");
  }

  private static Obj split(Realm r, Obj rx, String text, Object limit) {
    Obj ctor = species(r, rx);
    String flags = string(r.read(rx, "flags"));
    boolean unicode = flags.contains("u") || flags.contains("v");
    Obj matcher = cloneWithFlags(r, rx, ctor, flags.contains("y") ? flags : flags + "y");
    long max =
        limit == UNDEFINED ? 4294967295L : Integer.toUnsignedLong(Realm.int32(number(limit)));
    Obj out = r.array(0);
    if (max == 0) return out;
    if (text.isEmpty()) {
      if (execute(r, matcher, text) == null) r.createIndex(out, 0, text);
      return out;
    }
    int pos = 0, last = 0;
    long n = 0;
    while (pos < text.length()) {
      r.assign(matcher, "lastIndex", (double) pos);
      Obj result = execute(r, matcher, text);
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

  private static String replace(Realm r, Obj rx, String text, Object fn) {
    String replacement = typeOf(fn).equals("function") ? null : string(fn);
    String flags = string(r.read(rx, "flags"));
    boolean global = flags.contains("g"), unicode = flags.contains("u") || flags.contains("v");
    if (global) r.assign(rx, "lastIndex", 0d);
    List<Obj> results = new ArrayList<>();
    // Collect before invoking replacers: a replacer may mutate or re-enter the regexp.
    for (Obj hit; (hit = execute(r, rx, text)) != null; ) {
      results.add(hit);
      if (!global) break;
      if (string(r.read(hit, "0")).isEmpty())
        r.assign(rx, "lastIndex", (double) advance(text, lastIndex(r, rx), unicode));
    }
    StringBuilder out = new StringBuilder();
    int last = 0;
    for (Obj hit : results) {
      r.tick();
      long length = r.lengthOf(hit);
      String matched = string(r.read(hit, "0"));
      int start = Math.clamp((long) number(r.read(hit, "index")), 0, text.length());
      int end = (int) Math.min(text.length(), (long) start + matched.length());
      List<Object> captures = new ArrayList<>();
      captures.add(matched);
      for (long i = 1; i < length; i++) {
        r.tick();
        Object capture = r.read(hit, Long.toString(i));
        captures.add(capture == UNDEFINED ? capture : string(capture));
      }
      Object groups = r.read(hit, "groups");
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
      if (out.length() > 16777216) throw new Error("RangeError", "Excessive output");
    }
    return out.append(text, last, text.length()).toString();
  }

  private static String substitute(
      Realm r,
      String replacement,
      String text,
      int start,
      int end,
      List<Object> captures,
      Obj groups) {
    if (replacement.indexOf('$') < 0) return replacement;
    StringBuilder out = new StringBuilder();
    for (int i = 0; i < replacement.length(); i++) {
      if (out.length() > 16777216) throw new Error("RangeError", "Excessive output");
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

  static void strings(Realm r, Obj p) {
    for (String name : List.of("match", "search", "matchAll"))
      r.method(
          p,
          name,
          1,
          (s, a) -> {
            if (s == null || s == UNDEFINED) throw invalid();
            Object v = arg(a, 0);
            boolean all = name.equals("matchAll");
            if (v instanceof Obj obj) {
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
            Regex re = create(r, v, all ? "g" : UNDEFINED);
            return r.invokeCallback(
                r.read(re, all ? r.matchAllKey : name.equals("match") ? r.matchKey : r.searchKey),
                re,
                text);
          });
  }

  private static long lastIndex(Realm r, Obj source) {
    return Math.min(9007199254740991L, Math.max(0L, (long) number(r.read(source, "lastIndex"))));
  }

  private static Obj species(Realm r, Obj source) {
    Object ctor = r.read(source, "constructor");
    Obj species = null;
    if (ctor != UNDEFINED) {
      Object selected = r.read(r.requireObject(ctor), r.speciesKey);
      if (selected != null && selected != UNDEFINED) {
        species = r.requireObject(selected);
        if (!r.constructor(species)) throw invalid();
      }
    }
    return species;
  }

  private static Obj cloneWithFlags(Realm r, Obj source, Obj species, String flags) {
    return species == null
        ? (Obj) construct(r, source, flags, false)
        : r.requireObject(r.constructReflect(species, new Object[] {source, flags}, species));
  }

  private static Obj matchAll(Realm r, Obj source, String text) {
    Obj ctor = species(r, source);
    String flags = string(r.read(source, "flags"));
    Obj matcher = cloneWithFlags(r, source, ctor, flags);
    r.assign(matcher, "lastIndex", (double) lastIndex(r, source));
    boolean global = flags.contains("g"), unicode = flags.contains("u") || flags.contains("v");
    boolean[] done = {false};
    return r.textIterator(
        true,
        () -> {
          if (done[0]) return r.iteration(UNDEFINED, true);
          Obj result = execute(r, matcher, text);
          if (result == null) {
            done[0] = true;
            return r.iteration(UNDEFINED, true);
          }
          Obj match = result;
          if (!global) done[0] = true;
          else if (string(r.read(match, "0")).isEmpty()) {
            r.assign(matcher, "lastIndex", (double) advance(text, lastIndex(r, matcher), unicode));
          }
          return r.iteration(match, false);
        });
  }

  static void install(Realm r, Obj p) {
    Builtin c = new Builtin(r, "RegExp", 2, (s, a) -> construct(r, arg(a, 0), arg(a, 1), true));
    c.construct = (s, a) -> construct(r, arg(a, 0), arg(a, 1), false);
    r.regexpConstructor = c;
    r.install("RegExp", c);
    c.properties.put("prototype", p);
    p.properties.put("constructor", c);
    p.setAttributes("constructor", Attributes.METHOD);
    c.properties.put(
        r.speciesKey, new Accessor(new Builtin(r, "get [Symbol.species]", 0, (s, a) -> s), null));
    c.setAttributes(r.speciesKey, Attributes.INFO);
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
          new Accessor(
              new Builtin(
                  r,
                  "get " + key,
                  0,
                  (s, a) -> {
                    if (key.equals("flags")) {
                      Obj obj = r.requireObject(s);
                      StringBuilder b = new StringBuilder();
                      for (int i = 0; i < NAMES.size(); i++)
                        if (truth(r.read(obj, NAMES.get(i)))) b.append(FLAGS.charAt(i));
                      return b.toString();
                    }
                    if (s == p) return key.equals("source") ? "(?:)" : UNDEFINED;
                    Regex re = require(s);
                    return key.equals("source")
                        ? re.source()
                        : re.flag(FLAGS.charAt(NAMES.indexOf(key)));
                  }),
              null));
      p.setAttributes(key, Attributes.INFO);
    }
    r.method(
        p,
        "toString",
        0,
        (s, a) -> {
          Obj obj = r.requireObject(s);
          return "/" + string(r.read(obj, "source")) + "/" + string(r.read(obj, "flags"));
        });
    r.method(p, "exec", 1, (s, a) -> require(s).exec(string(arg(a, 0)), false));
    Object intrinsicExec = p.get("exec");
    r.method(
        p,
        "test",
        1,
        (s, a) -> {
          Obj obj = r.requireObject(s);
          String text = string(arg(a, 0));
          Object fn = r.read(obj, "exec");
          if ((fn == intrinsicExec || !typeOf(fn).equals("function")) && s instanceof Regex re)
            return re.exec(text, true);
          Object item = r.invokeCallback(fn, obj, text);
          if (item != null && !(item instanceof Obj)) throw invalid();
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
                Obj receiver = r.requireObject(s);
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
      p.setAttributes(sym, Attributes.METHOD);
    }
  }
}
