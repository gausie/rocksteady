package ie.gaus.rocksteady.internal.regexp;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.runtime.Values.arg;
import static ie.gaus.rocksteady.internal.runtime.Values.integer;
import static ie.gaus.rocksteady.internal.runtime.Values.string;
import static ie.gaus.rocksteady.internal.runtime.Values.truth;

import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.objects.PropertyAccessor;
import ie.gaus.rocksteady.internal.objects.PropertyAttributes;
import ie.gaus.rocksteady.internal.objects.Shape;
import ie.gaus.rocksteady.internal.objects.ShapedMap;
import ie.gaus.rocksteady.internal.runtime.Functions.Builtin;
import ie.gaus.rocksteady.internal.runtime.GuestException;
import ie.gaus.rocksteady.internal.runtime.Limits;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import ie.gaus.rocksteady.internal.runtime.StackProbe;
import ie.gaus.rocksteady.internal.runtime.Values;
import ie.gaus.rocksteady.internal.unicode.UnicodeProperties;
import java.util.*;
import java.util.regex.*;

public final class RegExp extends JsObject {
  static final String FLAGS = "dgimsuvy";
  static final List<String> NAMES =
      List.of(
          "hasIndices",
          "global",
          "ignoreCase",
          "multiline",
          "dotAll",
          "unicode",
          "unicodeSets",
          "sticky");

  static GuestException invalid() {
    return new GuestException("TypeError", "Expected a regular expression");
  }

  static GuestException syntax() {
    return new GuestException("SyntaxError", "Invalid regular expression");
  }

  public record Literal(String source, String flags) {
    public Literal {
      StringBuilder sorted = new StringBuilder();
      for (char c : FLAGS.toCharArray()) if (flags.indexOf(c) >= 0) sorted.append(c);
      if (sorted.length() != flags.length() || flags.contains("u") && flags.contains("v"))
        throw new GuestException(
            "SyntaxError", "Invalid regular expression flags", GuestException.Origin.EARLY);
      flags = sorted.toString();
      if (source.length() > 65536 && compact(source, flags).length() > 65536)
        throw new GuestException("RangeError", "Pattern too large");
      RegExpSyntax.validate(source, flags);
    }
  }

  // Bound the compiled expression, allowing redundant zeroes in braced Unicode escapes.
  private static String compact(String source, String flags) {
    if (source.length() <= 65536 || !flags.contains("u") && !flags.contains("v")) return source;
    StringBuilder out = new StringBuilder();
    for (int i = 0; i < source.length(); i++) {
      char c = source.charAt(i);
      out.append(c);
      if (out.length() > 65536) return source;
      if (c != '\\' || i + 1 == source.length()) continue;
      if (!source.startsWith("u{0", i + 1)) {
        out.append(source.charAt(++i));
        continue;
      }
      out.append("u{");
      i += 2;
      while (source.startsWith("00", i + 1)) i++;
    }
    return out.toString();
  }

  Literal literal;
  boolean legacyEnabled = true;
  Pattern pattern;
  RegExpBacktracker captures;
  boolean startOnly;

  Map<String, String> groupNames;

  public RegExp(RuntimeRealm r, Literal literal) {
    // Shaped, so that a property site can find a method of RegExp.prototype with shapes alone.
    super(r, r.regexPrototype, new ShapedMap(Shape.REGEXPS));
    use(literal);
    properties.put("lastIndex", 0d);
    setAttributes("lastIndex", PropertyAttributes.LENGTH);
  }

  /// The parts of a RegExp that its pattern and flags decide. Matches do not change them, so all
  /// the RegExp objects of a realm with the same literal can share one.
  record Program(
      Pattern pattern,
      RegExpBacktracker captures,
      boolean startOnly,
      Map<String, String> groupNames) {}

  void use(Literal literal) {
    this.literal = literal;
    var programs = owner.regexState.programs;
    Program program = programs.get(literal);
    if (program == null) {
      program = build();
      programs.put(literal, program);
    }
    pattern = program.pattern;
    captures = program.captures;
    startOnly = program.startOnly;
    groupNames = program.groupNames;
  }

