package scriptajav;

import java.util.*;
import java.util.regex.*;

final class Compiler {
  enum Op {
    TEMPLATE,
    IMPORT,
    SUPER,
    NEW_TARGET,
    REGEXP,
    REBIND,
    PULL,
    APPEND,
    SPREAD,
    ITER,
    STEP,
    REST,
    ITER_READY,
    CLOSE,
    PROPERTY_KEY,
    COERCE,
    COPY,
    VALUE,
    GET,
    RESOLVE,
    SET,
    INIT,
    LOCALS,
    READ_LOCAL,
    WRITE_LOCAL,
    ENTER,
    LEAVE,
    CLASS,
    FUNCTION,
    NAME,
    CALL,
    EVAL,
    CONSTRUCT,
    TRY,
    THROW,
    RESOURCE,
    DISPOSE,
    COMPLETE,
    RESUME,
    YIELD,
    RETURN,
    RESULT,
    SAVE_ENV,
    EXIT_LOOP,
    KEYS,
    NEXT_KEY,
    DELETE,
    JUMP,
    OPTIONAL,
    PRESENT,
    TRUE,
    MOVE,
    TYPE_NAME,
    FALSE,
    ADD,
    LESS,
    PRIVATE_IN,
    BINARY,
    UPDATE,
    UNARY,
    ARRAY,
    OBJECT,
    GETTER,
    SETTER,
    DEFINE,
    PUT,
    THIS,
    PROTO,
    PROPERTY
  }

  record Handler(int catcher, String name, int cleanup, int end) {}

  record Instruction(Op op, int dest, int left, int right, Object data, int offset) {}

  record Binding(boolean constant, Code function) {}

  record Code(
      List<String> params,
      boolean generator,
      boolean async,
      boolean usesArguments,
      boolean arrow,
      boolean classInitializer,
      boolean legacyForTests,
      Set<String> vars,
      int registers,
      List<Instruction> instructions,
      SourceSpan span) {
    Code withSpan(SourceSpan span) {
      return new Code(
          params,
          generator,
          async,
          usesArguments,
          arrow,
          classInitializer,
          legacyForTests,
          vars,
          registers,
          instructions,
          span);
    }
  }

  record SourceSpan(String source, int start, int end) {
    String text() {
      return source.substring(start, end);
    }

    @Override
    public String toString() {
      return start + ".." + end;
    }
  }

  private int lastEnd;

  private record Loop(int env, int step, int tryDepth, List<Integer> exits) {}

  static class Builder {
    boolean classInitializer, method, derivedConstructor, nonSimple, formal, noIn;
    Map<String, Loop> labels;
    List<String> pendingLabels;
    Loop iteration;

    List<Instruction> instructions = new ArrayList<>();
    int registers;
    Loop loop;
    int tryDepth;
    boolean generator, async, usesArguments, arrow, topArrow, awaitRestricted;
    final Deque<Set<String>> varScopes = new ArrayDeque<>();
    final Set<String> vars = new HashSet<>();
    boolean exportingVars;

    int alloc() {
      return registers++;
    }
  }

  private static final Set<String> COMPOUND =
      Set.of(
          "&&=", "||=", "??=", "+=", "-=", "**=", "*=", "/=", "%=", "<<=", ">>=", ">>>=", "|=",
          "&=", "^=");
  private static final Pattern TOKEN =
      Pattern.compile(
          "[.][.][.]|[a-zA-Z_$][a-zA-Z_$0-9]*|(?:0[xX][0-9a-fA-F](?:_?[0-9a-fA-F])*+|0[bB][01](?:_?[01])*+|0[oO][0-7](?:_?[0-7])*+|0|[1-9](?:_?[0-9])*+)n|0[xX][0-9a-fA-F](?:_?[0-9a-fA-F])*+|0[bB][01](?:_?[01])*+|0[oO][0-7](?:_?[0-7])*+|(?:[0-9](?:_?[0-9])*+(?:\\.(?:[0-9](?:_?[0-9])*+)?)?|\\.[0-9](?:_?[0-9])*+)(?:[Ee][+-]?[0-9](?:_?[0-9])*+)?|[+][+]|--|>>>=?|>>=?|<<=?|[*][*]=?|[+*/%&|^-]=|&&=?|[|][|]=?|[?][?]=?|[~&|^]|[?][.](?![0-9])|[?]|=>|===?|!==?|<=|>=|\\[|\\]|[@:(){}.,;=+*/%<>!-]");
  private static final Set<String> RESERVED =
      Set.of(
          ("break case catch class const continue debugger default delete do else enum export"
               + " extends false finally for function if import in instanceof let new null return"
               + " super switch this throw true try typeof var void while with yield await")
              .split(" "));
  private final Matcher lexer;
  private final String source;
  private int end, pos, depth;
  private String token;
  private final Builder scriptBuilder = new Builder();
  private Builder builder = scriptBuilder;
  private boolean testDynamic;
  private Builder legacyBody;
  boolean directFunctionEval, allowSuperCall, allowSuperProperty;
  private Map<String, Binding> scope;

  private final boolean ts;
  boolean moduleSyntax, dynamicImport;

  Compiler(String source) {
    this(source, false);
  }

  Compiler(String source, boolean ts) {
    this(source, ts, false);
  }

  Compiler(String source, boolean ts, boolean legacyForTests) {
    if (legacyForTests) legacyBody = builder;
    this.ts = ts;
    this.source = source;
    lexer = TOKEN.matcher(source);
    advance();
  }

  private Engine.Error syntax(String message) {
    return new Engine.Error("SyntaxError", message + " at offset " + pos);
  }

  // Use only for a recognized production with a definite lexical or early error.
  // General token expectations and implementation limits stay unattributed.
  private Engine.Error early(String rule) {
    return new Engine.Error("SyntaxError", rule + " at offset " + pos, Engine.Error.Origin.EARLY);
  }

  private boolean lineBefore, leadingHtmlComment;
  private String decoded;

  private static boolean terminator(char c) {
    return c == '\r' || c == '\n' || c == 0x2028 || c == 0x2029;
  }

  private int hex(int count) {
    int value = 0;
    for (int i = 0; i < count; i++) {
      if (end >= source.length()) throw syntax("Incomplete escape");
      char digit = source.charAt(end++);
      int n = Character.digit(digit, 16);
      if (n < 0 || digit > 127) throw early("Invalid hexadecimal digit");
      value = value * 16 + n;
    }
    return value;
  }

  private String scanString(char quote) {
    return scanString(quote, false);
  }

  private String scanString(char quote, boolean tagged) {
    boolean invalid = false;
    var out = new StringBuilder();
    end++;
    while (end < source.length()) {
      char c = source.charAt(end++);
      if (c == quote) return invalid ? null : out.toString();
      if (quote == 96) {
        if (c == '$' && source.startsWith("{", end)) {
          end++;
          return invalid ? null : out.toString();
        }
        if (c == 13) {
          if (end < source.length() && source.charAt(end) == 10) end++;
          out.append((char) 10);
          continue;
        }
        if (c == 10) {
          out.append(c);
          continue;
        }
      }
      if (c == '\r' || c == '\n') break;
      if (c != '\\') {
        out.append(c);
        continue;
      }
      if (end == source.length()) break;
      char escape = source.charAt(end++);
      if (terminator(escape)) {
        if (escape == '\r' && end < source.length() && source.charAt(end) == '\n') end++;
        continue;
      }
      int resume = end;
      try {
        switch (escape) {
          case 'b' -> out.append('\b');
          case 't' -> out.append('\t');
          case 'n' -> out.append('\n');
          case 'v' -> out.append((char) 11);
          case 'f' -> out.append('\f');
          case 'r' -> out.append('\r');
          case 'x' -> out.append((char) hex(2));
          case 'u' -> {
            if (!source.startsWith("{", end)) {
              out.append((char) hex(4));
              break;
            }
            end++;
            int start = end, cp = 0;
            while (end < source.length() && source.charAt(end) != '}') {
              cp = cp * 16 + hex(1);
              if (cp > Character.MAX_CODE_POINT) throw early("Invalid Unicode code point");
            }
            if (end == start || end == source.length()) throw early("Incomplete Unicode escape");
            end++;
            out.appendCodePoint(cp);
          }
          default -> {
            if (escape >= '0' && escape <= '9') {
              boolean decimal = end < source.length() && Character.isDigit(source.charAt(end));
              if (builder != legacyBody && (escape != '0' || decimal))
                throw early("Legacy numeric escape");
              if (escape < '8') {
                int octal = escape - '0';
                for (int i = 1; i < 3 && octal < 32 && end < source.length(); i++) {
                  char next = source.charAt(end);
                  if (next < '0' || next > '7') break;
                  octal = octal * 8 + next - '0';
                  end++;
                }
                out.append((char) octal);
                break;
              }
            }
            out.append(escape);
          }
        }
      } catch (Engine.Error error) {
        if (!tagged) throw error;
        invalid = true;
        end = resume;
      }
    }
    throw early("Unterminated string");
  }

  static boolean idStart(int c) {
    // Unicode 17 DerivedCoreProperties.txt ID_Start delta from Java 25.
    return c == '$'
        || c == '_'
        || c != 0x2e2f
            && (Character.isUnicodeIdentifierStart(c)
                || c >= 0x88f
                    && (c == 0x88f
                        || c == 0xc5c
                        || c == 0xcdc
                        || c >= 0xa7ce && c <= 0xa7cf
                        || c == 0xa7d2
                        || c == 0xa7d4
                        || c == 0xa7f1
                        || c >= 0x10940 && c <= 0x10959
                        || c >= 0x10ec5 && c <= 0x10ec7
                        || c >= 0x11db0 && c <= 0x11ddb
                        || c >= 0x16ea0 && c <= 0x16eb8
                        || c >= 0x16ebb && c <= 0x16ed3
                        || c >= 0x16ff2 && c <= 0x16ff6
                        || c >= 0x187f8 && c <= 0x187ff
                        || c >= 0x18d09 && c <= 0x18d1e
                        || c >= 0x18d80 && c <= 0x18df2
                        || c >= 0x1e6c0 && c <= 0x1e6de
                        || c >= 0x1e6e0 && c <= 0x1e6e2
                        || c >= 0x1e6e4 && c <= 0x1e6e5
                        || c >= 0x1e6e7 && c <= 0x1e6ed
                        || c >= 0x1e6f0 && c <= 0x1e6f4
                        || c >= 0x1e6fe && c <= 0x1e6ff
                        || c >= 0x2b73a && c <= 0x2b73f
                        || c >= 0x2cea2 && c <= 0x2cead
                        || c >= 0x323b0 && c <= 0x33479));
  }

  static boolean idPart(int c) {
    return idStart(c)
        || c != 0x2e2f
            && Character.isUnicodeIdentifierPart(c)
            && !Character.isIdentifierIgnorable(c)
        || c >= 0x1acf
            && (c >= 0x1acf && c <= 0x1add
                || c >= 0x1ae0 && c <= 0x1aeb
                || c >= 0x200c && c <= 0x200d
                || c >= 0x10efa && c <= 0x10efb
                || c >= 0x11b60 && c <= 0x11b67
                || c >= 0x11de0 && c <= 0x11de9
                || c == 0x1e6e3
                || c == 0x1e6e6
                || c >= 0x1e6ee && c <= 0x1e6ef
                || c == 0x1e6f5);
  }

  private static boolean identifier(String text) {
    return !text.isEmpty() && idStart(text.codePointAt(0));
  }

  private String scanId() {
    boolean first = true;
    var result = new StringBuilder();
    if (source.charAt(end) == '#') {
      result.append('#');
      end++;
    }
    while (end < source.length()) {
      int cp = source.codePointAt(end);
      if (cp == '\\') {
        end++;
        if (end >= source.length() || source.charAt(end++) != 'u')
          throw early("Invalid identifier escape");
        if (end < source.length() && source.charAt(end) == '{') {
          end++;
          cp = 0;
          int start = end;
          while (end < source.length() && source.charAt(end) != '}') {
            cp = cp * 16 + hex(1);
            if (cp > 0x10ffff) throw early("Invalid identifier escape");
          }
          if (start == end || end >= source.length()) throw early("Invalid identifier escape");
          end++;
        } else cp = hex(4);
        if (first ? !idStart(cp) : !idPart(cp)) throw early("Invalid escaped identifier");
      } else {
        if (first ? !idStart(cp) : !idPart(cp)) break;
        end += Character.charCount(cp);
      }
      first = false;
      result.appendCodePoint(cp);
    }
    if (first) throw early("Missing private identifier after #");
    return result.toString();
  }

