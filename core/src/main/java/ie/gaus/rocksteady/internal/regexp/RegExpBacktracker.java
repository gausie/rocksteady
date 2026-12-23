package ie.gaus.rocksteady.internal.regexp;

import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import java.util.*;
import java.util.regex.*;

/**
 * Backtracking for JS capture semantics not expressible in java.util.regex. A successful assertion
 * keeps its captures, but never consumes the outer input. Positions are UTF-16 offsets. Lookbehind
 * visits terms in reverse order.
 */
final class RegExpBacktracker {
  private final RuntimeRealm owner;
  private final String source;
  private final boolean unicode;
  private boolean insensitive;
  private int flags;
  private RegExp regex;
  private int pos, groups;
  private final int count;
  private final Map<String, List<Integer>> named = new LinkedHashMap<>();
  private final Node root;
  // Where a match can start, judged from the pattern's text, so that find skips the rest.
  private final int anchor, first;

  private record State(int at, int[] spans) {
    State move(int end) {
      return new State(end, spans);
    }

    State capture(int n, int start) {
      int[] copy = spans.clone();
      copy[n * 2] = Math.min(start, at);
      copy[n * 2 + 1] = Math.max(start, at);
      return new State(at, copy);
    }
  }

  interface Next {
    State apply(State state);
  }

  interface Node {
    State run(String text, State state, int dir, Next next);
  }

  private static final Next ACCEPT = x -> x;

  private record Result(String text, int[] offsets) implements MatchResult {
    public int start() {
      return start(0);
    }

    public int end() {
      return end(0);
    }

    public String group() {
      return group(0);
    }

    public int start(int i) {
      return offsets[2 * i];
    }

    public int end(int i) {
      return offsets[2 * i + 1];
    }

    public String group(int i) {
      return start(i) < 0 ? null : text.substring(start(i), end(i));
    }

    public int groupCount() {
      return offsets.length / 2 - 1;
    }
  }

  RegExpBacktracker(RegExp regex, String source, int flags, boolean unicode) {
    this.regex = regex;
    owner = regex.owner;
    this.source = source;
    this.flags = flags;
    this.unicode = unicode;
    insensitive = (flags & Pattern.CASE_INSENSITIVE) != 0;
    count = RegExpSyntax.structure(source, unicode, false);
    root = alternatives();
    this.regex = null;
    if (pos != source.length() || count != groups) throw new IllegalArgumentException();
    anchor = anchor(source, (flags & Pattern.MULTILINE) != 0);
    first = anchor == ANYWHERE ? firstChar(source, insensitive) : -1;
  }

  static final int ANYWHERE = 0, INPUT_START = 1, LINE_START = 2;

  // INPUT_START or LINE_START when every match begins at a ^ outside any alternative. Not for
  // the v flag, whose nested classes this scan does not follow.
  static int anchor(String source, boolean multiline) {
    if (!source.startsWith("^") || alternatives(source)) return ANYWHERE;
    return multiline ? LINE_START : INPUT_START;
  }

  // A character every match begins with, when the pattern begins with a plain one that must
  // appear at least once. -1 if there is none, or case may differ.
  private static int firstChar(String source, boolean insensitive) {
    if (insensitive || source.isEmpty() || alternatives(source)) return -1;
    char c = source.charAt(0);
    if ("\\^$.|?*+()[]{}".indexOf(c) >= 0 || Character.isSurrogate(c)) return -1;
    if (source.length() > 1 && "*?{".indexOf(source.charAt(1)) >= 0) return -1;
    return c;
  }

  // Whether the pattern has a | outside groups and classes.
  private static boolean alternatives(String source) {
    int depth = 0;
    boolean cls = false;
    for (int i = 0; i < source.length(); i++) {
      char c = source.charAt(i);
      if (c == '\\') i++;
      else if (cls) cls = c != ']';
      else if (c == '[') cls = true;
      else if (c == '(') depth++;
      else if (c == ')') depth--;
      else if (c == '|' && depth == 0) return true;
    }
    return false;
  }

  // The first position from i where a match could start, or -1.
  private int candidate(String input, int i) {
    return switch (anchor) {
      case INPUT_START -> i == 0 ? 0 : -1;
      case LINE_START -> {
        for (; i <= input.length(); i++)
          if (i == 0 || "\n\r\u2028\u2029".indexOf(input.charAt(i - 1)) >= 0) yield i;
        yield -1;
      }
      default -> first < 0 ? i : input.indexOf(first, i);
    };
  }

  void names(Map<String, String> output) {
    named.forEach((name, indices) -> indices.forEach(n -> output.put(n.toString(), name)));
  }

  MatchResult find(String input, int start, boolean sticky) {
    int[] slots = new int[2 * (count + 1)];
    Arrays.fill(slots, -1);
    for (int i = start; i <= input.length(); ) {
      if (!sticky && (i = candidate(input, i)) < 0) break;
      owner.tick();
      State found = root.run(input, new State(i, slots), 1, ACCEPT);
      if (found != null) return new Result(input, found.capture(0, i).spans);
      if (sticky || i == input.length()) break;
      i += unicode ? Character.charCount(input.codePointAt(i)) : 1;
    }
    return null;
  }