  // Compilation recurses once for each level of groups and classes. A pattern that is too deep
  // for every stack fails here. A pattern that can be too deep for this thread compiles on a
  // thread with a large stack, so that no stack overflow occurs in a class initializer.
  private Program build() {
    int depth = nesting(literal.source(), flag('v'));
    if (depth > Limits.REGEXP_NESTING) throw new GuestException("RangeError", "Pattern too deep");
    return depth <= Limits.REGEXP_SHALLOW && StackProbe.room()
        ? compile()
        : DeepStack.call(this::compile);
  }

  // The deepest level of groups and classes in a pattern. Only the v flag lets classes nest.
  static int nesting(String source, boolean sets) {
    int depth = 0, deepest = 0, classes = 0;
    for (int i = 0; i < source.length(); i++) {
      char c = source.charAt(i);
      if (c == '\\') i++;
      else if (c == '[' && (classes == 0 || sets)) {
        classes++;
        deepest = Math.max(deepest, ++depth);
      } else if (c == ']' && classes > 0) {
        classes--;
        depth--;
      } else if (classes == 0 && c == '(') deepest = Math.max(deepest, ++depth);
      else if (classes == 0 && c == ')' && depth > 0) depth--;
    }
    return deepest;
  }

  private Program compile() {
    groupNames = literal.source().contains("(?<") ? new LinkedHashMap<>() : Map.of();
    int flags =
        (flag('i')
                ? Pattern.CASE_INSENSITIVE | (flag('u') || flag('v') ? Pattern.UNICODE_CASE : 0)
                : 0)
            | (flag('s') ? Pattern.DOTALL : 0)
            | (flag('m') ? Pattern.MULTILINE : 0);
    RegExpBacktracker engine = null;
    Pattern compiled = null;
    try {
      String text = compact(literal.source(), literal.flags());
      // The engine does not know the nested classes of the v flag. java.util.regex runs them.
      if (!flag('v')) {
        try {
          engine = new RegExpBacktracker(this, text, flags, flag('u'));
          engine.names(groupNames);
        } catch (IllegalArgumentException unsupported) {
          engine = null;
        }
      }
      if (engine == null)
        compiled =
            Pattern.compile(
                RegExpCompiler.translate(this, text, flag('u') || flag('v'), flag('i')), flags);
      boolean anchored =
          !flag('v') && RegExpBacktracker.anchor(text, flag('m')) == RegExpBacktracker.INPUT_START;
      return new Program(compiled, engine, anchored, groupNames);
    } catch (IllegalArgumentException e) {
      throw syntax();
    }
  }

  boolean flag(char c) {
    return literal.flags().indexOf(c) >= 0;
  }