  private String advance() {
    lastEnd = end;
    String old = token;
    lineBefore = false;
    decoded = null;
    while (true) {
      pos = end;
      if (end == source.length()) {
        token = "";
        return old;
      }
      char c = source.charAt(end);
      if (c == 96) {
        token = "`";
        end++;
        return old;
      }
      if (c == '\'' || c == '"') {
        decoded = scanString(c);
        token = source.substring(pos, end);
        return old;
      }
      if (c == 0xfeff
          || Character.isSpaceChar(c)
          || c == '\n'
          || c == '\r'
          || c == '\t'
          || c == 11
          || c == '\f') {
        lineBefore |= terminator(c);
        end++;
        continue;
      }
      boolean html =
          c == '<' && source.startsWith("<!--", end)
              || c == '-' && (lineBefore || lastEnd == 0) && source.startsWith("-->", end);
      if (html) {
        if (dependencies != null) throw early("HTML comment in module");
        if (lastEnd == 0) leadingHtmlComment = true;
      }
      if (html || source.startsWith("//", end) || end == 0 && source.startsWith("#!")) {
        end += 2;
        while (end < source.length() && !terminator(source.charAt(end))) end++;
        continue;
      }
      if (source.startsWith("/*", end)) {
        int stop = source.indexOf("*/", end + 2);
        if (stop < 0) throw early("Unterminated comment");
        while (end < stop) lineBefore |= terminator(source.charAt(end++));
        end += 2;
        continue;
      }
      if (c == '#' || c == '\\' || c > 127 && idStart(source.codePointAt(end))) {
        token = scanId();
        return old;
      }
      if (c == 0x2e2f || c == 0x180e) throw early("Invalid source character");
      if (!lexer.region(pos, source.length()).lookingAt()) throw syntax("Unexpected character");
      token = lexer.group();
      if (token.indexOf('_') >= 0 && !identifier(token)) {
        if (token.startsWith("0_")) throw early("Invalid numeric separator");
        token = token.replace("_", "");
      }
      end = lexer.end();
      if (!token.isEmpty()
          && (Character.isDigit(token.charAt(0))
              || token.charAt(0) == '.'
                  && token.length() > 1
                  && Character.isDigit(token.charAt(1)))) {
        if (end < source.length()
            && (idStart(source.codePointAt(end))
                || source.charAt(end) == 92
                || Character.isDigit(source.charAt(end))))
          throw early("Identifier or digit immediately after number");
        if (builder != legacyBody
            && token.length() > 1
            && token.charAt(0) == '0'
            && Character.isDigit(token.charAt(1))) throw early("Invalid leading zero");
      }
      if (end < source.length()
          && identifier(token)
          && (source.charAt(end) == 92
              || source.charAt(end) > 127 && idPart(source.codePointAt(end)))) {
        end = pos;
        token = scanId();
      }
      return old;
    }
  }

  // Type-only syntax consumes original tokens and never emits instructions.
  // Speculation must restore positions, decoded strings and line breaks.
  private boolean probe(java.util.function.BooleanSupplier test) {
    int start = pos, stop = end, nesting = depth, priorEnd = lastEnd;
    String t = token, value = decoded;
    boolean line = lineBefore;
    try {
      return test.getAsBoolean();
    } catch (Engine.Error ignored) {
      return false;
    } finally {
      pos = start;
      end = stop;
      lastEnd = priorEnd;
      token = t;
      decoded = value;
      lineBefore = line;
      depth = nesting;
    }
  }

  private void group() {
    enter();
    String close =
        switch (advance()) {
          case "(" -> ")";
          case "[" -> "]";
          case "{" -> "}";
          case "<" -> ">";
          default -> throw syntax("Expected type group");
        };
    while (!token.equals(close)) {
      if (close.equals(">") && token.startsWith(">")) {
        end = pos + 1;
        advance();
        depth--;
        return;
      }
      if (token.isEmpty() || Set.of(")", "]", "}").contains(token)) throw syntax("Unclosed type");
      if (Set.of("(", "[", "{", "<").contains(token)) group();
      else advance();
    }
    advance();
    depth--;
  }

  private void type() {
    enter();
    if (token.equals("|") || token.equals("&")) advance();
    do {
      while (Set.of("keyof", "typeof", "readonly", "unique", "infer").contains(token)) advance();
      if (token.equals("<")) group();
      if (token.equals("(")) {
        group();
        if (take("=>")) type();
      } else if (token.equals("[") || token.equals("{")) group();
      else {
        take("-");
        if (decoded == null && !token.matches("[a-zA-Z_$0-9][a-zA-Z_$0-9.]*"))
          throw syntax("Expected type");
        advance();
        while (take(".")) name();
        if (token.equals("<")
            && probe(
                () -> {
                  group();
                  return true;
                })) group();
      }
      while (token.equals("[") && !lineBefore) group();
    } while (take("|") || take("&"));
    depth--;
  }

  private void annotation() {
    if (ts && take(":")) type();
  }

  private void parameterType() {
    if (ts) {
      take("?");
      annotation();
    }
  }

  private boolean typeDeclaration() {
    if (!ts) return false;
    if (token.equals("enum")) throw syntax("Enums require transformation");
    if (!Set.of("type", "interface").contains(token)
        || !probe(
            () -> {
              advance();
              name();
              return true;
            })) return false;
    boolean alias = advance().equals("type");
    name();
    if (token.equals("<")) group();
    if (alias) {
      need("=");
      type();
      endItem();
    } else {
      if (take("extends")) {
        do {
          type();
        } while (take(","));
      }
      if (!token.equals("{")) throw syntax("Expected interface body");
      group();
      take(";");
    }
    return true;
  }

  private boolean typedArrow() {
    if (!Set.of("(", "async").contains(token) && !(ts && token.equals("<"))) {
      if (!identifier(token)) return false;
      int i = end;
      while (i < source.length() && (source.charAt(i) == ' ' || source.charAt(i) == '\t')) i++;
      if (!source.startsWith("/*", i)) return false;
      return probe(
          () -> {
            advance();
            return !lineBefore && token.equals("=>");
          });
    }
    return probe(
        () -> {
          if (take("async") && identifier(token)) {
            if (lineBefore) return false;
            advance();
            return !lineBefore && token.equals("=>");
          }
          if (token.equals("<")) group();
          if (!token.equals("(")) return false;
          bindingGroup();
          annotation();
          return !lineBefore && token.equals("=>");
        });
  }

  private boolean take(String s) {
    if (!token.equals(s)) return false;
    if (end - pos != s.length() && RESERVED.contains(s) && !source.startsWith(s, pos))
      throw early("Escaped keyword");
    advance();
    return true;
  }

  private void need(String s) {
    if (!take(s)) throw syntax("Expected " + s);
  }

  private boolean reserved(String id) {
    return switch (id) {
      case "yield" -> builder != legacyBody || builder.generator;
      case "await" -> builder.async || builder.awaitRestricted || dependencies != null;
      case "let",
          "static",
          "implements",
          "interface",
          "package",
          "private",
          "protected",
          "public" ->
          builder != legacyBody;
      default -> RESERVED.contains(id);
    };
  }

  private String name() {
    if (identifier(token) && reserved(token)) throw early("Reserved identifier " + token);
    if (!identifier(token)) throw syntax("Expected identifier");
    return advance();
  }

  private static final boolean SPECIALIZE = !Boolean.getBoolean("scriptajav.generic");

  private int emit(Op op, int dest, int left, int right, Object data) {
    if (SPECIALIZE && op == Op.BINARY)
      op =
          switch ((String) data) {
            case "+" -> Op.ADD;
            case "<" -> Op.LESS;
            default -> op;
          };
    if (builder != legacyBody && op == Op.SET && ("eval".equals(data) || "arguments".equals(data)))
      throw early("Restricted assignment");
    if ((op == Op.GET || op == Op.SET) && "arguments".equals(data)) {
      if (builder.classInitializer) throw early("Arguments in class initializer");
      builder.usesArguments = true;
    }
    builder.instructions.add(new Instruction(op, dest, left, right, data, pos));
    return dest;
  }

  private int value(Object v) {
    return emit(Op.VALUE, builder.alloc(), 0, 0, v);
  }

  private int mark() {
    return builder.instructions.size();
  }

  private void patch(int i, Object data) {
    var x = builder.instructions.get(i);
    builder.instructions.set(i, new Instruction(x.op, x.dest, x.left, x.right, data, x.offset));
  }

  record Dependency(
      String source,
      Map<String, String> imports,
      boolean star,
      boolean deferred,
      String type,
      String namespace,
      boolean sourcePhase) {
    Dependency(
        String source,
        Map<String, String> imports,
        boolean star,
        boolean deferred,
        String type,
        String namespace) {
      this(source, imports, star, deferred, type, namespace, false);
    }

    Dependency(
        String source, Map<String, String> imports, boolean star, boolean deferred, String type) {
      this(source, imports, star, deferred, type, null);
    }
  }

  private String importAttributes() {
    if (!take("with")) return null;
    need("{");
    Set<String> seen = new HashSet<>();
    String type = null;
    while (!take("}")) {
      if (decoded == null && !identifier(token)) throw early("Invalid import attribute key");
      String key = decoded == null ? token : decoded;
      advance();
      if (!seen.add(key)) throw early("Duplicate import attribute " + key);
      need(":");
      if (decoded == null) throw early("Import attribute requires a string");
      if (key.equals("type")) type = decoded;
      advance();
      if (!take(",")) {
        need("}");
        break;
      }
    }
    return type;
  }

  record ModuleCode(Code code, List<Dependency> dependencies, Map<String, String> exports) {}

  private List<Dependency> dependencies;
  private Map<String, String> exports;

  ModuleCode module() {
    if (leadingHtmlComment) throw early("HTML comment in module");
    builder.async = true;
    dependencies = new ArrayList<>();
    exports = new LinkedHashMap<>();
    Code code = compile();
    return new ModuleCode(code, List.copyOf(dependencies), Map.copyOf(exports));
  }

  private void export(String external, String local) {
    if (exports.putIfAbsent(external, local) != null) throw early("Duplicate export " + external);
  }

  private void endItem() {
    if (!take(";") && !lineBefore && !token.isEmpty()) {
      if (dependencies != null
          && (token.equals(",")
              || decoded != null
              || identifier(token)
              || Character.isDigit(token.charAt(0)))) throw early("Missing module item separator");
      throw syntax("Expected ;");
    }
  }

  private boolean importExpression() {
    return token.equals("import")
        && probe(
            () -> {
              advance();
              return token.equals("(") || token.equals(".");
            });
  }

  private boolean moduleWord(String word) {
    if (!token.equals(word)) return false;
    if (!source.startsWith(word, pos)) throw early("Escaped module keyword");
    advance();
    return true;
  }

  private String moduleName() {
    if (decoded == null) {
      if (!identifier(token)) throw syntax("Expected module name");
      return advance();
    }
    String value = decoded;
    if (value.codePoints().anyMatch(ch -> ch >= 0xd800 && ch <= 0xdfff))
      throw early("Unpaired surrogate in module name");
    advance();
    return value;
  }

  private void importItem() {
    boolean erased =
        ts
            && token.equals("type")
            && probe(
                () -> {
                  advance();
                  return !token.equals("from");
                });
    if (erased) advance();
    boolean sourcePhase =
        token.equals("source")
            && probe(
                () -> {
                  advance();
                  if (!identifier(token)) return false;
                  advance();
                  return token.equals("from");
                });
    if (sourcePhase) moduleWord("source");
    boolean deferred =
        token.equals("defer")
            && probe(
                () -> {
                  advance();
                  return token.equals("*");
                });
    if (deferred) {
      if (!source.startsWith("defer", pos)) throw early("Escaped defer keyword");
      advance();
    }
    String namespace = null;
    Map<String, String> names = new LinkedHashMap<>();
    if (decoded == null) {
      boolean primary = !token.equals("*") && !token.equals("{");
      if (primary) names.put(name(), "default");
      if (primary && !take(",")) {
        // The default binding is the entire import clause.
      } else if (take("*")) {
        if (!moduleWord("as")) throw early("Missing namespace alias");
        namespace = name();
        if (names.putIfAbsent(namespace, "*") != null) throw early("Duplicate import");
      } else if (take("{")) {
        while (!take("}")) {
          if (ts
              && token.equals("type")
              && probe(
                  () -> {
                    advance();
                    return !Set.of("as", ",", "}").contains(token);
                  })) {
            advance();
            name();
            if (moduleWord("as")) name();
            if (!take(",")) {
              need("}");
              break;
            }
            continue;
          }
          boolean literal = decoded != null;
          String external = moduleName();
          boolean alias = moduleWord("as");
          if (!alias && (literal || reserved(external)))
            throw early("Import requires a local binding");
          String local = alias ? name() : external;
          if (names.putIfAbsent(local, external) != null) throw early("Duplicate import");
          if (!take(",")) {
            need("}");
            break;
          }
        }
      } else throw early("Invalid import clause");
      if (!moduleWord("from")) throw syntax("Missing module source");
    }
    if (decoded == null) throw syntax("Expected module specifier");
    String spec = decoded;
    advance();
    String type = importAttributes();
    if (!erased) {
      if (names.containsKey("eval") || names.containsKey("arguments"))
        throw early("Restricted import binding");
      dependencies.add(
          new Dependency(spec, Map.copyOf(names), false, deferred, type, namespace, sourcePhase));
    }
    endItem();
  }

  private void exportItem() {
    if (take("*")) {
      String alias = moduleWord("as") ? moduleName() : null;
      if (!moduleWord("from")) throw early("Missing module source");
      if (decoded == null) throw syntax("Expected module specifier");
      String spec = decoded;
      advance();
      String type = importAttributes();
      if (alias == null) dependencies.add(new Dependency(spec, Map.of(), true, false, type));
      else {
        String local = "@namespace:" + alias;
        export(alias, local);
        dependencies.add(new Dependency(spec, Map.of(local, "*"), false, false, type, local));
      }
      endItem();
      return;
    }
    if (decoded != null) throw early("Unexpected string after export");
    if (typeDeclaration()) return;
    if (ts && take("type")) {
      if (!token.equals("{")) throw syntax("Expected type export");
      group();
      if (moduleWord("from")) {
        if (decoded == null) throw syntax("Expected module specifier");
        advance();
      }
      endItem();
      return;
    }
    if (take("{")) {
      Map<String, String> list = new LinkedHashMap<>();
      boolean needsSource = false;
      while (!take("}")) {
        needsSource |= decoded != null;
        String local = moduleName();
        String external = moduleWord("as") ? moduleName() : local;
        if (list.putIfAbsent(external, local) != null) throw early("Duplicate export");
        if (!take(",")) {
          need("}");
          break;
        }
      }
      if (moduleWord("from")) {
        if (decoded == null) throw syntax("Expected module specifier");
        Map<String, String> mapping = new LinkedHashMap<>();
        list.forEach(
            (external, local) -> {
              String key = "@export:" + external;
              mapping.put(key, local);
              export(external, key);
            });
        String spec = decoded;
        advance();
        dependencies.add(new Dependency(spec, mapping, false, false, importAttributes()));
      } else {
        if (needsSource) throw early("String export requires a module source");
        list.forEach(this::export);
      }
      endItem();
      return;
    }
    if (token.equals("default") && !source.startsWith(token, pos))
      throw early("Escaped default export");
    if (take("default")) {
      // Declaration exports retain their local live binding. An expression
      // instead initializes a distinct cell when the module body executes.
      boolean async = asyncFunction();
      if (token.equals("function") || async) {
        int start = pos;
        if (async) advance();
        need("function");
        boolean generator = take("*");
        String id = token.equals("(") ? "*default*" : name();
        declare(id, new Binding(false, function(generator, async, start)));
        export("default", id);
        if (!lineBefore && token.equals("("))
          throw early("Invocation after default function declaration");
      } else if (take("class")) {
        if (token.equals("{") || token.equals("extends")) {
          declare("*default*", new Binding(true, null));
          int cls = classBody(false);
          inferClassName("default");
          emit(Op.INIT, 0, cls, 0, "*default*");
          export("default", "*default*");
        } else {
          String id = token;
          classBody(true);
          export("default", id);
        }
      } else {
        declare("*default*", new Binding(true, null));
        int value = named("default");
        emit(Op.INIT, 0, value, 0, "*default*");
        export("default", "*default*");
        endItem();
      }
      return;
    }
    if (!Set.of("var", "const", "let", "function", "async", "class").contains(token))
      throw syntax("Unsupported export");
    if (token.equals("var")) {

      builder.exportingVars = true;
      statement(true);
      builder.exportingVars = false;
      return;
    }
    int count = scope.size();
    statement(true);
    if (scope.size() == count) throw syntax("Expected export declaration");
    for (String id : scope.keySet()) if (count-- <= 0) export(id, id);
  }