  private boolean take(char c) {
    if (pos >= source.length() || source.charAt(pos) != c) return false;
    pos++;
    return true;
  }

  private Node alternatives() {
    List<Node> choices = new ArrayList<>();
    do {
      List<Node> terms = new ArrayList<>();
      while (pos < source.length() && source.charAt(pos) != ')' && source.charAt(pos) != '|') {
        int before = groups;
        Node node = atom();
        int min, max;
        if (take('*')) {
          min = 0;
          max = Integer.MAX_VALUE;
        } else if (take('+')) {
          min = 1;
          max = Integer.MAX_VALUE;
        } else if (take('?')) {
          min = 0;
          max = 1;
        } else if (pos < source.length() && source.charAt(pos) == '{') {
          Matcher m = RegExpSyntax.COUNT.matcher(source).region(pos, source.length());
          if (!m.lookingAt()) {
            terms.add(node);
            continue;
          }
          min = (int) Double.parseDouble(m.group(1));
          max =
              m.group(2) == null
                  ? min
                  : m.group(2).isEmpty() ? Integer.MAX_VALUE : (int) Double.parseDouble(m.group(2));
          pos = m.end();
        } else {
          terms.add(node);
          continue;
        }
        boolean greedy = !take('?');
        int after = groups;
        terms.add((s, x, d, k) -> repeat(node, s, x, d, k, min, max, greedy, before, after));
      }
      choices.add((s, x, d, k) -> sequence(terms, d == 1 ? 0 : terms.size() - 1, s, x, d, k));
    } while (take('|'));
    return (s, x, d, k) -> {
      for (Node node : choices) {
        State result = node.run(s, x, d, k);
        if (result != null) return result;
      }
      return null;
    };
  }

  private State sequence(List<Node> terms, int index, String s, State x, int d, Next k) {
    if (index < 0 || index >= terms.size()) return k.apply(x);
    owner.tick();
    return terms.get(index).run(s, x, d, y -> sequence(terms, index + d, s, y, d, k));
  }

  private State repeat(
      Node node,
      String s,
      State x,
      int d,
      Next k,
      int min,
      int max,
      boolean greedy,
      int before,
      int after) {
    owner.tick();
    if (node instanceof Unit unit) return unit.runMany(s, x, d, k, min, max, greedy);
    if (max == 0) return k.apply(x);
    if (!greedy && min == 0) {
      State result = k.apply(x);
      if (result != null) return result;
    }
    State initial = x;
    if (before != after) {
      int[] slots = x.spans.clone();
      Arrays.fill(slots, 2 * (before + 1), 2 * (after + 1), -1);
      initial = new State(x.at, slots);
    }
    State result =
        node.run(
            s,
            initial,
            d,
            y ->
                min == 0 && y.at == x.at
                    ? null
                    : repeat(
                        node, s, y, d, k, Math.max(0, min - 1), max - 1, greedy, before, after));
    return result == null && min == 0 && greedy ? k.apply(x) : result;
  }

  private Node group() {
    boolean capture = true, assertion = false, negative = false, behind = false;
    String name = null;
    int oldFlags = flags;
    if (take('?')) {
      if (pos < source.length() && "ims-".indexOf(source.charAt(pos)) >= 0) {
        boolean add = true;
        while (pos < source.length() && source.charAt(pos) != ':') {
          char flag = source.charAt(pos++);
          if (flag == '-') {
            add = false;
            continue;
          }
          int bit =
              switch (flag) {
                case 'i' -> Pattern.CASE_INSENSITIVE;
                case 's' -> Pattern.DOTALL;
                case 'm' -> Pattern.MULTILINE;
                default -> throw new IllegalArgumentException();
              };
          flags = add ? flags | bit : flags & ~bit;
        }
        insensitive = (flags & Pattern.CASE_INSENSITIVE) != 0;
      }
      capture = false;
      if (!take(':')) {
        behind = take('<');
        if (take('=')) assertion = true;
        else if (take('!')) assertion = negative = true;
        else if (behind) {
          int end = source.indexOf('>', pos);
          name = RegExpSyntax.groupName(source, pos, end);
          capture = true;
          pos = end + 1;
        } else throw new IllegalArgumentException();
      }
    }
    int index = capture ? ++groups : 0;
    if (name != null) named.computeIfAbsent(name, t -> new ArrayList<>()).add(index);
    Node content = alternatives();
    flags = oldFlags;
    insensitive = (flags & Pattern.CASE_INSENSITIVE) != 0;
    if (!take(')')) throw new IllegalArgumentException();
    if (assertion) {
      int direction = behind ? -1 : 1;
      boolean invert = negative;
      return (s, x, d, k) -> {
        State result = content.run(s, x, direction, ACCEPT);
        if (invert) return result == null ? k.apply(x) : null;
        return result == null ? null : k.apply(result.move(x.at));
      };
    }
    if (!capture) return content;
    return (s, x, d, k) -> content.run(s, x, d, y -> k.apply(y.capture(index, x.at)));
  }

