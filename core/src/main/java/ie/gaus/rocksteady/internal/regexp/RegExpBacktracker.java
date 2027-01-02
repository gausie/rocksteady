package ie.gaus.rocksteady.internal.regexp;

import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import java.util.*;
import java.util.regex.*;

/// The matcher for all patterns without the v flag. A successful assertion keeps its captures, but
/// does not consume the outer input. Positions are UTF-16 offsets. Lookbehind visits terms in
/// reverse order.
///
/// The parser makes a tree of terms. The compiler then links each term to the node that follows it,
/// so a match is a chain of calls with no continuation objects. Captures and loop counters are the
/// mutable state of one match. A node that changes them puts them back if the rest of the match
/// fails. java.util.regex decides only the uncommon single-character atoms.
///
/// Steps: one for each start position that the search tries and one for each term that a sequence
/// tries. Also one for each repetition, and the length of each back reference. The search skips
/// start positions where the first character cannot match, or where the text that each match
/// contains cannot be. These cost no steps.
final class RegExpBacktracker {
  private final RuntimeRealm owner;
  private final String source;
  private final boolean unicode;
  private boolean insensitive;
  private int flags;
  private RegExp regex;
  private int pos, groups, loops;
  private final int count;
  private final Map<String, List<Integer>> named = new LinkedHashMap<>();
  private final Node root;
  // Where a match can start, judged from the pattern's text, so that find skips the rest.
  private final int anchor;
  // A literal that each match starts with, or a test for its first character.
  private final String prefix;
  private final CharClass first;
  // Literal text that each match contains, or null. It starts from needleMin to needleMax
  // characters after the start of the match. Thus find skips the positions before the next
  // occurrence of the text less needleMax.
  private final String needle;
  private final int needleMin, needleMax;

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
    Disjunction tree = alternatives();
    this.regex = null;
    if (pos != source.length() || count != groups) throw new IllegalArgumentException();
    root = tree.compile(1, new Accept());
    anchor = anchor(source, (flags & Pattern.MULTILINE) != 0);
    Term head = anchor == ANYWHERE ? tree.head() : null;
    prefix = head instanceof Literal lit ? lit.text : null;
    CharClass set = anchor != ANYWHERE || prefix != null ? null : tree.first();
    first = set == null ? null : set.prepare();
    int[] offsets = new int[2];
    needle = anchor != ANYWHERE || prefix != null ? null : tree.needle(offsets);
    needleMin = offsets[0];
    needleMax = offsets[1];
  }

  // A width of a term with no upper bound.
  private static final int UNBOUNDED = Integer.MAX_VALUE;

  private static int plus(int a, int b) {
    return a == UNBOUNDED || b == UNBOUNDED || (long) a + b >= UNBOUNDED ? UNBOUNDED : a + b;
  }

  private static int times(int a, int b) {
    if (a == 0 || b == 0) return 0;
    return a == UNBOUNDED || b == UNBOUNDED || (long) a * b >= UNBOUNDED ? UNBOUNDED : a * b;
  }

  static final int ANYWHERE = 0, INPUT_START = 1, LINE_START = 2;

  // INPUT_START or LINE_START when every match begins at a ^ outside any alternative. Not for
  // the v flag, whose nested classes this scan does not follow.
  static int anchor(String source, boolean multiline) {
    if (!source.startsWith("^") || alternatives(source)) return ANYWHERE;
    return multiline ? LINE_START : INPUT_START;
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

  // The first position from i where a match could start, or -1. The skipped positions cost no
  // steps, because the first term would fail at each of them.
  private int candidate(String input, int i) {
    switch (anchor) {
      case INPUT_START:
        return i == 0 ? 0 : -1;
      case LINE_START:
        for (; i <= input.length(); i++) if (i == 0 || terminator(input.charAt(i - 1))) return i;
        return -1;
      default:
        if (prefix != null) return input.indexOf(prefix, i);
        if (needle != null) {
          int at = input.indexOf(needle, i + needleMin);
          if (at < 0) return -1;
          i = Math.max(i, at - needleMax);
        }
        if (first == null) return i;
        for (int n = input.length(); i < n; ) {
          int c = input.charAt(i);
          if (unicode && Character.isHighSurrogate((char) c)) c = input.codePointAt(i);
          if (first.has(c)) return i;
          i += Character.charCount(c);
        }
        return -1;
    }
  }

  static boolean terminator(char c) {
    return c == '\n' || c == '\r' || c == '\u2028' || c == '\u2029';
  }

  void names(Map<String, String> output) {
    named.forEach((name, indices) -> indices.forEach(n -> output.put(n.toString(), name)));
  }

  // The state of the last match, for the next one. A match that throws does not give it back.
  private Run spare;

  MatchResult find(String input, int start, boolean sticky) {
    Run run = spare;
    if (run == null) run = new Run(owner, count, groups, loops);
    spare = null;
    run.s = input;
    for (int i = start; i <= input.length(); ) {
      if (!sticky && (i = candidate(input, i)) < 0) break;
      owner.tick();
      if (root.match(run, i)) {
        int[] spans = run.spans.clone();
        spans[0] = i;
        spans[1] = run.end;
        Arrays.fill(run.spans, -1);
        run.top = 0;
        spare = run;
        return new Result(input, spans);
      }
      if (sticky || i == input.length()) break;
      i += unicode ? Character.charCount(input.codePointAt(i)) : 1;
    }
    spare = run;
    return null;
  }

  // ---------------------------------------------------------------- parser

  private boolean take(char c) {
    if (pos >= source.length() || source.charAt(pos) != c) return false;
    pos++;
    return true;
  }

  private Disjunction alternatives() {
    List<List<Term>> choices = new ArrayList<>();
    do {
      List<Term> terms = new ArrayList<>();
      while (pos < source.length() && source.charAt(pos) != ')' && source.charAt(pos) != '|') {
        int before = groups;
        Term term = atom();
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
            terms.add(term);
            continue;
          }
          min = (int) Double.parseDouble(m.group(1));
          max =
              m.group(2) == null
                  ? min
                  : m.group(2).isEmpty() ? Integer.MAX_VALUE : (int) Double.parseDouble(m.group(2));
          pos = m.end();
        } else {
          terms.add(term);
          continue;
        }
        boolean greedy = !take('?');
        terms.add(new Repeat(term, min, max, greedy, before, groups, loops++));
      }
      choices.add(terms);
    } while (take('|'));
    return new Disjunction(choices);
  }

  private Term group() {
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
    int before = groups;
    int index = capture ? ++groups : 0;
    if (name != null) named.computeIfAbsent(name, t -> new ArrayList<>()).add(index);
    Disjunction content = alternatives();
    flags = oldFlags;
    insensitive = (flags & Pattern.CASE_INSENSITIVE) != 0;
    if (!take(')')) throw new IllegalArgumentException();
    if (assertion) return new Look(content, behind, negative, before, groups);
    return new Group(index, content);
  }

  private Term atom() {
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
        return new Reference(0, name, insensitive);
      }
      if (e >= '1' && e <= '9') {
        int n = e - '0';
        while (pos < source.length() && Character.isDigit(source.charAt(pos)) && n <= count)
          n = n * 10 + source.charAt(pos++) - '0';
        if (n <= count) return new Reference(n, null, insensitive);
        if (unicode) throw new IllegalArgumentException();
        // Annex B: a number above the group count is an octal escape, or a literal 8 or 9.
        pos = start + 2;
        return literal(e >= '8' ? e : octal(e), start);
      }
      if (e == '0' && !unicode && pos < source.length() && octalDigit(source.charAt(pos)))
        return literal(octal(e), start);
      if (unicode && e == 'u' && take('{')) {
        int end = source.indexOf('}', pos);
        int value = hex(pos, end - pos);
        if (value < 0) throw new IllegalArgumentException();
        pos = end + 1;
        return literal(value, start);
      }
      if (e == 'u' || e == 'x') {
        int digits = e == 'u' ? 4 : 2;
        int value = hex(pos, digits);
        // Annex B: without the u flag, an incomplete escape is the letter itself.
        if (value < 0) {
          if (unicode) throw new IllegalArgumentException();
          return literal(e, start);
        }
        pos += digits;
        if (unicode
            && e == 'u'
            && Character.isHighSurrogate((char) value)
            && source.startsWith("\\u", pos)) {
          int low = hex(pos + 2, 4);
          if (low >= 0 && Character.isLowSurrogate((char) low)) {
            value = Character.toCodePoint((char) value, (char) low);
            pos += 6;
          }
        }
        return literal(value, start);
      }
      if (e == 'c') {
        char control = pos < source.length() ? source.charAt(pos) : 0;
        if (control >= 'A' && control <= 'Z' || control >= 'a' && control <= 'z') {
          pos++;
          return literal(control % 32, start);
        }
        if (unicode) throw new IllegalArgumentException();
        // Annex B: the backslash is a literal, and the c is the next atom.
        pos = start + 1;
        return literal('\\', start);
      }
      if (unicode && (e == 'p' || e == 'P') && take('{')) pos = source.indexOf('}', pos) + 1;
    } else if (unicode
        && Character.isHighSurrogate(c)
        && pos < source.length()
        && Character.isLowSurrogate(source.charAt(pos))) pos++;
    if (pos > source.length() || pos <= start) throw new IllegalArgumentException();
    String raw = source.substring(start, pos);
    boolean multiline = (flags & Pattern.MULTILINE) != 0;
    switch (raw) {
      case "^":
        return new Anchor(multiline ? Anchor.LINE_START : Anchor.INPUT_START, false);
      case "$":
        return new Anchor(multiline ? Anchor.LINE_END : Anchor.INPUT_END, false);
      case "\\b", "\\B":
        return new Anchor(
            raw.equals("\\b") ? Anchor.BOUNDARY : Anchor.INSIDE, unicode && insensitive);
      default:
    }
    // With the u flag, \A, \z and \Z are the buffer boundaries. Without it, they are letters.
    if (unicode && raw.length() == 2 && c == '\\' && "AzZ".indexOf(raw.charAt(1)) >= 0)
      return new Anchor(
          switch (raw.charAt(1)) {
            case 'A' -> Anchor.INPUT_START;
            case 'z' -> Anchor.INPUT_END;
            default -> Anchor.BUFFER_END;
          },
          false);
    CharClass known = CharClass.known(raw, unicode, insensitive, (flags & Pattern.DOTALL) != 0);
    if (known instanceof CharClass.Single single) return literal(single.c, start);
    return known != null ? new Atom(known) : lookup(raw);
  }

  private Term lookup(String raw) {
    Pattern p = Pattern.compile(RegExpCompiler.translate(regex, raw, unicode, insensitive), flags);
    return new Atom(new CharClass.Lookup(p));
  }

  // The term for one character that the pattern gives from start to pos.
  private Term literal(int c, int start) {
    if (insensitive && (c >= 128 || Character.isLetter(c)))
      return lookup(source.substring(start, pos));
    var single = new CharClass.Single(c);
    // A surrogate in a literal must not match half of a pair, so it stays apart from the others.
    if (c >= Character.MIN_SUPPLEMENTARY_CODE_POINT || Character.isSurrogate((char) c))
      return new Atom(single);
    return new Literal(String.valueOf((char) c), single);
  }

  private static boolean octalDigit(char c) {
    return c >= '0' && c <= '7';
  }

  // Reads the octal escape that starts with first, as LegacyOctalEscapeSequence does.
  private int octal(char first) {
    int value = first - '0';
    for (int j = 0; j < 2 && value < 32 && pos < source.length(); j++) {
      char d = source.charAt(pos);
      if (!octalDigit(d)) break;
      value = value * 8 + d - '0';
      pos++;
    }
    return value;
  }

  // The value of the hexadecimal digits at from, or -1.
  private int hex(int from, int digits) {
    if (digits <= 0 || from + digits > source.length()) return -1;
    int value = 0;
    for (int i = from; i < from + digits; i++) {
      int h = Character.digit(source.charAt(i), 16);
      if (h < 0 || value > 0x10ffff) return -1;
      value = value * 16 + h;
    }
    return value > 0x10ffff ? -1 : value;
  }

  // ---------------------------------------------------------------- terms

  private abstract class Term {
    // Makes the nodes of this term for the given direction, linked to next.
    abstract Node compile(int dir, Node next);

    // A test that the first character of each match of this term passes, or null.
    CharClass first() {
      return null;
    }

    // The fewest and the most UTF-16 units that a match of this term consumes.
    abstract int min();

    abstract int max();
  }

  private final class Disjunction extends Term {
    final List<List<Term>> choices;

    Disjunction(List<List<Term>> choices) {
      this.choices = choices;
    }

    // The literal text that each match starts with, else the first term that consumes input
    // when there is one choice, else null. Assertions do not consume, so this skips them.
    Term head() {
      if (choices.size() != 1) return null;
      List<Term> terms = choices.getFirst();
      int i = lead(terms);
      if (i == terms.size()) return null;
      if (!(terms.get(i) instanceof Literal lit)) return terms.get(i);
      StringBuilder text = new StringBuilder();
      for (; i < terms.size() && terms.get(i) instanceof Literal next; i++) text.append(next.text);
      return new Literal(text.toString(), lit.single);
    }

    private static int lead(List<Term> terms) {
      int i = 0;
      while (i < terms.size() && (terms.get(i) instanceof Anchor || terms.get(i) instanceof Look))
        i++;
      return i;
    }

    // The longest run of literals in the one choice whose offset from the start of a match has an
    // upper bound. The offsets go to offsets. Null if there is no such run.
    String needle(int[] offsets) {
      if (choices.size() != 1) return null;
      String best = null;
      int lo = 0, hi = 0;
      List<Term> terms = choices.getFirst();
      for (int i = 0; i < terms.size() && hi != UNBOUNDED; ) {
        if (!(terms.get(i) instanceof Literal)) {
          lo = plus(lo, terms.get(i).min());
          hi = plus(hi, terms.get(i).max());
          i++;
          continue;
        }
        StringBuilder text = new StringBuilder();
        for (; i < terms.size() && terms.get(i) instanceof Literal lit; i++) text.append(lit.text);
        if (best == null || text.length() > best.length()) {
          best = text.toString();
          offsets[0] = lo;
          offsets[1] = hi;
        }
        lo = plus(lo, text.length());
        hi = plus(hi, text.length());
      }
      return best;
    }

    @Override
    int min() {
      int least = UNBOUNDED;
      for (List<Term> terms : choices) {
        int sum = 0;
        for (Term term : terms) sum = plus(sum, term.min());
        least = Math.min(least, sum);
      }
      return least;
    }

    @Override
    int max() {
      int most = 0;
      for (List<Term> terms : choices) {
        int sum = 0;
        for (Term term : terms) sum = plus(sum, term.max());
        most = Math.max(most, sum);
      }
      return most;
    }

    @Override
    CharClass first() {
      List<CharClass> sets = new ArrayList<>();
      for (List<Term> terms : choices) {
        int i = lead(terms);
        CharClass set = i < terms.size() ? terms.get(i).first() : null;
        if (set == null) return null;
        sets.add(set);
      }
      return sets.size() == 1 ? sets.getFirst() : CharClass.union(sets);
    }

    @Override
    Node compile(int dir, Node next) {
      if (choices.size() == 1 && !choices.getFirst().isEmpty())
        return sequence(choices.getFirst(), dir, next);
      Node[] nodes = new Node[choices.size()];
      for (int i = 0; i < nodes.length; i++) nodes[i] = sequence(choices.get(i), dir, next);
      return new Alternatives(nodes);
    }

    // Each term in a sequence costs a step as the sequence tries it.
    private Node sequence(List<Term> terms, int dir, Node next) {
      if (dir > 0) {
        for (int i = terms.size() - 1; i >= 0; i--) {
          int j = i;
          // A run of literals becomes one node that charges one step for each literal it tries.
          while (j > 0 && terms.get(j) instanceof Literal && terms.get(j - 1) instanceof Literal)
            j--;
          if (j < i) {
            StringBuilder text = new StringBuilder();
            for (int k = j; k <= i; k++) text.append(((Literal) terms.get(k)).text);
            next = new Text(text.toString(), next);
            i = j;
            continue;
          }
          next = terms.get(i).compile(dir, next);
          next.steps++;
        }
      } else {
        for (Term term : terms) {
          next = term.compile(dir, next);
          next.steps++;
        }
      }
      return next;
    }
  }

  private final class Atom extends Term {
    final CharClass set;

    Atom(CharClass set) {
      this.set = set;
    }

    @Override
    Node compile(int dir, Node next) {
      return new Char(set, dir, next);
    }

    // With the u flag, one character can be a surrogate pair.
    @Override
    int min() {
      return 1;
    }

    @Override
    int max() {
      return unicode ? 2 : 1;
    }

    @Override
    CharClass first() {
      return set;
    }
  }

  // One character that matches itself. Sequences join runs of them.
  private final class Literal extends Term {
    final String text;
    final CharClass.Single single;

    Literal(String text, CharClass.Single single) {
      this.text = text;
      this.single = single;
    }

    @Override
    Node compile(int dir, Node next) {
      return new Char(single, dir, next);
    }

    @Override
    int min() {
      return text.length();
    }

    @Override
    int max() {
      return text.length();
    }

    @Override
    CharClass first() {
      return single;
    }
  }

  private final class Anchor extends Term {
    static final int INPUT_START = 0, LINE_START = 1, INPUT_END = 2, LINE_END = 3;
    static final int BOUNDARY = 4, INSIDE = 5, BUFFER_END = 6;
    final int kind;
    final boolean fold;

    Anchor(int kind, boolean fold) {
      this.kind = kind;
      this.fold = fold;
    }

    @Override
    Node compile(int dir, Node next) {
      return new Assert(kind, fold, next);
    }

    @Override
    int min() {
      return 0;
    }

    @Override
    int max() {
      return 0;
    }
  }

  private final class Reference extends Term {
    final int number;
    final String name;
    final boolean fold;

    Reference(int number, String name, boolean fold) {
      this.number = number;
      this.name = name;
      this.fold = fold;
    }

    @Override
    Node compile(int dir, Node next) {
      int[] numbers =
          name == null
              ? new int[] {number}
              : named.getOrDefault(name, List.of()).stream().mapToInt(i -> i).toArray();
      return new Back(numbers, fold, dir, next);
    }

    @Override
    int min() {
      return 0;
    }

    @Override
    int max() {
      return UNBOUNDED;
    }
  }

  private final class Group extends Term {
    final int index;
    final Disjunction content;

    Group(int index, Disjunction content) {
      this.index = index;
      this.content = content;
    }

    @Override
    Node compile(int dir, Node next) {
      if (index == 0) return content.compile(dir, next);
      return new Open(index, content.compile(dir, new Close(index, next)));
    }

    @Override
    CharClass first() {
      return content.first();
    }

    @Override
    int min() {
      return content.min();
    }

    @Override
    int max() {
      return content.max();
    }
  }

  private final class Look extends Term {
    final Disjunction content;
    final boolean behind, negative;
    final int from, to;

    Look(Disjunction content, boolean behind, boolean negative, int from, int to) {
      this.content = content;
      this.behind = behind;
      this.negative = negative;
      this.from = from;
      this.to = to;
    }

    @Override
    Node compile(int dir, Node next) {
      return new Around(content.compile(behind ? -1 : 1, new Accept()), negative, from, to, next);
    }

    @Override
    int min() {
      return 0;
    }

    @Override
    int max() {
      return 0;
    }
  }

  private final class Repeat extends Term {
    final Term body;
    final int min, max, before, after, id;
    final boolean greedy;

    Repeat(Term body, int min, int max, boolean greedy, int before, int after, int id) {
      this.body = body;
      this.min = min;
      this.max = max;
      this.greedy = greedy;
      this.before = before;
      this.after = after;
      this.id = id;
    }

    @Override
    Node compile(int dir, Node next) {
      if (body instanceof Atom || body instanceof Literal) {
        Char unit = (Char) body.compile(dir, null);
        return new Many(unit, min, max, greedy, next);
      }
      Loop loop = new Loop(min, max, greedy, before, after, id, next);
      loop.body = body.compile(dir, new Tail(loop));
      return loop;
    }

    @Override
    CharClass first() {
      return min > 0 ? body.first() : null;
    }

    @Override
    int min() {
      return times(min, body.min());
    }

    @Override
    int max() {
      return max == Integer.MAX_VALUE ? (body.max() == 0 ? 0 : UNBOUNDED) : times(max, body.max());
    }
  }

  // ---------------------------------------------------------------- nodes

  // The state of one match. Matches share the nodes, so the nodes keep nothing of their own.
  private static final class Run {
    final RuntimeRealm owner;
    String s;
    final int[] spans, opened, done, started;
    int[] saved = new int[16];
    int top, end;

    Run(RuntimeRealm owner, int count, int groups, int loops) {
      this.owner = owner;
      spans = new int[2 * (count + 1)];
      Arrays.fill(spans, -1);
      opened = new int[groups + 1];
      done = new int[loops];
      started = new int[loops];
    }

    // Keeps the captures of groups after..to, and returns the mark that restore needs.
    int save(int after, int to) {
      int mark = top, from = 2 * (after + 1), length = 2 * (to - after);
      if (top + length > saved.length) saved = Arrays.copyOf(saved, (top + length) * 2);
      System.arraycopy(spans, from, saved, top, length);
      top += length;
      return mark;
    }

    void restore(int mark, int after) {
      System.arraycopy(saved, mark, spans, 2 * (after + 1), top - mark);
      top = mark;
    }
  }

  private abstract static class Node {
    Node next;
    // Steps to charge as the match enters this node.
    int steps;

    Node(Node next) {
      this.next = next;
    }

    // Whether this node and the nodes after it match from at. A failure leaves run as it was.
    abstract boolean match(Run run, int at);

    final void enter(Run run) {
      if (steps != 0) run.owner.charge(steps);
    }
  }

  private static final class Accept extends Node {
    Accept() {
      super(null);
    }

    @Override
    boolean match(Run run, int at) {
      enter(run);
      run.end = at;
      return true;
    }
  }

  private static final class Alternatives extends Node {
    final Node[] choices;

    Alternatives(Node[] choices) {
      super(null);
      this.choices = choices;
    }

    @Override
    boolean match(Run run, int at) {
      enter(run);
      for (Node choice : choices) if (choice.match(run, at)) return true;
      return false;
    }
  }

  private final class Char extends Node {
    final CharClass set;
    final int dir;

    Char(CharClass set, int dir, Node next) {
      super(next);
      this.set = set.prepare();
      this.dir = dir;
    }

    // The position after one character that matches, or -1.
    int consume(String s, int at) {
      if (dir > 0) {
        if (at >= s.length()) return -1;
        char c = s.charAt(at);
        if (unicode && Character.isHighSurrogate(c) && at + 1 < s.length()) {
          char low = s.charAt(at + 1);
          if (Character.isLowSurrogate(low))
            return set.test(Character.toCodePoint(c, low)) ? at + 2 : -1;
        }
        return set.has(c) ? at + 1 : -1;
      }
      if (at <= 0) return -1;
      char c = s.charAt(at - 1);
      if (unicode && Character.isLowSurrogate(c) && at > 1) {
        char high = s.charAt(at - 2);
        if (Character.isHighSurrogate(high))
          return set.test(Character.toCodePoint(high, c)) ? at - 2 : -1;
      }
      return set.has(c) ? at - 1 : -1;
    }

    // The position one character back from at, against the direction of this node.
    int back(String s, int at) {
      if (!unicode) return at - dir;
      return at - dir * Character.charCount(dir > 0 ? s.codePointBefore(at) : s.codePointAt(at));
    }

    @Override
    boolean match(Run run, int at) {
      enter(run);
      int end = consume(run.s, at);
      return end >= 0 && next.match(run, end);
    }
  }

  // Literal characters in a forward sequence. Each one costs the step of its own term, up to the
  // first that fails.
  private static final class Text extends Node {
    final String text;

    Text(String text, Node next) {
      super(next);
      this.text = text;
    }

    @Override
    boolean match(Run run, int at) {
      enter(run);
      String s = run.s;
      int n = text.length(), room = s.length() - at;
      int i = 0;
      while (i < n && i < room && s.charAt(at + i) == text.charAt(i)) i++;
      run.owner.charge(i == n ? n : i + 1);
      return i == n && next.match(run, at + n);
    }
  }

  private static final class Assert extends Node {
    final int kind;
    final boolean fold;

    Assert(int kind, boolean fold, Node next) {
      super(next);
      this.kind = kind;
      this.fold = fold;
    }

    private boolean word(String s, int i) {
      if (i < 0 || i >= s.length()) return false;
      char c = s.charAt(i);
      if (c < 128)
        return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '_';
      return fold && (c == '\u017f' || c == '\u212a');
    }

    // The end of the input, or a line terminator sequence just before it.
    private static boolean bufferEnd(String s, int at) {
      int rest = s.length() - at;
      if (rest == 0) return true;
      if (rest == 2) return s.charAt(at) == '\r' && s.charAt(at + 1) == '\n';
      return rest == 1 && terminator(s.charAt(at));
    }

    @Override
    boolean match(Run run, int at) {
      enter(run);
      String s = run.s;
      boolean ok =
          switch (kind) {
            case Anchor.INPUT_START -> at == 0;
            case Anchor.LINE_START -> at == 0 || terminator(s.charAt(at - 1));
            case Anchor.INPUT_END -> at == s.length();
            case Anchor.LINE_END -> at == s.length() || terminator(s.charAt(at));
            case Anchor.BOUNDARY -> word(s, at - 1) != word(s, at);
            case Anchor.INSIDE -> word(s, at - 1) == word(s, at);
            default -> bufferEnd(s, at);
          };
      return ok && next.match(run, at);
    }
  }

  private final class Back extends Node {
    final int[] numbers;
    final boolean fold;
    final int dir;

    Back(int[] numbers, boolean fold, int dir, Node next) {
      super(next);
      this.numbers = numbers;
      this.fold = fold;
      this.dir = dir;
    }

    @Override
    boolean match(Run run, int at) {
      enter(run);
      int[] spans = run.spans;
      int n = 0;
      // Of duplicate names, only the group that took part can have a value.
      for (int i : numbers)
        if (spans[2 * i] >= 0) {
          n = i;
          break;
        }
      if (n == 0) return next.match(run, at);
      String s = run.s;
      int begin = spans[2 * n], length = spans[2 * n + 1] - begin;
      int from = dir > 0 ? at : at - length;
      owner.charge(length);
      if (unicode
          && from >= 0
          && from + length < s.length()
          && from + length > 0
          && Character.isSurrogatePair(s.charAt(from + length - 1), s.charAt(from + length)))
        return false;
      if (!s.regionMatches(fold, from, s, begin, length)) return false;
      return next.match(run, at + dir * length);
    }
  }

  private static final class Open extends Node {
    final int index;

    Open(int index, Node next) {
      super(next);
      this.index = index;
    }

    @Override
    boolean match(Run run, int at) {
      enter(run);
      int old = run.opened[index];
      run.opened[index] = at;
      if (next.match(run, at)) return true;
      run.opened[index] = old;
      return false;
    }
  }

  private static final class Close extends Node {
    final int index;

    Close(int index, Node next) {
      super(next);
      this.index = index;
    }

    @Override
    boolean match(Run run, int at) {
      enter(run);
      int[] spans = run.spans;
      int start = run.opened[index], a = spans[2 * index], b = spans[2 * index + 1];
      spans[2 * index] = Math.min(start, at);
      spans[2 * index + 1] = Math.max(start, at);
      if (next.match(run, at)) return true;
      spans[2 * index] = a;
      spans[2 * index + 1] = b;
      return false;
    }
  }

  private static final class Around extends Node {
    final Node content;
    final boolean negative;
    final int from, to;

    Around(Node content, boolean negative, int from, int to, Node next) {
      super(next);
      this.content = content;
      this.negative = negative;
      this.from = from;
      this.to = to;
    }

    @Override
    boolean match(Run run, int at) {
      enter(run);
      int mark = run.save(from, to), kept = run.top;
      boolean found = content.match(run, at);
      // The content is atomic: no backtrack can enter it again, so drop what it saved.
      run.top = kept;
      if (negative) {
        if (found) {
          run.restore(mark, from);
          return false;
        }
        run.top = mark;
        return next.match(run, at);
      }
      if (found && next.match(run, at)) return true;
      run.restore(mark, from);
      return false;
    }
  }

  private static final class Loop extends Node {
    Node body;
    final int min, max, before, after, id;
    final boolean greedy;

    Loop(int min, int max, boolean greedy, int before, int after, int id, Node next) {
      super(next);
      this.min = min;
      this.max = max;
      this.greedy = greedy;
      this.before = before;
      this.after = after;
      this.id = id;
    }

    @Override
    boolean match(Run run, int at) {
      enter(run);
      int done = run.done[id], started = run.started[id];
      run.done[id] = 0;
      if (iterate(run, at)) return true;
      run.done[id] = done;
      run.started[id] = started;
      return false;
    }

    boolean iterate(Run run, int at) {
      run.owner.tick();
      int done = run.done[id];
      int least = Math.max(0, min - done);
      if (max != Integer.MAX_VALUE && done >= max) return next.match(run, at);
      if (!greedy && least == 0 && next.match(run, at)) return true;
      int started = run.started[id];
      int mark = before == after ? run.top : run.save(before, after);
      if (before != after) Arrays.fill(run.spans, 2 * (before + 1), 2 * (after + 1), -1);
      run.started[id] = at;
      run.done[id] = done + 1;
      if (body.match(run, at)) return true;
      run.done[id] = done;
      run.started[id] = started;
      if (before != after) run.restore(mark, before);
      return least == 0 && greedy && next.match(run, at);
    }

    // An iteration that may be the last one must not match the empty string.
    boolean tail(Run run, int at) {
      if (min < run.done[id] && at == run.started[id]) return false;
      return iterate(run, at);
    }
  }

  private static final class Tail extends Node {
    final Loop loop;

    Tail(Loop loop) {
      super(null);
      this.loop = loop;
    }

    @Override
    boolean match(Run run, int at) {
      return loop.tail(run, at);
    }
  }

  // A repetition of one character needs no captures or recursion of its own.
  private static final class Many extends Node {
    final Char unit;
    final int min, max;
    final boolean greedy;

    Many(Char unit, int min, int max, boolean greedy, Node next) {
      super(next);
      this.unit = unit;
      this.min = min;
      this.max = max;
      this.greedy = greedy;
    }

    @Override
    boolean match(Run run, int at) {
      enter(run);
      RuntimeRealm owner = run.owner;
      String s = run.s;
      owner.tick();
      int n = 0, pos = at;
      if (!greedy) {
        for (; n < max; n++) {
          owner.tick();
          if (n >= min && next.match(run, pos)) return true;
          int end = unit.consume(s, pos);
          if (end < 0) return false;
          pos = end;
        }
        return next.match(run, pos);
      }
      // One step for each character that the loop tries, as if the loop charged each try.
      for (int end; n < max && (end = unit.consume(s, pos)) >= 0; n++) pos = end;
      owner.charge(n < max ? n + 1 : n);
      while (n >= min) {
        owner.tick();
        if (next.match(run, pos)) return true;
        if (n == min) return false;
        pos = unit.back(s, pos);
        n--;
      }
      return false;
    }
  }
}