  private Set<String> enclosingPrivateNames = Set.of();

  void evalContext(Set<String> privateNames, boolean initializer) {
    enclosingPrivateNames = privateNames;
    builder.classInitializer = initializer;
  }

  private void usePrivate(String id) {
    if (!privateUses.isEmpty()) privateUses.peek().add(id);
    else if (!enclosingPrivateNames.contains(id)) throw early("Undeclared private name");
  }

  Code compile() {
    block(true);
    return finish(List.of());
  }

  // Keep addressable cells for captured and dynamic bindings. Otherwise the
  // function's parameters and top-level lexical bindings can live in its frame.
  @SuppressWarnings("unchecked")
  private void lowerLocals(List<String> params) {
    if (!params.isEmpty()
        && (params.getFirst().startsWith("@") || params.getFirst().startsWith("..."))) return;
    if (builder == root
        || builder.usesArguments && builder.arrow
        || builder.async
        || builder.generator
        || !builder.vars.isEmpty()) return;
    var code = builder.instructions;
    var bindings = (Map<String, Binding>) code.getFirst().data;
    for (var binding : bindings.values()) if (binding.function != null) return;
    for (int i = 1; i < code.size(); i++) {
      var ins = code.get(i);
      switch (ins.op) {
        case ENTER -> {
          if (!((Map<?, ?>) ins.data).isEmpty()) return;
        }
        case ITER, COERCE, EVAL, FUNCTION, CLASS, TRY, DELETE, TYPE_NAME, LEAVE -> {
          return;
        }
        default -> {}
      }
    }
    // Both backends execute the same control flow and pay the same instruction
    // budget. Generic mode retains its property lookups and environment cells.
    if (!SPECIALIZE) {
      compactLocals(params, bindings);
      return;
    }
    Map<String, Integer> locals = new HashMap<>();
    int base = builder.registers;
    for (String param : params) locals.put(param, builder.alloc());
    if (builder.usesArguments) locals.put("arguments", builder.alloc());
    for (String name : bindings.keySet()) locals.put(name, builder.alloc());
    code.set(0, new Instruction(Op.LOCALS, 0, base, 0, bindings, code.getFirst().offset));
    for (int i = 1; i < code.size(); i++) {
      var ins = code.get(i);
      if (!(ins.data instanceof String id)) continue;
      Integer slot = locals.get(id);
      if (slot == null) continue;
      var binding = bindings.get(id);
      Instruction replacement =
          switch (ins.op) {
            case GET ->
                new Instruction(
                    binding == null ? Op.MOVE : Op.READ_LOCAL, ins.dest, slot, 0, id, ins.offset);
            case INIT -> new Instruction(Op.MOVE, slot, ins.left, 0, id, ins.offset);
            case SET ->
                new Instruction(
                    binding == null ? Op.MOVE : Op.WRITE_LOCAL,
                    slot,
                    ins.left,
                    binding != null && binding.constant ? 1 : 0,
                    id,
                    ins.offset);
            default -> ins;
          };
      code.set(i, replacement);
    }
    compactLocals(params, bindings);
  }

  // These functions have one fixed lexical environment. Remap every branch
  // (including the end sentinel) when discarding scope and completion bookkeeping.
  private void compactLocals(List<String> params, Map<String, Binding> bindings) {
    var original = builder.instructions;
    int[] target = new int[original.size() + 1];
    List<Instruction> kept = new ArrayList<>(original.size());
    for (int pc = 0; pc < original.size(); pc++) {
      target[pc] = kept.size();
      var ins = original.get(pc);
      switch (ins.op) {
        case ENTER -> {
          if (pc == 0) kept.add(ins);
        }
        case RESOLVE -> {
          // Local references always exist. Preserve TDZ and const errors at PutValue.
          if (!params.contains(ins.data) && !bindings.containsKey(ins.data)) kept.add(ins);
        }
        case RESULT, SAVE_ENV -> {}
        case EXIT_LOOP -> kept.add(new Instruction(Op.JUMP, 0, 0, 0, ins.data, ins.offset));
        default -> kept.add(ins);
      }
    }
    target[original.size()] = kept.size();
    builder.instructions = kept;
    for (int i = 0; i < kept.size(); i++) {
      var ins = kept.get(i);
      switch (ins.op) {
        case FALSE, OPTIONAL, PRESENT, TRUE, JUMP, NEXT_KEY -> patch(i, target[(int) ins.data]);
        default -> {}
      }
    }
  }

  private Code finish(List<String> params) {
    lowerLocals(params);
    return new Code(
        List.copyOf(params),
        builder.generator,
        builder.async,
        builder.usesArguments,
        builder.arrow,
        builder.classInitializer,
        builder == legacyBody,
        Set.copyOf(builder.vars),
        builder.registers,
        List.copyOf(builder.instructions),
        null);
  }

  private void declare(String id, Binding binding) {
    if (builder != legacyBody && (id.equals("eval") || id.equals("arguments")))
      throw early("Restricted binding");
    var previous = scope.putIfAbsent(id, binding);
    if (previous == null) return;
    // Top-level function declarations are var-scoped in scripts and function bodies.
    if (previous.function != null
        && binding.function != null
        && builder.varScopes.size() == 1
        && (builder != scriptBuilder || dependencies == null)
        && (!builder.classInitializer || builder.arrow)) {
      scope.put(id, binding);
      return;
    }
    throw early("Duplicate binding " + id);
  }

  private record Cleanup(int index, int stack, boolean async) {}

  private boolean resourceStart(boolean loop) {
    if (!token.equals("using") && !token.equals("await")) return false;
    return probe(
        () -> {
          boolean async = take("await");
          if (async && lineBefore || !take("using") || lineBefore) return false;
          if (token.equals("{")) return true;
          if (token.equals("["))
            return probe(
                () -> {
                  advance();
                  return token.equals("]");
                });
          if (token.equals("in") || token.equals("instanceof")) return false;
          if (loop && !async && take("of")) return token.equals("=");
          return identifier(token);
        });
  }

  private boolean resourcePrefix() {
    boolean async = token.equals("await");
    if (async) {
      if (!builder.async || !source.startsWith("await", pos))
        throw early("Invalid await using declaration");
      advance();
    }
    if (!source.startsWith("using", pos)) throw early("Escaped using keyword");
    need("using");
    if (pattern()) throw early("Resource declaration requires a binding identifier");
    return async;
  }

  private Cleanup protectResource(int value, boolean async) {
    int stack = emit(Op.RESOURCE, builder.alloc(), value, 0, async);
    Cleanup cleanup = new Cleanup(mark(), stack, async);
    emit(Op.TRY, 0, 0, 1, null);
    builder.tryDepth++;
    return cleanup;
  }

  private void resourceList(boolean async, List<Cleanup> cleanups) {
    do {
      if (pattern()) throw early("Resource declaration requires a binding identifier");
      String id = name();
      declare(id, new Binding(true, null));
      if (!take("=")) throw early("Missing resource initializer");
      int v = named(id);
      cleanups.add(protectResource(v, async));
      emit(Op.INIT, 0, v, 0, id);
    } while (take(","));
  }

  private void finishResources(List<Cleanup> cleanups) {
    if (cleanups != null)
      for (Cleanup c : cleanups.reversed()) {
        emit(Op.COMPLETE, 0, 0, 0, null);
        int cleanup = mark();
        int v = emit(Op.DISPOSE, builder.alloc(), c.stack, 0, null);
        if (c.async) emit(Op.YIELD, builder.alloc(), v, 0, "await");
        emit(Op.RESUME, 0, 0, 0, null);
        patch(c.index, new Handler(-1, null, cleanup, mark()));
        builder.tryDepth--;
      }
  }

  private void block(boolean script) {
    var parent = scope;
    builder.varScopes.push(new HashSet<>());
    scope = new LinkedHashMap<>();
    int start = mark();
    boolean parameterBody = builder.nonSimple && builder.varScopes.size() == 1;
    emit(Op.ENTER, 0, parameterBody ? 1 : 0, 0, null);

    List<Cleanup> cleanups = null;
    boolean directives = start == 0 || parameterBody;
    while (!token.isEmpty() && !token.equals("}")) {
      if (typeDeclaration()) continue;
      if (script
          && dependencies == null
          && (token.equals("import") && !importExpression() || token.equals("export"))) {
        moduleSyntax = true;
        throw early("Module declaration in script");
      }
      if (script && dependencies != null) {
        if (!importExpression() && take("import")) {
          importItem();
          continue;
        }
        if (take("export")) {
          exportItem();
          continue;
        }
      }
      if (resourceStart(false)) {
        if (script && dependencies == null) throw early("Resource declaration at script top level");
        directives = false;
        boolean async = resourcePrefix();
        if (cleanups == null) cleanups = new ArrayList<>();
        resourceList(async, cleanups);
        if (!take(";") && !lineBefore && !token.equals("}") && !token.isEmpty())
          throw syntax("Expected ;");
        continue;
      }
      String first = token;
      if (directives
          && builder == legacyBody
          && (first.equals("'use strict'") || first.equals("\"use strict\""))
          && source.startsWith(";", end)) legacyBody = null;
      int before = mark();
      statement(true);
      directives =
          directives
              && (first.startsWith("'") || first.startsWith("\""))
              && mark() == before + (builder == scriptBuilder && dependencies == null ? 2 : 1);
      if (directives && (first.equals("'use strict'") || first.equals("\"use strict\""))) {
        if (builder == legacyBody) legacyBody = null;
        if (builder.nonSimple) throw early("Strict directive with non-simple parameters");
      }
    }
    if (script) {
      if (!token.isEmpty()) throw syntax("Unexpected }");
      if (dependencies != null) {
        Set<String> declared = new HashSet<>(scope.keySet());
        declared.addAll(builder.vars);
        for (Dependency d : dependencies)
          for (String local : d.imports.keySet())
            if (!declared.add(local)) throw early("Duplicate import " + local);
        for (String id : exports.values())
          if (!declared.contains(id)) throw early("Missing export binding " + id);
      }
    } else if (!take("}")) throw early("Unterminated block");
    finishResources(cleanups);
    for (String id : builder.varScopes.pop()) {
      Binding b = scope.get(id);
      if (b != null
          && (b.function == null || start != 0 && !parameterBody || script && dependencies != null))
        throw early("Conflicting var " + id);
    }
    if (parameterBody) {
      Map<?, ?> params = (Map<?, ?>) builder.instructions.getFirst().data;
      for (var binding : scope.entrySet())
        if (binding.getValue().function == null && params.containsKey(binding.getKey()))
          throw early("Parameter redeclared");
    }
    patch(start, Map.copyOf(scope));
    // Only nested blocks with lexical declarations allocate an environment.
    if (start != 0 && !scope.isEmpty()) emit(Op.LEAVE, 0, 0, 0, null);
    scope = parent;
  }

  record PrivateName(String id) {}

  private final Deque<Set<String>> privateUses = new ArrayDeque<>();

  private List<Integer> callArguments() {
    var args = new ArrayList<Integer>();
    if (!take(")")) {
      do {
        if (take("...")) args.add(emit(Op.SPREAD, builder.alloc(), expression(1), 0, null));
        else args.add(expression(1));
      } while (take(",") && !token.equals(")"));
      need(")");
    }
    return List.copyOf(args);
  }

  record Decorator(int function, int receiver) {}

  record ClassMethod(
      Object name,
      boolean isStatic,
      Op kind,
      Code code,
      List<Decorator> decorators,
      boolean accessor) {}

  private List<Decorator> decorators() {
    if (!token.equals("@")) return List.of();
    var list = new ArrayList<Decorator>();
    while (take("@")) {
      int fn, receiver = -1;
      if (take("(")) {
        fn = expression(1);
        need(")");
      } else {
        fn = emit(Op.GET, builder.alloc(), 0, 0, name());
        while (take(".")) {
          Object key;
          if (token.startsWith("#")) {
            usePrivate(token);
            key = new PrivateName(advance());
          } else {
            if (!identifier(token)) throw early("Expected decorator property");
            key = advance();
          }
          receiver = fn;
          fn = emit(Op.PROPERTY, builder.alloc(), receiver, 0, key);
        }
        if (take("(")) {
          var args = callArguments();
          fn = emit(Op.CALL, builder.alloc(), fn, receiver, args);
          receiver = -1;
        }
      }
      list.add(new Decorator(fn, receiver));
    }
    return list.reversed().stream().toList();
  }