  private Node reference(int number, String name) {
    boolean fold = insensitive;
    return (s, x, d, k) -> {
      int n = number;
      if (name != null)
        for (int i : named.getOrDefault(name, List.of()))
          if (x.spans[i * 2] >= 0) {
            n = i;
            break;
          }
      if (n == 0 || x.spans[2 * n] < 0) return k.apply(x);
      int begin = x.spans[2 * n], length = x.spans[2 * n + 1] - begin;
      int at = d > 0 ? x.at : x.at - length;
      owner.charge(length);
      if (unicode
          && at >= 0
          && at + length < s.length()
          && at + length > 0
          && Character.isSurrogatePair(s.charAt(at + length - 1), s.charAt(at + length)))
        return null;
      if (!s.regionMatches(fold, at, s, begin, length)) return null;
      return k.apply(x.move(x.at + d * length));
    };
  }

  private Node atom() {
    if (take('(')) return group();
    int start = pos;
    char c = source.charAt(pos++);
    if (c == '[') {
      while (pos < source.length()) {
        if (take(']')) break;
        if (take('\\') && pos == source.length()) throw new IllegalArgumentException();
        pos++;
      }
    } else if (c == '\\') {
      char e = source.charAt(pos++);
      if (e == 'k' && source.contains("(?<") && take('<')) {
        int end = source.indexOf('>', pos);
        String name = RegExpSyntax.groupName(source, pos, end);
        pos = end + 1;
        return reference(0, name);
      }
      if (e >= '1' && e <= '9') {
        int n = e - '0';
        while (pos < source.length() && Character.isDigit(source.charAt(pos)) && n <= count)
          n = n * 10 + source.charAt(pos++) - '0';
        if (n <= count) return reference(n, null);
        throw new IllegalArgumentException();
      }
      if (unicode && (e == 'p' || e == 'P' || e == 'u') && take('{'))
        pos = source.indexOf('}', pos) + 1;
      else if (e == 'u') pos += 4;
      else if (e == 'x') pos += 2;
      else if (e == 'c') pos++;
    } else if (unicode
        && Character.isHighSurrogate(c)
        && pos < source.length()
        && Character.isLowSurrogate(source.charAt(pos))) pos++;
    if (pos > source.length() || pos <= start) throw new IllegalArgumentException();
    String raw = source.substring(start, pos);
    if (raw.equals(".")) return new Unit(null, (flags & Pattern.DOTALL) != 0);
    Pattern p = Pattern.compile(RegExpCompiler.translate(regex, raw, unicode, insensitive), flags);
    if (c == '^' || c == '$' || raw.matches("\\\\[bBAzZ]")) {
      return (s, x, d, k) ->
          p.matcher(s)
                  .region(x.at, s.length())
                  .useTransparentBounds(true)
                  .useAnchoringBounds(false)
                  .lookingAt()
              ? k.apply(x)
              : null;
    }
    return new Unit(p, false);
  }

  private int advance(String s, int at, int dir) {
    return at
        + dir
            * (unicode
                ? Character.charCount(dir > 0 ? s.codePointAt(at) : s.codePointBefore(at))
                : 1);
  }

  private final class Unit implements Node {
    final Pattern pattern;
    final boolean all;

    Unit(Pattern pattern, boolean all) {
      this.pattern = pattern;
      this.all = all;
    }

    int consume(String s, int at, int d) {
      if (d > 0 ? at == s.length() : at == 0) return -1;
      int end = advance(s, at, d);
      int low = Math.min(at, end), high = Math.max(at, end);
      if (pattern == null) return all || "\n\r\u2028\u2029".indexOf(s.charAt(low)) < 0 ? end : -1;
      return pattern.matcher(s.substring(low, high)).matches() ? end : -1;
    }

    public State run(String s, State x, int d, Next k) {
      int end = consume(s, x.at, d);
      return end < 0 ? null : k.apply(x.move(end));
    }

    // Single-character repetitions need no capture snapshots or recursive stack.
    State runMany(String s, State x, int d, Next k, int min, int max, boolean greedy) {
      int n = 0, at = x.at;
      while (n < max) {
        owner.tick();
        if (!greedy && n >= min) {
          State result = k.apply(x.move(at));
          if (result != null) return result;
        }
        int end = consume(s, at, d);
        if (end < 0) return greedy ? backtrack(s, x, d, k, min, n, at) : null;
        at = end;
        n++;
      }
      return greedy ? backtrack(s, x, d, k, min, n, at) : k.apply(x.move(at));
    }

    private State backtrack(String s, State x, int d, Next k, int min, int n, int at) {
      while (n >= min) {
        owner.tick();
        State result = k.apply(x.move(at));
        if (result != null || n == min) return result;
        at = advance(s, at, -d);
        n--;
      }
      return null;
    }
  }
}