  String source() {
    if (literal.source().isEmpty()) return "(?:)";
    StringBuilder s = new StringBuilder();
    boolean escaped = false, cls = false;
    for (char c : literal.source().toCharArray()) {
      if (!escaped) {
        if (c == '[') cls = true;
        if (c == ']') cls = false;
        if (c == '/' && !cls) s.append((char) 92);
      }
      if (escaped && "\r\n\u2028\u2029".indexOf(c) >= 0) s.setLength(s.length() - 1);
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

  static RegExp require(Object o) {
    if (o instanceof RegExp re) return re;
    throw invalid();
  }

  public static boolean isRegExp(RuntimeRealm r, Object source) {
    if (!(source instanceof JsObject obj)) return false;
    Object match = r.read(obj, r.matchKey);
    return match == UNDEFINED ? obj instanceof RegExp : truth(match);
  }

  static Object construct(RuntimeRealm r, Object source, Object flags, boolean asFunction) {
    return construct(r, source, flags, asFunction, UNDEFINED);
  }

  static Object construct(
      RuntimeRealm r, Object source, Object flags, boolean asFunction, Object newTarget) {
    boolean regex = isRegExp(r, source);
    if (regex) {
      JsObject obj = (JsObject) source;
      if (asFunction && flags == UNDEFINED && r.read(obj, "constructor") == r.regexpConstructor)
        return obj;
      if (!(source instanceof RegExp)) {
        source = r.read(obj, "source");
        if (flags == UNDEFINED) flags = r.read(obj, "flags");
      }
    }
    if (source instanceof RegExp original) {
      if (flags == UNDEFINED) flags = original.literal.flags();
      source = original.literal.source();
    }

    Builtin c = r.regexpConstructor;
    JsObject proto = r.regexPrototype;
    if (newTarget instanceof JsObject target && target != c) {
      if (r.read(target, "prototype") instanceof JsObject o) proto = o;
      else {
        RuntimeRealm fallback = RuntimeRealm.functionRealm(target);
        fallback.regexes();
        proto = fallback.regexPrototype;
      }
    }
    RegExp out = create(r, source, flags);
    out.prototype = proto;
    out.legacyEnabled = newTarget == UNDEFINED || newTarget == c;
    return out;
  }

  static RegExp create(RuntimeRealm r, Object source, Object flags) {
    r.regexes();
    String text =
        source == UNDEFINED
            ? ""
            : source instanceof RegExp re ? re.literal.source() : string(source);
    String options =
        flags != UNDEFINED ? string(flags) : source instanceof RegExp re ? re.literal.flags() : "";
    return new RegExp(r, new Literal(text, options));
  }

  // Meter matcher reads, including backtracking, against the guest execution budget.
  private record Input(RuntimeRealm realm, String text) implements CharSequence {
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

  // lastIndex is an own data property that no code can delete or make an accessor, so its value
  // is always in the property table.
  void index(double n) {
    if (!flags.get("lastIndex").writable()) throw invalid();
    properties.put("lastIndex", Values.boxedNumber(n));
  }

  MatchResult find(String text, int start, boolean sticky) {
    if (start > text.length()) return null;
    try {
      return match(text, start, sticky);
    } catch (StackOverflowError e) {
      // Both matchers recurse once per repetition, so a long input can need more stack than the
      // thread has, which depends on the platform. Retry once where the stack is large. The error
      // cannot break a class or a call site. The recursion calls only the nodes that compile
      // made, so their classes are initialized. It allocates only int arrays, and it has no
      // invokedynamic.
      return DeepStack.call(() -> match(text, start, sticky));
    } catch (IndexOutOfBoundsException e) {
      throw matchingLimit();
    }
  }

  private MatchResult match(String text, int start, boolean sticky) {
    if (captures != null) return captures.find(text, start, sticky);
    Matcher m = pattern.matcher(new Input(owner, text));
    // A pattern that matches only at the input start needs only one attempt there.
    if (!sticky && startOnly) return start == 0 && m.lookingAt() ? m : null;
    if (!sticky) return m.find(start) ? m : null;
    return m.region(start, text.length())
            .useTransparentBounds(true)
            .useAnchoringBounds(false)
            .lookingAt()
        ? m
        : null;
  }

  static GuestException matchingLimit() {
    return new GuestException("RangeError", "Regular expression matching limit");
  }

  // Avoid walking a chain of range predicates per character for whole-string
  // membership tests. Consume the same budget as a linear UTF-16 scan.
  private static final Pattern MEMBERSHIP =
      Pattern.compile("\\^" + "[\\\\]([pP])[{]([A-Za-z_0-9=]+)[}][+]\\$");

  int lastIndex() {
    return Math.max(0, integer(properties.get("lastIndex")));
  }

  Object exec(String text, boolean test) {
    int start = lastIndex();
    // ToLength may have called compile() through user code.
    if (test
        && !flag('g')
        && !flag('y')
        && !flag('m')
        && !flag('i')
        && (flag('u') || flag('v'))
        && literal.source().startsWith("^")) {
      var check = MEMBERSHIP.matcher(literal.source());
      if (check.matches() && UnicodeProperties.lookup(check.group(2)) != null) {
        BitSet set = UnicodeProperties.lookup(check.group(2)).characters();
        boolean negative = check.group(1).equals("P");
        for (int i = 0; i < text.length(); ) {
          int cp = text.codePointAt(i);
          owner.charge(Character.charCount(cp));
          if (set.get(cp) == negative) return false;
          i += Character.charCount(cp);
        }
        if (!text.isEmpty()) owner.regexLegacy.update(text, null, legacyEnabled);
        return !text.isEmpty();
      }
    }
    MatchResult m = next(text, start);
    if (test) return m != null;
    if (m == null) return null;
    return result(m, text);
  }

  /// The part of exec that finds the match and sets lastIndex, from the given lastIndex.
  MatchResult next(String text, int start) {
    boolean update = flag('g') || flag('y');
    if (update
        && (flag('u') || flag('v'))
        && start > 0
        && start < text.length()
        && Character.isSurrogatePair(text.charAt(start - 1), text.charAt(start))) start--;
    MatchResult m = find(text, update ? start : 0, flag('y'));
    if (update) index(m == null ? 0 : m.end());
    if (m != null) owner.regexLegacy.update(text, m, legacyEnabled);
    return m;
  }

  // The steps that exec charges to make its result object.
  void chargeResult(MatchResult m) {
    owner.charge(m.groupCount() + 1);
  }

  Object capture(MatchResult m, String text, int i) {
    return m.start(i) < 0 ? UNDEFINED : text.substring(m.start(i), m.end(i));
  }

  // The groups object of a match, as exec makes it, or undefined.
  Object groups(MatchResult m, String text) {
    if (groupNames.isEmpty()) return UNDEFINED;
    JsObject groups = new JsObject(owner, null);
    for (var entry : groupNames.entrySet()) {
      int index = group(entry.getKey());
      if (groups.owns(entry.getValue()) && m.start(index) < 0) continue;
      groups.write(entry.getValue(), capture(m, text, index));
    }
    return groups;
  }

  private int group(String key) {
    return captures != null ? Integer.parseInt(key) : pattern.namedGroups().get(key);
  }

  private JsObject result(MatchResult m, String text) {
    int n = m.groupCount() + 1;
    Object[] values = new Object[n];
    boolean hasIndices = flag('d');
    Object[] spans = hasIndices ? new Object[n] : null;
    for (int i = 0; i < n; i++) {
      owner.tick();
      int start = m.start(i);
      values[i] = start < 0 ? UNDEFINED : text.substring(start, m.end(i));
      if (hasIndices)
        spans[i] =
            start < 0
                ? UNDEFINED
                : owner.elements(new Object[] {(double) start, (double) m.end(i)});
    }
    JsObject out = owner.packed(values), indices = hasIndices ? owner.packed(spans) : null;
    out.properties.put("index", (double) m.start());
    out.properties.put("input", text);
    JsObject groups = null, named = null;
    if (!groupNames.isEmpty()) {
      groups = new JsObject(owner, null);
      named = new JsObject(owner, null);
      for (var entry : groupNames.entrySet()) {
        int index = group(entry.getKey());
        if (groups.owns(entry.getValue()) && values[index] == UNDEFINED) continue;
        groups.write(entry.getValue(), values[index]);
        if (indices != null) named.write(entry.getValue(), spans[index]);
      }
    }
    out.properties.put("groups", groups == null ? UNDEFINED : groups);
    if (indices != null) {
      indices.properties.put("groups", named == null ? UNDEFINED : named);
      out.properties.put("indices", indices);
    }
    return out;
  }

  public static final class Legacy {
    private String input = "", text = "";
    private MatchResult match;
    private boolean valid = true;

    void update(String value, MatchResult result, boolean enabled) {
      valid = enabled;
      input = text = enabled ? value : "";
      match = enabled ? result : null;
    }

    String get(String name) {
      if (name.equals("input")) return input;
      if (!valid) throw invalid();
      if (match == null) return name.equals("lastMatch") ? text : "";
      return switch (name) {
        case "leftContext" -> text.substring(0, match.start());
        case "rightContext" -> text.substring(match.end());
        case "lastMatch" -> text.substring(match.start(), match.end());
        default -> {
          int i = name.equals("lastParen") ? match.groupCount() : name.charAt(1) - '0';
          yield i == 0 || i > match.groupCount() || match.start(i) < 0
              ? ""
              : text.substring(match.start(i), match.end(i));
        }
      };
    }

    void property(RuntimeRealm r, Builtin c, String slot, String key) {
      Builtin getter =
          new Builtin(
              r,
              "get " + key,
              0,
              (self, args) -> {
                if (self != c) throw invalid();
                return get(slot);
              });
      Builtin setter =
          slot.equals("input")
              ? new Builtin(
                  r,
                  "set " + key,
                  1,
                  (self, args) -> {
                    if (self != c) throw invalid();
                    input = string(arg(args, 0));
                    return UNDEFINED;
                  })
              : null;
      c.properties.put(key, new PropertyAccessor(getter, setter));
      c.setAttributes(key, PropertyAttributes.INFO);
    }
  }
}