  private int decoratedClass(boolean declaration) {
    var decorators = decorators();
    if (!take("class")) throw early("Expected decorated class");
    return classBody(declaration, decorators);
  }

  enum InferredName {
    FIELD
  }

  private void inferClassName(Object key) {
    ClassBody body = (ClassBody) builder.instructions.getLast().data;
    patch(
        mark() - 1,
        new ClassBody(
            null, key, body.constructor, body.methods, body.base, body.implicit, body.decorators));
  }

  record ClassBody(
      String name,
      Object inferredName,
      Code constructor,
      List<ClassMethod> methods,
      int base,
      boolean implicit,
      List<Decorator> decorators) {}

  private int classBody(boolean declaration) {
    return classBody(declaration, List.of());
  }

  private int classBody(boolean declaration, List<Decorator> decorators) {
    int classStart = lastEnd - 5;
    if (declaration && (token.equals("{") || token.equals("extends")))
      throw early("Missing class name");
    String id = (token.equals("{") || token.equals("extends")) && !declaration ? null : name();
    if (declaration) declare(id, new Binding(false, null));
    // The class name is in the temporal dead zone during heritage and computed keys.
    if (id != null) emit(Op.ENTER, 0, 0, 0, Map.of(id, new Binding(true, null)));
    if (ts && token.equals("<")) group();
    int base = take("extends") ? expression(13) : -1;
    if (ts && take("implements")) {
      do {
        type();
      } while (take(","));
    }
    if (!take("{")) throw early("Invalid class heritage or missing class body");
    var methods = new ArrayList<ClassMethod>();
    int privateScope = mark();
    emit(Op.ENTER, 0, 0, 0, null);
    privateUses.push(new HashSet<>());
    Map<String, Boolean> privateStatic = new HashMap<>();
    Map<String, Set<Op>> privateKeys = new HashMap<>();
    Code constructor = null;
    while (!take("}")) {
      if (take(";")) continue;
      var annotations = decorators();
      boolean isStatic =
          token.equals("static")
              && source.startsWith(token, pos)
              && probe(
                  () -> {
                    advance();
                    return !Set.of("(", "=", ";", "}").contains(token);
                  });
      if (isStatic) advance();
      if (isStatic && take("{")) {
        if (!annotations.isEmpty()) throw early("Decorated static block");
        Builder parent = builder;
        builder = new Builder();
        builder.classInitializer = true;
        builder.awaitRestricted = true;
        block(false);
        methods.add(new ClassMethod(null, true, Op.ENTER, finish(List.of()), List.of(), false));
        builder = parent;
        continue;
      }
      boolean accessor =
          token.equals("accessor")
              && source.startsWith("accessor", pos)
              && probe(
                  () -> {
                    advance();
                    return !lineBefore && !Set.of("(", "=", ";", "}").contains(token);
                  });
      if (accessor) advance();
      int methodStart = pos;
      boolean async = !accessor && methodAsync(), gen = take("*");
      Op kind = Op.DEFINE;
      if (!async
          && !accessor
          && !gen
          && source.startsWith(token, pos)
          && (token.equals("get") || token.equals("set"))
          && probe(
              () -> {
                advance();
                return !(lineBefore && token.equals("*"))
                    && !Set.of("(", "=", ";", "}").contains(token);
              })) kind = advance().equals("get") ? Op.GETTER : Op.SETTER;
      Object key;
      if (take("[")) {
        key = expression(1);
        need("]");
      } else if (token.startsWith("#")) {
        String idKey = advance();
        key = new PrivateName(idKey);
        Set<Op> used = privateKeys.computeIfAbsent(idKey, n -> new HashSet<>());
        Boolean previous = privateStatic.putIfAbsent(idKey, isStatic);
        if (previous != null && previous != isStatic
            || idKey.equals("#constructor")
            || !used.add(kind)
            || used.size() > 1 && used.contains(Op.DEFINE)) throw early("Duplicate private member");
      } else key = key();
      if (isStatic && key.equals("prototype")) throw early("Invalid static name");
      if (!token.equals("(") && !(ts && token.equals("<"))) {
        if (kind != Op.DEFINE || gen || async || key.equals("constructor"))
          throw early("Invalid field");
        annotation();
        Code init = null;
        if (take("=")) {
          Builder parent = builder;
          builder = new Builder();
          builder.classInitializer = true;
          emit(Op.ENTER, 0, 0, 0, Map.of());
          int val = named(InferredName.FIELD);
          emit(Op.RETURN, 0, val, 0, null);
          init = finish(List.of());
          builder = parent;
        }
        if (!take(";") && !lineBefore && !token.equals("}"))
          throw early("Missing class field separator");
        methods.add(new ClassMethod(key, isStatic, Op.INIT, init, annotations, accessor));
        continue;
      }
      if (accessor) throw early("Accessor requires a field");
      boolean constructorKey = !isStatic && key.equals("constructor");
      if (constructorKey && (gen || async || !annotations.isEmpty()))
        throw early("Invalid class constructor");
      Code code = function(gen, async, methodStart, true, constructorKey && base >= 0);
      if (kind == Op.GETTER && !code.params.isEmpty()
          || kind == Op.SETTER
              && (code.params.size() != 1 || code.params.getFirst().startsWith("...")))
        throw early("Invalid accessor arity");
      if (!isStatic && key.equals("constructor")) {
        if (constructor != null || kind != Op.DEFINE) throw early("Invalid class constructor");
        constructor = code;
      } else {
        if (isStatic && key.equals("prototype")) throw early("Invalid static property");
        methods.add(new ClassMethod(key, isStatic, kind, code, annotations, false));
      }
    }
    var privateBindings = new LinkedHashMap<String, Binding>();
    for (String key : privateKeys.keySet()) privateBindings.put(key, new Binding(true, null));
    patch(privateScope, Map.copyOf(privateBindings));
    var uses = privateUses.pop();
    uses.removeAll(privateKeys.keySet());
    if (!privateUses.isEmpty()) privateUses.peek().addAll(uses);
    else if (!enclosingPrivateNames.containsAll(uses)) throw early("Undeclared private name");
    boolean implicit = constructor == null;
    if (constructor == null)
      constructor =
          new Code(
              List.of(),
              false,
              false,
              false,
              false,
              false,
              false,
              Set.of(),
              0,
              List.of(new Instruction(Op.ENTER, 0, 0, 0, Map.of(), pos)),
              null);
    constructor = constructor.withSpan(new SourceSpan(source, Math.max(0, classStart), lastEnd));
    int result =
        emit(
            Op.CLASS,
            builder.alloc(),
            privateKeys.isEmpty() ? 0 : 1,
            0,
            new ClassBody(id, null, constructor, List.copyOf(methods), base, implicit, decorators));
    if (id != null) emit(Op.LEAVE, 0, 0, 0, null);
    if (declaration) emit(Op.INIT, 0, result, 0, id);
    return result;
  }

  // Read the initializer first, then emit bindings in source order.
  private void seek(int offset) {
    end = offset;
    advance();
  }

  private void skipTemplate() {
    enter();
    while (true) {
      end--;
      scanString((char) 96, true);
      boolean done = source.charAt(end - 1) == 96;
      advance();
      if (done) break;
      boolean operand = true;
      while (!token.equals("}")) {
        if (token.isEmpty()) throw syntax("Missing interpolation end");
        if (token.equals("`")) {
          skipTemplate();
          operand = false;
        } else if (Set.of("(", "[", "{").contains(token)) {
          bindingGroup();
          operand = false;
        } else if (operand && (token.equals("/") || token.equals("/="))) {
          scanRegex();
          operand = false;
        } else
          operand =
              Set.of("+", "-", "*", "/", "=", "?", ":", ",", "=>", "&&", "||").contains(advance());
      }
    }
    depth--;
  }

  private void bindingGroup() {
    enter();
    String close =
        switch (advance()) {
          case "[" -> "]";
          case "{" -> "}";
          default -> ")";
        };
    while (!take(close)) {
      if (token.isEmpty() || Set.of(")", "]", "}").contains(token))
        throw syntax("Missing " + close);
      if (token.equals("`")) skipTemplate();
      else if (Set.of("(", "[", "{").contains(token)) bindingGroup();
      else advance();
    }
    depth--;
  }

  private boolean pattern() {
    return token.equals("[") || token.equals("{");
  }

  record NamedFunction(String id, Code code) {}

  private int named(Object key) {
    boolean classExpression =
        token.equals("class")
            || token.equals("@")
            || token.equals("(")
                && probe(
                    () -> {
                      while (take("(")) {}
                      return token.equals("class") || token.equals("@");
                    });
    int start = mark();
    int result = expression(1);
    var last = builder.instructions.getLast();
    if (key != null
        && last.dest == result
        && (mark() == start + 1 || classExpression && last.op == Op.CLASS)
        && (last.op == Op.FUNCTION && last.data instanceof Code
            || last.op == Op.CLASS && ((ClassBody) last.data).name == null)) {
      if (last.op == Op.CLASS) inferClassName(key);
      else emit(Op.NAME, result, result, 0, key);
    }
    return result;
  }

  private int fallback(int input, String id) {
    if (!take("=")) return input;
    int result = emit(Op.MOVE, builder.alloc(), input, 0, null);
    int absent = emit(Op.BINARY, builder.alloc(), input, value(Engine.UNDEFINED), "===");
    int skip = mark();
    emit(Op.FALSE, 0, absent, 0, null);
    emit(Op.MOVE, result, named(id), 0, null);
    patch(skip, mark());
    return result;
  }

  private void bindValue(String id, int input, String mode) {
    switch (mode) {
      case "var" -> {
        if (builder != legacyBody && (id.equals("eval") || id.equals("arguments")))
          throw early("Restricted var binding");
        if (builder.exportingVars) export(id, id);
        builder.vars.add(id);
        for (var names : builder.varScopes) names.add(id);
        emit(Op.SET, 0, input, 0, id);
      }
      case "assign" -> emit(Op.SET, 0, input, 0, id);
      default -> {
        declare(id, new Binding(mode.equals("const"), null));
        emit(Op.INIT, 0, input, 0, id);
      }
    }
  }

  private void binding(int input, String mode, boolean defaults) {
    enter();
    if (mode.equals("assign")
        && probe(
            () -> {
              if (pattern()) bindingGroup();
              else if (identifier(token)) advance();
              else return token.equals("(");
              return token.equals("[")
                  || token.equals(".")
                  || token.equals("?.")
                  || token.equals("(");
            })) {
      // Destructuring evaluates a member reference before fetching its value.
      // A loop head has already obtained its value before binding begins.
      Instruction fetch = null;
      var last = builder.instructions.getLast();
      if (last.dest == input
          && (last.op == Op.STEP
              || last.op == Op.REST
              || last.op == Op.COPY
              || last.op == Op.PROPERTY && defaults)) fetch = builder.instructions.removeLast();
      int start = mark(), target = primary(2);
      var ref = builder.instructions.getLast();
      for (int i = start; i < mark(); i++) {
        var op = builder.instructions.get(i);
        if (op.op == Op.OPTIONAL && op.dest == target)
          throw early("Optional chain in assignment pattern");
      }
      if (ref.op == Op.IMPORT) throw early("Invalid import assignment target");
      if (ref.dest == target && ref.op == Op.GET) {
        builder.instructions.removeLast();
        if (fetch != null) builder.instructions.add(fetch);
        depth--;
        bindValue((String) ref.data, defaults ? fallback(input, (String) ref.data) : input, mode);
        return;
      }
      if (ref.dest != target || ref.op != Op.PROPERTY) throw early("Invalid assignment reference");
      builder.instructions.removeLast();
      if (fetch != null) builder.instructions.add(fetch);
      int value = defaults ? fallback(input, null) : input;
      emit(Op.PUT, ref.right, ref.left, value, ref.data);
    } else if (!pattern()) {
      String id = name();
      if (mode.equals("param")) parameterType();
      bindValue(id, defaults ? fallback(input, id) : input, mode);
    } else {
      int start = pos;
      bindingGroup();
      if (mode.equals("param")) annotation();
      int source = defaults ? fallback(input, null) : input;
      int after = pos;
      boolean newline = lineBefore;
      seek(start);
      unpack(source, mode);
      seek(after);
      lineBefore = newline;
    }
    depth--;
  }

  private void endRest(String end) {
    if (token.equals("=")) throw early("Rest element cannot have a default");
    if (token.equals(",")) throw early("Rest element must be last");
    need(end);
  }

  private int protectIterator() {
    int start = mark();
    emit(Op.TRY, 0, 0, 1, null);
    builder.tryDepth++;
    return start;
  }

  private void finishIterator(int guard, int it) {
    emit(Op.COMPLETE, 0, 0, 0, null);
    int cleanup = mark();
    emit(Op.CLOSE, 0, it, 0, null);
    emit(Op.RESUME, 0, 0, 0, null);
    patch(guard, new Handler(-1, null, cleanup, mark()));
    builder.tryDepth--;
  }

  private void unpack(int source, String mode) {
    if (take("[")) {
      int it = emit(Op.ITER, builder.alloc(), source, 0, null);
      int guard = protectIterator();
      while (!take("]")) {
        if (take("...")) {
          binding(emit(Op.REST, builder.alloc(), it, 0, null), mode, false);
          endRest("]");
          break;
        }
        int item = emit(Op.STEP, builder.alloc(), it, token.equals(",") ? 1 : 0, null);
        if (!token.equals(",")) binding(item, mode, true);
        if (!take(",")) {
          need("]");
          break;
        }
      }
      finishIterator(guard, it);
      return;
    }
    need("{");
    emit(Op.COERCE, 0, source, 0, null);
    var excluded = new ArrayList<Object>();
    while (!take("}")) {
      if (take("...")) {
        binding(emit(Op.COPY, builder.alloc(), source, 0, List.copyOf(excluded)), mode, false);
        endRest("}");
        break;
      }
      boolean shorthand = identifier(token);
      Object key;
      if (take("[")) {
        key = expression(1);
        need("]");
      } else key = key();
      if (token.equals("(") || (("get".equals(key) || "set".equals(key)) && identifier(token)))
        throw early("Method in object binding pattern");
      if (key instanceof Integer k) key = emit(Op.PROPERTY_KEY, builder.alloc(), k, source, null);
      excluded.add(key);
      int item = emit(Op.PROPERTY, builder.alloc(), source, 0, key);
      if (take(":")) binding(item, mode, true);
      else if (shorthand && key instanceof String id && id.matches(ID)) {
        if (reserved(id)) throw early("Reserved shorthand binding " + id);
        bindValue(id, fallback(item, id), mode);
      } else throw syntax("Expected binding");
      if (!take(",")) {
        need("}");
        break;
      }
    }
  }

  private void declarationPattern(String mode) {
    int start = pos;
    bindingGroup();
    annotation();
    need("=");
    int rhs = expression(1);
    int after = pos;
    boolean newline = lineBefore;
    seek(start);
    unpack(rhs, mode);
    seek(after);
    lineBefore = newline;
  }

  private List<String> parameters() {
    need("(");
    var params = new ArrayList<String>();
    int start = pos;
    while (!take(")")) {
      if (pattern() || token.equals("...") || token.equals("=")) {
        builder.nonSimple = true;
        seek(start);
        params.clear();
        var previous = scope;
        scope = new LinkedHashMap<>();
        // Defer var instantiation until the body enters its own scope.
        emit(Op.ENTER, 0, 0, 1, null);
        while (!take(")")) {
          boolean rest = take("...");
          boolean defaulted =
              !rest
                  && probe(
                      () -> {
                        if (pattern()) bindingGroup();
                        else name();
                        parameterType();
                        return token.equals("=");
                      });
          String id = (rest ? "..." : defaulted ? "@=" : "@") + params.size();
          params.add(id);
          binding(emit(Op.GET, builder.alloc(), 0, 0, id), "param", !rest);
          if (rest || !take(",")) {
            if (rest) endRest(")");
            else need(")");
            break;
          }
        }
        patch(0, Map.copyOf(scope));
        scope = previous;
        if (builder.generator)
          emit(Op.YIELD, builder.alloc(), value(Engine.UNDEFINED), 0, "parameters");
        return params;
      }
      String id = name();
      if (params.contains(id) && builder != legacyBody) throw early("Duplicate parameter");
      params.add(id);
      parameterType();
      if (token.equals("=")) continue;
      if (!take(",")) {
        need(")");
        break;
      }
    }
    return params;
  }

  static Code dynamicFunction(
      String parameters, String body, boolean generator, boolean async, boolean legacy) {
    String prefix = "(" + parameters + "\n)";
    Compiler check = new Compiler(prefix);
    if (legacy) check.legacyBody = check.builder;
    check.parameters();
    if (!check.token.isEmpty()) throw check.syntax("Invalid function parameters");
    Compiler parser = new Compiler(prefix + "{\n" + body + "\n}");
    parser.testDynamic = legacy;
    Code code = parser.function(generator, async, 0);
    if (!parser.token.isEmpty()) throw parser.syntax("Invalid function body");
    String full =
        (async ? "async " : "")
            + (generator ? "function* anonymous" : "function anonymous")
            + prefix
            + " {\n"
            + body
            + "\n}";
    return code.withSpan(new SourceSpan(full, 0, full.length()));
  }

  private Code function(boolean generator, boolean async, int start) {
    return function(generator, async, start, false, false);
  }

  private Code function(
      boolean generator, boolean async, int start, boolean method, boolean derived) {
    return function(generator, async, start, method, derived, !method);
  }

  private Code function(
      boolean generator,
      boolean async,
      int start,
      boolean method,
      boolean derived,
      boolean inheritLegacy) {
    if (ts && token.equals("<")) group();
    var parent = builder;
    builder = new Builder();
    builder.generator = generator;
    builder.async = async;
    builder.method = method;
    builder.derivedConstructor = derived;
    builder.formal = true;
    if (!token.equals("(")) throw early("Missing function parameter list");
    Builder previousLegacy = legacyBody;
    if ((testDynamic && parent == scriptBuilder) || parent == legacyBody && inheritLegacy)
      legacyBody = builder;
    var params = parameters();
    builder.formal = false;
    annotation();
    if (!take("{")) throw early("Missing function body");
    block(false);
    if (builder != legacyBody) {
      if ((testDynamic || previousLegacy != null) && new HashSet<>(params).size() != params.size())
        throw early("Duplicate parameter");
      for (String p : params)
        if (p.equals("arguments") || p.equals("eval")) throw early("Restricted parameter");
    } else {
      // Only the last simple binding for a repeated name is visible.
      for (int i = 0; i < params.size(); i++)
        if (params.lastIndexOf(params.get(i)) != i) params.set(i, "#duplicate" + i);
    }
    var bindings = (Map<?, ?>) builder.instructions.getFirst().data;
    for (String param : params)
      if (bindings.get(param) instanceof Binding binding && binding.function == null)
        throw early("Parameter redeclared");
    var code = finish(params).withSpan(new SourceSpan(source, start, lastEnd));
    legacyBody = previousLegacy;
    builder = parent;
    return code;
  }

  private void enter() {
    if (++depth > 200) throw syntax("Nesting limit");
  }

  private boolean legacyDeclaration() {
    return builder == legacyBody
        && token.equals("function")
        && probe(
            () -> {
              advance();
              return !token.equals("*");
            });
  }

  private void statement(boolean declarations) {
    enter();
    statementBody(declarations, false);
    depth--;
  }

  private void iterationBody(Loop loop, List<String> labels, Set<String> lexical) {
    if (labels != null) for (String label : labels) builder.labels.put(label, loop);
    Loop parent = builder.loop, iteration = builder.iteration;
    builder.loop = builder.iteration = loop;
    if (!lexical.isEmpty()) builder.varScopes.push(new HashSet<>());
    statement(false);
    if (!lexical.isEmpty() && !Collections.disjoint(lexical, builder.varScopes.pop()))
      throw early("Loop binding redeclared in body");
    builder.loop = parent;
    builder.iteration = iteration;
  }

  private void loopBody(int step, int done, List<String> labels, Set<String> lexical) {
    int env = emit(Op.SAVE_ENV, builder.alloc(), 0, 0, null);
    Loop loop = new Loop(env, step, builder.tryDepth, new ArrayList<>());
    iterationBody(loop, labels, lexical);
    emit(Op.JUMP, 0, 0, 0, step);
    patch(done, mark());
    for (int exit : loop.exits) patch(exit, mark());
  }

  private void forSeparator() {
    if (token.equals(")") || identifier(token)) throw early("Missing for loop separator");
    need(";");
  }

  private void scanLoopTarget(boolean declaration) {
    if (pattern() || !declaration && token.equals("(")) bindingGroup();
    else if (!declaration && (token.equals("this") || token.equals("super"))) advance();
    else name();
    if (!declaration)
      while (true) {
        if (token.equals("(") || token.equals("[")) bindingGroup();
        else if (take(".")) {
          if (!identifier(token) && !token.startsWith("#")) throw syntax("Expected property");
          advance();
        } else break;
      }
  }

  private void forEachLoop(
      boolean await, boolean resource, boolean asyncResource, List<String> labels) {
    String mode =
        resource ? "const" : Set.of("let", "var", "const").contains(token) ? advance() : "assign";
    int lhs = pos;
    scanLoopTarget(!mode.equals("assign"));
    boolean keys = take("in");
    if (keys && resource) throw early("Resource binding in for-in");
    if (keys && await) throw early("for await requires of");
    if (!keys
        && !await
        && mode.equals("assign")
        && source.startsWith("async", lhs)
        && lastEnd == lhs + 5) throw early("Invalid async loop target");
    if (!keys && !source.startsWith("of", pos)) throw early("Escaped of in loop");
    if (!keys) need("of");
    if (token.equals(")")) throw early("Missing loop source");
    boolean lexicalHead = mode.equals("let") || mode.equals("const");
    int head = mark();
    if (lexicalHead) emit(Op.ENTER, 0, 0, 0, null);
    int source = expression(1);
    if (!keys && token.equals(",")) throw early("Comma in for-of source");
    if (keys) while (take(",")) source = expression(1);
    if (token.equals(";")) throw early("Unexpected loop separator after iteration source");
    need(")");
    int body = pos;
    int endHead = mark();
    if (lexicalHead) emit(Op.LEAVE, 0, 0, 0, null);
    int it = emit(keys ? Op.KEYS : Op.ITER, builder.alloc(), source, await ? 1 : 0, null);
    int env = emit(Op.SAVE_ENV, builder.alloc(), 0, 0, null);
    int guard = keys ? -1 : protectIterator();
    int start = mark();
    int finish, value;
    if (keys) {
      finish = mark();
      value = emit(Op.NEXT_KEY, builder.alloc(), it, 0, null);
    } else {
      int result = emit(Op.PULL, builder.alloc(), it, 0, null);
      if (await) result = emit(Op.YIELD, builder.alloc(), result, 0, "await");
      int done = emit(Op.PROPERTY, builder.alloc(), result, 0, "done");
      finish = mark();
      emit(Op.TRUE, 0, done, 0, null);
      value = emit(Op.PROPERTY, builder.alloc(), result, 0, "value");
      emit(Op.ITER_READY, 0, it, 0, null);
    }

    var outer = scope;
    int enter = mark();
    if (mode.equals("let") || mode.equals("const")) {
      scope = new LinkedHashMap<>();
      emit(Op.ENTER, 0, 0, 0, null);
    }
    seek(lhs);
    binding(value, mode, false);
    seek(body);
    Set<String> bound = Set.of();
    if (scope != outer) {
      var bindings = Map.copyOf(scope);
      patch(enter, bindings);
      patch(head, bindings);
      if (bindings.isEmpty())
        builder.instructions.set(endHead, new Instruction(Op.ENTER, 0, 0, 0, Map.of(), pos));
      bound = bindings.keySet();
      scope = outer;
    }
    Loop loop = new Loop(env, start, builder.tryDepth, new ArrayList<>());
    Cleanup cleanup = resource ? protectResource(value, asyncResource) : null;
    iterationBody(loop, labels, bound);
    if (resource) finishResources(List.of(cleanup));
    emit(Op.EXIT_LOOP, 0, env, 0, start);
    for (int exit : loop.exits) patch(exit, mark());
    patch(finish, mark());
    if (!keys) finishIterator(guard, it);
  }

  private void statementBody(boolean declarations, boolean forInitializer) {
    if (token.isEmpty()) throw early("Missing statement body");
    if (dependencies != null && (source.startsWith("<!--", pos) || source.startsWith("-->", pos)))
      throw early("HTML comment in module");
    if (identifier(token)
        && (!reserved(token) || token.equals("yield") || token.equals("await"))
        && probe(
            () -> {
              advance();
              return token.equals(":");
            })) {
      String label = name();
      need(":");
      if (builder.labels == null) builder.labels = new HashMap<>();
      Loop target =
          new Loop(
              emit(Op.SAVE_ENV, builder.alloc(), 0, 0, null),
              -1,
              builder.tryDepth,
              new ArrayList<>());
      if (builder.labels.putIfAbsent(label, target) != null) throw early("Duplicate label");
      if (builder.pendingLabels == null) builder.pendingLabels = new ArrayList<>();
      builder.pendingLabels.add(label);
      statement(legacyDeclaration());
      for (int exit : target.exits) patch(exit, mark());
      builder.labels.remove(label);
      return;
    }
    List<String> labels = builder.pendingLabels;
    builder.pendingLabels = null;
    if (builder == scriptBuilder && Set.of("while", "do", "for", "if", "switch").contains(token))
      emit(Op.RESULT, 0, value(Engine.UNDEFINED), 0, null);
    if (resourceStart(false)) throw early("Resource declaration outside a block or module");
    if (token.equals("with")) {
      if (builder != legacyBody) throw early("Strict with statement");
      advance();
      need("(");
      int obj = expression(1);
      need(")");
      emit(Op.ENTER, 0, -1, obj, Map.of());
      statement(false);
      emit(Op.LEAVE, 0, 0, 0, null);
      return;
    }
    if (!declarations
        && (token.equals("class")
            || token.equals("const")
            || token.equals("let")
                && probe(
                    () -> {
                      advance();
                      return identifier(token) || token.equals("[") || token.equals("{");
                    }))) throw early("Lexical declaration in single statement");
    if (token.equals("break") || token.equals("continue")) {
      boolean leave = advance().equals("break");
      Loop loop = leave ? builder.loop : builder.iteration;
      if (!lineBefore && identifier(token)) {
        String label = name();
        loop = builder.labels == null ? null : builder.labels.get(label);
        if (loop == null) throw early("Unknown label");
      }
      if (loop == null) throw early("Loop exit outside iteration or switch");
      if (!leave && loop.step < 0) throw early("Continue target is not an iteration");
      if (leave) loop.exits.add(mark());
      emit(Op.EXIT_LOOP, 0, loop.env, builder.tryDepth - loop.tryDepth, loop.step);
      if (!take(";") && !lineBefore && !token.equals("}") && !token.isEmpty())
        throw syntax("Expected ;");
      return;
    }
    if (take("debugger")) {
      if (!take(";") && !lineBefore && !token.equals("}") && !token.isEmpty())
        throw early("Missing debugger separator");
      return;
    }
    if (take(";")) return;
    if (take("{")) {
      block(false);
      if (token.equals("=") || COMPOUND.contains(token))
        throw early("Assignment after statement block");
      return;
    }
    if (take("for")) {
      boolean await = builder.async && take("await");
      if (!take("(")) throw early("Missing opening parenthesis in statement");
      boolean resource = resourceStart(true);
      boolean asyncResource = resource && resourcePrefix();
      if (token.startsWith("#")) throw early("Private identifier in loop head");
      if (token.equals("let")
          && probe(
              () -> {
                advance();
                return take("of") && !Set.of("of", "=", "in", ";", ",").contains(token);
              })) throw early("Invalid let loop target");
      if (probe(
          () -> {
            boolean declaration = !resource && Set.of("let", "var", "const").contains(token);
            if (declaration) advance();
            scanLoopTarget(declaration);
            return token.equals("in") || take("of") && !token.equals("=>");
          })) {
        forEachLoop(await, resource, asyncResource, labels);
        return;
      }
      if (await) {
        if ((resource || Set.of("let", "const", "var").contains(token))
            && probe(
                () -> {
                  if (!resource) advance();
                  scanLoopTarget(true);
                  return token.equals("=") || token.equals(",");
                })) throw early("for await requires a single uninitialized binding");
        if (token.equals("import")) throw early("Invalid import loop target");
        throw syntax("Expected for-await-of");
      }
      var outer = scope;
      List<Cleanup> resources = resource ? new ArrayList<>() : null;
      builder.noIn = true;
      boolean lexical = resource || token.equals("let") || token.equals("const");
      if (lexical) {
        scope = new LinkedHashMap<>();
        int start = mark();
        emit(Op.ENTER, 0, 0, 0, null);
        if (resource) {
          resourceList(asyncResource, resources);
          if (token.equals("of")) throw early("Resource initializer in for-of");
          need(";");
        } else statementBody(true, true);
        patch(start, Map.copyOf(scope));
        if (scope.isEmpty()) {
          lexical = false;
          scope = outer;
        } else if (!resource) emit(Op.REBIND, 0, 0, 0, null);
      } else if (token.equals("var")) statementBody(false, true);
      else if (!take(";")) {
        expression(1);
        while (take(",")) expression(1);
        forSeparator();
      }
      builder.noIn = false;
      int test = mark();
      int cond = token.equals(";") ? value(true) : expression(1);
      while (take(",")) cond = expression(1);
      forSeparator();
      int done = mark();
      emit(Op.FALSE, 0, cond, 0, null);
      int body = mark();
      emit(Op.JUMP, 0, 0, 0, null);
      int step = mark();
      if (lexical && !resource) emit(Op.REBIND, 0, 0, 0, null);
      if (!token.equals(")")) {
        expression(1);
        while (take(",")) expression(1);
      }
      if (token.equals(";")) throw early("Extra for loop separator");
      need(")");
      emit(Op.JUMP, 0, 0, 0, test);
      patch(body, mark());
      loopBody(step, done, labels, lexical ? scope.keySet() : Set.of());
      finishResources(resources);
      if (lexical) {
        emit(Op.LEAVE, 0, 0, 0, null);
        scope = outer;
      }
      return;
    }
    if (take("do")) {
      int start = mark(), env = emit(Op.SAVE_ENV, builder.alloc(), 0, 0, null);
      int entry = mark();
      emit(Op.JUMP, 0, 0, 0, null);
      int step = mark();
      emit(Op.JUMP, 0, 0, 0, null);
      patch(entry, mark());
      Loop loop = new Loop(env, step, builder.tryDepth, new ArrayList<>());
      iterationBody(loop, labels, Set.of());
      patch(step, mark());
      if (!take("while")) throw early("Missing while after do body");
      if (!take("(")) throw early("Missing opening parenthesis in statement");
      int test = expression(1);
      need(")");
      take(";");
      emit(Op.TRUE, 0, test, 0, start);
      for (int exit : loop.exits) patch(exit, mark());
      return;
    }
    if (take("switch")) {
      if (!take("(")) throw early("Missing opening parenthesis in statement");
      int input = expression(1);
      while (take(",")) input = expression(1);
      need(")");
      if (!take("{")) throw early("Missing switch block");
      var previousScope = scope;
      scope = new LinkedHashMap<>();
      builder.varScopes.push(new HashSet<>());
      int enter = mark();
      emit(Op.ENTER, 0, 0, 0, null);
      int mismatch = -1, fallthrough = -1, otherwise = -1;
      var exits = new ArrayList<Integer>();
      Loop outerLoop = builder.loop;
      int saved = emit(Op.SAVE_ENV, builder.alloc(), 0, 0, null);
      builder.loop = new Loop(saved, -1, builder.tryDepth, exits);
      while (!take("}")) {
        if (take("case")) {
          if (mismatch >= 0) patch(mismatch, mark());
          int candidate = expression(1);
          while (take(",")) candidate = expression(1);
          need(":");
          int equal = emit(Op.BINARY, builder.alloc(), input, candidate, "===");
          mismatch = mark();
          emit(Op.FALSE, 0, equal, 0, null);
        } else {
          if (!take("default")) throw early("Expected switch clause");
          need(":");
          if (otherwise >= 0) throw early("Duplicate default");
          if (mismatch < 0) {
            mismatch = mark();
            emit(Op.JUMP, 0, 0, 0, null);
          }
          otherwise = mark();
        }
        if (fallthrough >= 0) patch(fallthrough, mark());
        while (!Set.of("case", "default", "}").contains(token)) {
          if (take("break")) {
            if (!take(";") && !token.equals("}")) throw syntax("Expected ;");
            exits.add(mark());
            emit(Op.JUMP, 0, 0, 0, null);
          } else statement(true);
        }
        fallthrough = mark();
        emit(Op.JUMP, 0, 0, 0, null);
      }
      if (mismatch >= 0) patch(mismatch, otherwise >= 0 ? otherwise : mark());
      if (fallthrough >= 0) patch(fallthrough, mark());
      builder.loop = outerLoop;
      for (int jump : exits) patch(jump, mark());
      for (String id : builder.varScopes.pop())
        if (scope.containsKey(id)) throw early("Conflicting switch declaration " + id);
      patch(enter, Map.copyOf(scope));
      if (!scope.isEmpty()) emit(Op.LEAVE, 0, 0, 0, null);
      scope = previousScope;
      return;
    }
    if (take("try")) {
      builder.tryDepth++;
      int start = mark();
      emit(Op.TRY, 0, 0, 0, null);
      if (!take("{")) throw early("Expected block in try statement");
      block(false);
      emit(Op.COMPLETE, 0, 0, 0, null);
      int catcher = -1, cleanup = -1;
      String param = null;
      if (take("catch")) {
        int patternStart = -1;
        if (take("(")) {
          if (pattern()) {
            patternStart = pos;
            bindingGroup();
            param = "@catch";
          } else {
            if (!identifier(token)
                || builder != legacyBody && (token.equals("arguments") || token.equals("eval")))
              throw early("Invalid catch parameter");
            param = name();
            annotation();
          }
          need(")");
        }
        if (!take("{")) throw early("Expected block in try statement");
        catcher = mark();
        var outer = scope;
        if (patternStart >= 0) {
          int body = pos;
          scope = new LinkedHashMap<>();
          emit(Op.ENTER, 0, 0, 0, null);
          int input = emit(Op.GET, builder.alloc(), 0, 0, param);
          seek(patternStart);
          unpack(input, "let");
          patch(catcher, Map.copyOf(scope));
          seek(body);
        }
        block(false);
        if (patternStart >= 0) scope = outer;
        if (param != null
            && ((Map<?, ?>) builder.instructions.get(catcher).data).containsKey(param))
          throw early("Duplicate catch binding");
        emit(Op.COMPLETE, 0, 0, 0, null);
      }
      if (take("finally")) {
        cleanup = mark();
        if (!take("{")) throw early("Expected block in try statement");
        block(false);
        emit(Op.RESUME, 0, 0, 0, null);
      }
      if (catcher < 0 && cleanup < 0) throw early("Expected catch or finally");
      if (token.equals("catch") || token.equals("finally"))
        throw early("Unexpected extra try clause");
      builder.tryDepth--;
      patch(start, new Handler(catcher, param, cleanup, mark()));
      return;
    }
    if (take("if")) {
      if (!take("(")) throw early("Missing opening parenthesis in statement");
      int cond = expression(1);
      need(")");
      int branch = mark();
      emit(Op.FALSE, 0, cond, 0, null);
      statement(legacyDeclaration());
      if (take("else")) {
        int jump = mark();
        emit(Op.JUMP, 0, 0, 0, null);
        patch(branch, mark());
        statement(legacyDeclaration());
        patch(jump, mark());
      } else patch(branch, mark());
      return;
    }
    if (take("while")) {
      int start = mark();
      if (!take("(")) throw early("Missing opening parenthesis in statement");
      int cond = expression(1);
      need(")");
      int branch = mark();
      emit(Op.FALSE, 0, cond, 0, null);
      loopBody(start, branch, labels, Set.of());
      return;
    }
    if (!declarations && (token.equals("function") || asyncFunction()))
      throw early("Function declaration in single statement");
    if (declarations && token.equals("@")) {
      decoratedClass(true);
      return;
    }
    if (declarations && take("class")) {
      classBody(true);
      return;
    }
    int fnStart = pos;
    boolean async = declarations && asyncFunction();
    if (async) advance();
    if (declarations && take("function")) {
      boolean generator = take("*");
      if (token.equals("(") || token.equals("=")) throw early("Missing function name");
      String id = name();
      Code functionCode = function(generator, async, fnStart);
      if (!functionCode.legacyForTests() && (id.equals("eval") || id.equals("arguments")))
        throw early("Restricted function name");
      declare(id, new Binding(false, functionCode));
      return;
    }
    if (token.equals("throw")) {
      advance();
      if (lineBefore) throw early("Line break after throw");
      int arg = expression(1);
      emit(Op.THROW, 0, arg, 0, null);
    } else if (take("var")) {
      do {
        if (pattern()) {
          declarationPattern("var");
          continue;
        }
        if (Set.of("=", "--", "++").contains(token)) throw early("Invalid variable binding");
        String id = name();
        annotation();
        if (builder != legacyBody && (id.equals("eval") || id.equals("arguments")))
          throw early("Restricted var binding");
        if (builder.exportingVars) export(id, id);
        builder.vars.add(id);
        for (var names : builder.varScopes) names.add(id);
        if (take("=")) {
          int rhs = named(id);
          emit(Op.SET, 0, rhs, 0, id);
        }
      } while (take(","));
    } else if (declarations
        && (token.equals("let") && source.startsWith("let", pos) || token.equals("const"))) {
      boolean constant = advance().equals("const");
      do {
        if (pattern()) {
          declarationPattern(constant ? "const" : "let");
          continue;
        }
        String id = name();
        annotation();
        declare(id, new Binding(constant, null));
        if (constant && !token.equals("=")) throw early("Missing const initializer");
        int r = take("=") ? named(id) : value(Engine.UNDEFINED);
        emit(Op.INIT, 0, r, 0, id);
      } while (take(","));
    } else if (token.equals("return")) {
      if (scope == null || builder == root || builder.classInitializer && !builder.arrow)
        throw early("Illegal return");
      advance();
      boolean newline = lineBefore;
      boolean bare = newline || token.equals(";") || token.equals("}");
      int r = bare ? value(Engine.UNDEFINED) : expression(1);
      if (!newline) while (take(",")) r = expression(1);
      if (builder.async && builder.generator && !bare)
        r = emit(Op.YIELD, builder.alloc(), r, 0, "await");
      emit(Op.RETURN, 0, r, 0, null);
      if (newline) return;
    } else {
      int r = expression(1);
      while (take(",")) r = expression(1);
      if (builder == scriptBuilder && dependencies == null) emit(Op.RESULT, 0, r, 0, null);
    }
    if (forInitializer && token.equals("of")) throw early("Initializer in for-of declaration");
    if (!lineBefore
        && !token.isEmpty()
        && (token.equals(":")
            || token.startsWith("'")
            || token.startsWith("\"")
            || Character.isDigit(token.charAt(0)))) throw early("Missing statement separator");
    if (!take(";") && !lineBefore && !token.equals("}") && !token.isEmpty()) {
      if (identifier(token)
          || COMPOUND.contains(token)
          || Set.of("++", "--", "*", "|", "&&", ">>", "=>").contains(token))
        throw early("Invalid statement continuation");
      throw syntax("Expected ;");
    }
  }

  private final Builder root = builder;

  private static final String ID = "[a-zA-Z_$][a-zA-Z_$0-9]*+";
  private static final Pattern ARROW =
      Pattern.compile(
          "(?:async[ \\t]++)?(?:"
              + ID
              + "|\\(\\s*+(?:"
              + ID
              + "\\s*+(?:,\\s*+"
              + ID
              + "\\s*+)*+,?)?\\s*+\\))[ \\t]*+=>");

  private int arrow() {
    int arrowStart = pos;
    boolean async = false;
    var params = new ArrayList<String>();
    boolean escapedAsync = token.equals("async") && !source.startsWith("async", pos);
    if (take("async")) {
      if (!token.equals("=>") && (lineBefore || escapedAsync))
        throw early("Invalid async arrow prefix");
      if (token.equals("=>")) params.add("async");
      else async = true;
    }
    if (ts && token.equals("<")) group();
    Builder parent = builder;
    builder = new Builder();
    builder.async = async;
    builder.arrow = true;
    builder.method = parent.method;
    builder.derivedConstructor = parent.derivedConstructor;
    builder.classInitializer = parent.classInitializer;
    builder.topArrow = parent == scriptBuilder || parent.topArrow;
    builder.formal = true;
    builder.awaitRestricted =
        parent.async || parent.awaitRestricted || parent.classInitializer && !parent.arrow;
    if (params.isEmpty()) {
      if (token.equals("(")) params.addAll(parameters());
      else params.add(name());
    }
    builder.formal = false;
    builder.awaitRestricted = false;
    annotation();
    if (params.contains("eval") || params.contains("arguments"))
      throw early("Restricted arrow parameter");
    need("=>");
    if (take("{")) {
      block(false);
      var declared = (Map<?, ?>) builder.instructions.getFirst().data;
      for (String id : params) if (declared.containsKey(id)) throw early("Parameter redeclared");
    } else {
      emit(Op.ENTER, 0, 0, 0, Map.of());
      builder.noIn = parent.noIn;
      int result = expression(1);
      emit(Op.RETURN, 0, result, 0, null);
    }
    if (builder.usesArguments) parent.usesArguments = true;
    Code code = finish(params).withSpan(new SourceSpan(source, arrowStart, lastEnd));
    builder = parent;
    return emit(Op.FUNCTION, builder.alloc(), 0, 0, code);
  }

  private int assignment(String id, boolean inferName) {
    // A declaration in the current scope already determines the reference.
    int resolved =
        builder.vars.contains(id) || scope != null && scope.containsKey(id)
            ? -1
            : emit(Op.RESOLVE, builder.alloc(), 0, 0, id);
    int rhs = inferName ? named(id) : expression(1);
    emit(Op.SET, 0, rhs, resolved + 1, id);
    return rhs;
  }

  private int expression(int min) {
    enter();
    if (min == 1
        && (ARROW.matcher(source).region(pos, source.length()).lookingAt() || typedArrow())) {
      int fn = arrow();
      if (token.equals("=") || COMPOUND.contains(token))
        throw early("Assignment to arrow function");
      depth--;
      return fn;
    }
    if (min == 1 && builder.generator && take("yield")) {
      if (builder.formal) throw early("Yield in generator parameters");
      if (!lineBefore && take("*")) {
        int it = emit(Op.ITER, builder.alloc(), expression(1), builder.async ? 1 : 0, null);
        int returning = builder.alloc();
        int start = mark(), item = emit(Op.PULL, builder.alloc(), it, returning, "delegate");
        if (builder.async) item = emit(Op.YIELD, builder.alloc(), item, 0, "await");
        int done = emit(Op.PROPERTY, builder.alloc(), item, 0, "done");
        int exit = mark();
        emit(Op.TRUE, 0, done, 0, null);
        int yielded = builder.async ? emit(Op.PROPERTY, builder.alloc(), item, 0, "value") : item;
        emit(Op.YIELD, builder.alloc(), yielded, it, "delegate");
        emit(Op.JUMP, 0, 0, 0, start);
        patch(exit, mark());
        int value = emit(Op.PROPERTY, builder.alloc(), item, 0, "value");
        int normal = mark();
        emit(Op.FALSE, 0, returning, 0, null);
        emit(Op.RETURN, 0, value, 0, null);
        patch(normal, mark());
        depth--;
        return value;
      }
      int output =
          lineBefore || Set.of("", ";", ")", "]", "}", ",", ":").contains(token)
              ? value(Engine.UNDEFINED)
              : expression(1);
      depth--;
      if (builder.async) output = emit(Op.YIELD, builder.alloc(), output, 0, "await");
      return emit(Op.YIELD, builder.alloc(), output, 0, null);
    }
    int expressionStart = mark();
    boolean unary =
        switch (token) {
          case "typeof", "void", "delete", "!", "~", "+", "-" -> true;
          case "await" -> builder.async;
          default -> false;
        };
    int r;
    if (token.startsWith("#")) {
      if (min > 8) throw early("Invalid private identifier");
      String id = advance();
      if (!take("in")) throw early("Expected in after private identifier");
      usePrivate(id);
      if (ARROW.matcher(source).region(pos, source.length()).lookingAt())
        throw early("Invalid private membership operand");
      r = emit(Op.PRIVATE_IN, builder.alloc(), expression(9), 0, id);
    } else {
      boolean previous = builder.noIn;
      builder.noIn = false;
      r = primary(min);
      builder.noIn = previous;
    }
    boolean logical = false, coalescing = false;
    if (unary && token.equals("**")) throw early("Unary exponent base requires parentheses");
    while (true) {
      if (ts && min <= 8 && !lineBefore && (take("as") || take("satisfies"))) {
        type();
        continue;
      }
      int p =
          switch (token) {
            case "??", "||" -> 2;
            case "&&" -> 3;
            case "|" -> 4;
            case "^" -> 5;
            case "&" -> 6;
            case "===", "!==", "==", "!=" -> 7;
            case "in", "instanceof", "<", ">", "<=", ">=" -> 8;
            case "<<", ">>", ">>>" -> 9;
            case "+", "-" -> 10;
            case "*", "/", "%" -> 11;
            case "**" -> 12;
            default -> 0;
          };
      if (p < min) break;
      if (builder.noIn && token.equals("in")) throw early("Invalid in operator in for initializer");
      String op = advance();
      if (p == 2 || p == 3) {
        if (op.equals("??")) coalescing = true;
        else logical = true;
        if (coalescing && logical)
          throw early("Mixing ?? and logical operators requires parentheses");
        int dest = emit(Op.MOVE, builder.alloc(), r, 0, null);
        int jump = mark();
        emit(shortCircuit(op), 0, r, 0, null);
        int right = expression(coalescing ? 4 : p + 1);
        emit(Op.MOVE, dest, right, 0, null);
        patch(jump, mark());
        r = dest;
        continue;
      }
      int right = expression(op.equals("**") ? p : p + 1);
      r = emit(Op.BINARY, builder.alloc(), r, right, op);
    }
    if (min == 1 && take("?")) {
      int branch = mark();
      emit(Op.FALSE, 0, r, 0, null);
      boolean previous = builder.noIn;
      builder.noIn = false;
      int yes = expression(1);
      builder.noIn = previous;
      need(":");
      int dest = emit(Op.MOVE, builder.alloc(), yes, 0, null);
      int jump = mark();
      emit(Op.JUMP, 0, 0, 0, null);
      patch(branch, mark());
      int no = expression(1);
      emit(Op.MOVE, dest, no, 0, null);
      patch(jump, mark());
      r = dest;
    }
    if (min == 1 && (token.equals("=") || COMPOUND.contains(token))) {
      var ref = builder.instructions.getLast();
      if (ref.dest != r || ref.op != Op.GET && ref.op != Op.PROPERTY)
        throw early("Invalid assignment target");
      for (int i = expressionStart; i < mark(); i++) {
        var ins = builder.instructions.get(i);
        if (ins.op == Op.OPTIONAL && ins.dest == r) throw early("Invalid optional assignment");
      }
      int receiver = ref.op == Op.GET ? -1 : ref.right > 0 ? ref.right - 1 : ref.left;
      if (take("=")) {
        builder.instructions.removeLast();
        if (receiver < 0) r = assignment((String) ref.data, false);
        else {
          r = expression(1);
          emit(Op.PUT, ref.right, ref.left, r, ref.data);
        }
      } else r = compound(r, receiver, ref.data, false);
    }
    depth--;
    return r;
  }

  private boolean methodAsync() {
    if (!token.equals("async")
        || !source.startsWith(token, pos)
        || !probe(
            () -> {
              advance();
              return !lineBefore && !Set.of(":", "(", ",", "}", "=").contains(token);
            })) return false;
    advance();
    return true;
  }

  private String key() {
    if (!token.isEmpty()
        && (Character.isDigit(token.charAt(0))
            || token.startsWith(".") && token.length() > 1 && Character.isDigit(token.charAt(1)))) {
      String raw = advance().replace("_", "");
      if (raw.endsWith("n")) return BigInts.parse(raw.substring(0, raw.length() - 1)).toString();
      if (raw.matches("0[xXbBoO].*")) return Engine.display(BigInts.parse(raw).doubleValue());
      return Engine.display(Double.parseDouble(raw));
    }
    if (token.startsWith("'") || token.startsWith("\"")) {
      String key = decoded;
      advance();
      return key;
    }
    if (token.startsWith("#")) throw early("Private names outside class elements");
    if (!identifier(token)) throw syntax("Expected property name");
    return advance();
  }

  private boolean asyncFunction() {
    if (!token.equals("async")) return false;
    boolean found =
        probe(
            () -> {
              advance();
              return !lineBefore && token.equals("function");
            });
    if (found && !source.startsWith("async", pos)) throw early("Escaped async keyword");
    return found;
  }

  private Op shortCircuit(String op) {
    return switch (op) {
      case "&&" -> Op.FALSE;
      case "||" -> Op.TRUE;
      case "??" -> Op.PRESENT;
      default -> null;
    };
  }

  private int compound(int old, int receiver, Object key, boolean infer) {
    if (receiver >= 0 && key instanceof Integer) key = normalizeKey().data;
    String assignment = advance();
    String op = assignment.substring(0, assignment.length() - 1);
    Op branch = shortCircuit(op);
    int result = builder.alloc();
    int jump = -1;
    if (branch != null) {
      emit(Op.MOVE, result, old, 0, null);
      jump = mark();
      emit(branch, 0, old, 0, null);
    }
    int rhs = infer && branch != null ? named((String) key) : expression(1);
    if (branch != null) emit(Op.MOVE, result, rhs, 0, null);
    else emit(Op.BINARY, result, old, rhs, op);
    if (receiver < 0) emit(Op.SET, 0, result, 0, key);
    else emit(Op.PUT, 0, receiver, result, key);
    if (branch != null) patch(jump, mark());
    return result;
  }

  private Instruction normalizeKey() {
    var ref = builder.instructions.removeLast();
    int key = emit(Op.PROPERTY_KEY, builder.alloc(), (int) ref.data, ref.left, null);
    var normalized = new Instruction(Op.PROPERTY, ref.dest, ref.left, ref.right, key, ref.offset);
    builder.instructions.add(normalized);
    return normalized;
  }

  private int update(int value, String op, boolean prefix) {
    var ref = builder.instructions.getLast();
    if (ref.dest != value || ref.op != Op.GET && ref.op != Op.PROPERTY)
      throw early("Invalid update target");
    if (ref.op == Op.PROPERTY && ref.data instanceof Integer) ref = normalizeKey();
    int old = builder.alloc(), next = builder.alloc();
    emit(Op.UPDATE, next, value, old, op);
    if (ref.op == Op.GET) emit(Op.SET, 0, next, 0, ref.data);
    else emit(Op.PUT, ref.right, ref.left, next, ref.data);
    return prefix ? next : old;
  }

  private int regex() {
    var literal = scanRegex();
    return emit(Op.REGEXP, builder.alloc(), 0, 0, literal);
  }

  private Regex.Literal scanRegex() {
    int begin = pos + 1;
    end = begin;
    boolean bracket = false;
    while (end < source.length()) {
      char c = source.charAt(end++);
      if (c == 92) {
        if (end >= source.length() || terminator(source.charAt(end))) break;
        end++;
        continue;
      }
      if (terminator(c)) break;
      if (c == '[') bracket = true;
      if (c == ']') bracket = false;
      if (c == '/' && !bracket) {
        String body = source.substring(begin, end - 1);
        int start = end;
        while (end < source.length() && idPart(source.codePointAt(end)))
          end += Character.charCount(source.codePointAt(end));
        if (end < source.length() && source.charAt(end) == 92)
          throw early("Escaped regular expression flag");
        String flags = source.substring(start, end);
        advance();
        return new Regex.Literal(body, flags);
      }
    }
    throw early("Unterminated regular expression");
  }

  record Template(List<Object> cooked, List<String> raw) {}

  private int tagged(int fn, int receiver) {
    var args = new ArrayList<Integer>();
    var cooked = new ArrayList<Object>();
    var raw = new ArrayList<String>();
    int site = mark();
    int array = emit(Op.TEMPLATE, builder.alloc(), 0, 0, null);
    args.add(array);
    while (true) {
      int begin = end;
      end--;
      String value = scanString((char) 96, true);
      boolean done = source.charAt(end - 1) == 96;
      cooked.add(value == null ? Engine.UNDEFINED : value);
      raw.add(
          source
              .substring(begin, end - (done ? 1 : 2))
              .replace("\r\n", "\n")
              .replace((char) 13, (char) 10));
      advance();
      if (done) break;
      int part = expression(1);
      while (take(",")) part = expression(1);
      args.add(part);
      if (!token.equals("}")) throw syntax("Unclosed interpolation");
    }
    patch(site, new Template(List.copyOf(cooked), List.copyOf(raw)));
    return emit(Op.CALL, builder.alloc(), fn, receiver, List.copyOf(args));
  }

  private int template() {
    int result = -1;
    while (true) {
      end--;
      String text = scanString((char) 96);
      int literal = value(text);
      result = result < 0 ? literal : emit(Op.ADD, builder.alloc(), result, literal, "+");
      if (source.charAt(end - 1) == 96) {
        advance();
        return result;
      }
      advance();
      int part = expression(1);
      if (!token.equals("}")) throw syntax("Unclosed interpolation");
      part = emit(Op.UNARY, builder.alloc(), part, 0, "string");
      result = emit(Op.ADD, builder.alloc(), result, part, "+");
    }
  }

  private int primary(int min) {
    if (token.equals(".")) throw early("Member access requires a base expression");
    if (token.equals("++") || token.equals("--")) {
      String op = advance();
      int start = mark();
      if (token.isEmpty()) throw early("Missing update operand");
      int operand = expression(13);
      for (int i = start; i < mark(); i++) {
        var ins = builder.instructions.get(i);
        if (ins.op == Op.OPTIONAL && ins.dest == operand) throw early("Invalid optional update");
      }
      return update(operand, op, true);
    }
    int r;
    if (min == 1
        && pattern()
        && probe(
            () -> {
              bindingGroup();
              return token.equals("=");
            })) {
      int start = pos;
      bindingGroup();
      need("=");
      r = expression(1);
      int after = pos;
      boolean newline = lineBefore;
      seek(start);
      unpack(r, "assign");
      seek(after);
      lineBefore = newline;
      return r;
    }
    if (take("delete")) {
      int start = mark();
      int value = expression(13);
      var last = builder.instructions.getLast();
      if (last.op == Op.PROPERTY && last.dest == value) {
        if (last.data instanceof PrivateName) throw early("Cannot delete private member");
        for (int i = start; i < mark(); i++) {
          var ins = builder.instructions.get(i);
          if (ins.op == Op.OPTIONAL && ins.dest == value)
            builder.instructions.set(
                i, new Instruction(Op.OPTIONAL, value, ins.left, 1, ins.data, ins.offset));
        }
        builder.instructions.set(
            mark() - 1,
            new Instruction(Op.DELETE, value, last.left, last.right, last.data, last.offset));
        return value;
      }
      if (mark() == start + 1 && last.op == Op.GET) {
        if (builder != legacyBody) throw early("Cannot delete identifier");
        builder.instructions.set(
            start, new Instruction(Op.DELETE, value, -1, 0, last.data, last.offset));
        return value;
      }
      return value(true);
    }
    if ((token.equals("new")
            || token.equals("true")
            || token.equals("false")
            || token.equals("null"))
        && !source.startsWith(token, pos)) throw early("Escaped keyword");
    boolean construct = take("new");
    int receiver = -1;
    boolean parent = false;
    if (construct
        && token.equals("import")
        && probe(
            () -> {
              advance();
              return token.equals("(")
                  || take(".") && (token.equals("defer") || token.equals("source"));
            })) throw early("Import call is not a constructor");
    if (token.equals("import") && !source.startsWith("import", pos))
      throw early("Escaped import keyword");
    if (construct && token.equals("new")) {
      enter();
      r = primary(14);
      depth--;
    } else if (take("import")) {
      dynamicImport = true;
      boolean phase = take(".");
      if (phase && !source.startsWith(token, pos)) throw early("Escaped import phase");
      String mode = phase ? advance() : "evaluation";
      if (mode.equals("meta")) {
        if (dependencies == null) throw early("import.meta outside module");
        r = emit(Op.IMPORT, builder.alloc(), 0, 0, mode);
      } else {
        if (!Set.of("evaluation", "defer", "source").contains(mode))
          throw early("Invalid import phase");
        if (!take("(")) throw early("Import expression requires a call");
        if (token.equals(")") || token.equals("...") || token.equals(","))
          throw early("Import requires a module specifier expression");
        int spec = expression(1);
        int options = -1;
        if (take(",") && !token.equals(")")) {
          if (token.equals("...")) throw early("Spread import options");
          options = expression(1);
          if (take(",") && !token.equals(")")) throw early("Excess import arguments");
        }
        need(")");
        r = emit(Op.IMPORT, builder.alloc(), spec, options, mode);
      }
    } else if (construct && take(".")) {
      if ((builder == scriptBuilder || builder.topArrow) && !directFunctionEval)
        throw early("new.target outside function");
      if (!source.startsWith("target", pos)) throw early("Invalid new.target");
      need("target");
      construct = false;
      r = emit(Op.NEW_TARGET, builder.alloc(), 0, 0, null);
    } else if (take("super")) {
      parent = !token.equals("(");
      if (!parent && !builder.derivedConstructor && !allowSuperCall)
        throw early("Super call outside derived constructor");
      if (parent && !builder.method && !builder.classInitializer && !allowSuperProperty)
        throw early("Super property outside method");
      if ((builder == scriptBuilder || builder.topArrow)
          && !(parent ? allowSuperProperty : allowSuperCall)) throw early("super outside method");
      if (parent && !token.equals(".") && !token.equals("[")) throw early("Invalid super");
      // Resolve this before computing the key, but read the home prototype afterwards.
      if (parent) receiver = emit(Op.THIS, builder.alloc(), 0, 0, null);
      r = parent ? -1 : emit(Op.SUPER, builder.alloc(), 0, 0, false);
    } else if (take("(")) {
      r = expression(1);
      if (take(",")) {
        do {
          r = expression(1);
        } while (take(","));
        r = emit(Op.MOVE, builder.alloc(), r, 0, null);
      }
      if (token.equals(";")) throw early("Statement in parentheses");
      need(")");
      var ref = builder.instructions.getLast();
      if (ref.op == Op.PROPERTY && ref.dest == r)
        receiver = ref.right > 0 ? ref.right - 1 : ref.left;
    } else if (take("this"))
      r = emit(Op.THIS, builder.alloc(), 0, 0, builder == legacyBody ? Boolean.TRUE : null);
    else if (take("[")) {
      int start = mark();
      r = emit(Op.ARRAY, builder.alloc(), 0, 0, null);
      int length = 0;
      boolean dynamic = false;
      while (!take("]")) {
        if (take(",")) {
          if (dynamic) emit(Op.APPEND, 0, r, 0, 2);
          else length++;
          continue;
        }
        boolean spread = take("...");
        dynamic |= spread;
        int item = expression(1);
        if (dynamic) emit(Op.APPEND, 0, r, item, spread ? 1 : 0);
        else emit(Op.DEFINE, 0, r, item, Integer.toString(length++));
        if (!take(",")) {
          need("]");
          break;
        }
      }
      patch(start, length);
    } else if (take("{")) {
      r = emit(Op.OBJECT, builder.alloc(), 0, 0, null);
      boolean proto = false;
      while (!take("}")) {
        if (take("...")) {
          emit(Op.COPY, r, expression(1), 1, List.of());
          if (!take(",")) {
            need("}");
            break;
          }
          continue;
        }
        int methodStart = pos;
        boolean shorthand = identifier(token) && !reserved(token);
        boolean accessorKeyword =
            (token.equals("get") || token.equals("set")) && source.startsWith(token, pos);
        boolean async = methodAsync();
        boolean gen = take("*");
        Object key;
        if (take("[")) {
          key = expression(1);
          need("]");
        } else key = key();
        Op define = Op.DEFINE;
        if (accessorKeyword
            && !gen
            && !async
            && (key.equals("get") || key.equals("set"))
            && !Set.of(":", ",", "}", "(").contains(token)) {
          define = key.equals("get") ? Op.GETTER : Op.SETTER;
          if (take("[")) {
            key = expression(1);
            need("]");
          } else key = key();
          if (!token.equals("(")) throw syntax("Expected accessor parameters");
        }
        if (key instanceof Integer k) key = emit(Op.PROPERTY_KEY, builder.alloc(), k, r, null);
        boolean colon = take(":");
        int v;
        if (colon && (gen || async)) throw early("Expected method parameters");
        if (colon) v = key.equals("__proto__") ? expression(1) : named(key);
        else if (token.equals("(")) {
          Code method = function(gen, async, methodStart, true, false, true);
          if (define == Op.GETTER && !method.params.isEmpty()
              || define == Op.SETTER
                  && (method.params.size() != 1 || method.params.getFirst().startsWith("...")))
            throw early("Invalid accessor arity");
          v = emit(Op.FUNCTION, builder.alloc(), r, 1, method);
          emit(Op.NAME, v, v, define == Op.GETTER ? 1 : define == Op.SETTER ? 2 : 0, key);
        } else {
          if (token.equals("=")) throw early("Initialized shorthand outside assignment pattern");
          if (identifier(token) || token.equals("[") || token.equals("*") || token.equals(";"))
            throw early("Missing separator after shorthand property");
          if (!shorthand || !(key instanceof String) || gen || async)
            throw early("Invalid shorthand property");
          v = emit(Op.GET, builder.alloc(), 0, 0, key);
        }
        if (colon && key.equals("__proto__")) {
          if (proto) throw early("Duplicate prototype");
          proto = true;
          emit(Op.PROTO, 0, r, v, null);
        } else emit(define, 0, r, v, key);
        if (!take(",")) {
          if (token.equals(";") || token.equals("++") || token.equals("--"))
            throw early("Invalid object separator");
          need("}");
          break;
        }
      }
    } else if (token.equals("@")) r = decoratedClass(false);
    else if (take("class")) r = classBody(false);
    else if (builder.async && token.equals("await")) {
      if (!source.startsWith("await", pos)) throw early("Escaped await keyword");
      advance();
      if (builder.formal) throw early("Await in async parameters");
      if (Set.of(";", ")", "]", "}", ",", ":", "").contains(token))
        throw early("Missing await operand");
      int input = expression(13);
      return emit(Op.YIELD, builder.alloc(), input, 0, "await");
    } else if (token.equals("function") || asyncFunction()) {
      int methodStart = pos;
      boolean async = take("async");
      need("function");
      boolean gen = take("*");
      if (async && token.equals("await")) throw early("Invalid async function name");
      String id =
          token.equals("(") || ts && token.equals("<")
              ? null
              : token.equals("await") && !async && dependencies == null ? advance() : name();
      var code = function(gen, async, methodStart);
      if (!code.legacyForTests() && ("eval".equals(id) || "arguments".equals(id)))
        throw early("Restricted function name");
      r = emit(Op.FUNCTION, builder.alloc(), 0, 0, id == null ? code : new NamedFunction(id, code));
    } else if (token.equals("typeof")
        || token.equals("void")
        || token.equals("~")
        || token.equals("!")
        || token.equals("-")
        || token.equals("+")) {
      String op = advance();
      int start = mark();
      int arg = expression(13);
      // Only a bare reference may be unresolved under typeof.
      if (op.equals("typeof") && mark() == start + 1) {
        var ref = builder.instructions.get(start);
        if (ref.op == Op.GET) {
          builder.instructions.set(
              start, new Instruction(Op.TYPE_NAME, arg, 0, 0, ref.data, ref.offset));
          return arg;
        }
      }
      return emit(Op.UNARY, builder.alloc(), arg, 0, op);
    } else if (token.equals("/") || token.equals("/=")) r = regex();
    else if (token.equals("`")) r = template();
    else if (take("true")) r = value(true);
    else if (take("false")) r = value(false);
    else if (take("null")) r = value(null);
    else if (token.startsWith("'") || token.startsWith("\"")) {
      r = value(decoded);
      advance();
    } else if (!token.isEmpty()
        && (Character.isDigit(token.charAt(0))
            || token.startsWith(".") && token.length() > 1 && Character.isDigit(token.charAt(1)))) {
      String literal = advance();
      if (literal.length() > 1
          && literal.charAt(0) == '0'
          && Character.isDigit(literal.charAt(1))) {
        if (builder != legacyBody) throw early("Invalid leading zero");
        if (literal.matches("[0-7]+")) literal = "0o" + literal;
      }
      if (literal.endsWith("n"))
        r = value(BigInts.parse(literal.substring(0, literal.length() - 1)));
      else {
        int radix =
            literal.length() > 2 && literal.charAt(0) == '0'
                ? switch (literal.charAt(1)) {
                  case 'x', 'X' -> 16;
                  case 'b', 'B' -> 2;
                  case 'o', 'O' -> 8;
                  default -> 10;
                }
                : 10;
        r =
            value(
                radix == 10
                    ? Double.parseDouble(literal)
                    : new java.math.BigInteger(literal.substring(2), radix).doubleValue());
      }
    } else {
      if (switch (token) {
        case ";", ",", ")", "]", "}", "=", "=>", "...", "?", "??", "*", ">", "&", ":" -> true;
        default -> false;
      }) throw early("Missing operand before " + token);
      String id = name();
      if (!construct && min == 1 && take("=")) {
        return assignment(id, true);
      }
      r = emit(Op.GET, builder.alloc(), 0, 0, id);
      if (!construct && min == 1 && COMPOUND.contains(token)) return compound(r, -1, id, true);
    }
    List<Integer> guards = null;
    while (true) {
      if (token.equals("`")) {
        if (guards != null) throw early("Optional tagged template");
        r = tagged(r, receiver);
        receiver = -1;
        continue;
      }
      if (ts && !lineBefore && take("!")) continue;
      if (ts
          && token.equals("<")
          && probe(
              () -> {
                group();
                return token.equals("(");
              })) group();
      boolean optional = take("?.");
      if (optional) {
        if (construct) throw early("Optional constructor");
        if (guards == null) guards = new ArrayList<>();
        guards.add(mark());
        emit(Op.OPTIONAL, 0, r, 0, null);
      }
      if (token.equals("[") || token.equals(".") || optional && !token.equals("(")) {
        Object key;
        if (take("[")) {
          key = expression(1);
          while (take(",")) key = expression(1);
          need("]");
        } else {
          if (!optional) need(".");
          if (parent && token.startsWith("#")) throw early("Private access on super");
          if (token.startsWith("#")) {
            usePrivate(token);
            key = new PrivateName(advance());
          } else {
            if (!identifier(token)) throw early("Invalid property name after dot");
            key = advance();
          }
        }
        if (parent) r = emit(Op.SUPER, builder.alloc(), 0, 0, true);
        if (guards != null && (token.equals("=") || COMPOUND.contains(token)))
          throw early("Invalid optional assignment");
        if (!construct && min == 1 && take("=")) {
          int receiverSlot = parent ? receiver + 1 : 0;
          int v = expression(1);
          emit(Op.PUT, receiverSlot, r, v, key);
          return v;
        }
        if (!parent) receiver = r;
        r = emit(Op.PROPERTY, builder.alloc(), r, parent ? receiver + 1 : 0, key);
        parent = false;
        if (!construct && min == 1 && COMPOUND.contains(token))
          return compound(r, receiver, key, false);
      } else if (!construct && !lineBefore && (token.equals("++") || token.equals("--"))) {
        if (guards != null) throw early("Invalid optional update");
        return update(r, advance(), false);
      } else if (take("(")) {
        var ref = builder.instructions.getLast();
        boolean direct = !construct && ref.op == Op.GET && ref.dest == r && "eval".equals(ref.data);
        if (direct) {
          builder.usesArguments = true;
          // Direct eval can introduce import() even if this script contains none.
          dynamicImport = true;
        }
        var args = callArguments();
        r =
            emit(
                construct ? Op.CONSTRUCT : direct ? Op.EVAL : Op.CALL,
                builder.alloc(),
                r,
                receiver,
                List.copyOf(args));
        construct = false;
        receiver = -1;
      } else {
        if (guards != null)
          for (int guard : guards) {
            var ins = builder.instructions.get(guard);
            builder.instructions.set(
                guard, new Instruction(Op.OPTIONAL, r, ins.left, 0, mark(), ins.offset));
          }
        return construct ? emit(Op.CONSTRUCT, builder.alloc(), r, -1, List.of()) : r;
      }
    }
  }
}
