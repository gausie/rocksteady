package ie.gaus.rocksteady.internal.compiler;

import static ie.gaus.rocksteady.internal.compiler.Lexer.idPart;
import static ie.gaus.rocksteady.internal.compiler.Lexer.identifier;
import static ie.gaus.rocksteady.internal.compiler.Lexer.terminator;

import ie.gaus.rocksteady.Engine;
import ie.gaus.rocksteady.ModuleResolver.Kind;
import ie.gaus.rocksteady.internal.builtins.BigInt;
import ie.gaus.rocksteady.internal.bytecode.TierPolicy;
import ie.gaus.rocksteady.internal.compiler.Instructions.Binding;
import ie.gaus.rocksteady.internal.compiler.Instructions.Code;
import ie.gaus.rocksteady.internal.compiler.Instructions.Handler;
import ie.gaus.rocksteady.internal.compiler.Instructions.Instruction;
import ie.gaus.rocksteady.internal.compiler.Instructions.Op;
import ie.gaus.rocksteady.internal.compiler.Instructions.ParameterShape;
import ie.gaus.rocksteady.internal.compiler.Instructions.SourceSpan;
import ie.gaus.rocksteady.internal.regexp.RegExp;
import ie.gaus.rocksteady.internal.runtime.GuestException;
import java.util.*;
import java.util.regex.*;

/** Recursive descent parser that emits register instructions as it consumes tokens. */
public final class ScriptCompiler extends Lexer {
  @Override
  boolean strictSyntax() {
    return strict();
  }

  // Everything from `class` to its closing brace is strict, including heritage, computed keys
  // and field initializers, which are parsed in the enclosing builder.
  private int strictRegion;

  boolean strict() {
    return builder.strict || strictRegion > 0;
  }

  @Override
  boolean moduleGoal() {
    return dependencies != null;
  }

  record Loop(int env, int step, int tryDepth, List<Integer> exits) {}

  private static final Set<String> COMPOUND =
      Set.of(
          "&&=", "||=", "??=", "+=", "-=", "**=", "*=", "/=", "%=", "<<=", ">>=", ">>>=", "|=",
          "&=", "^=");
  // Tokens that cannot follow a statement on the same line without a semicolon between them.
  private static final Set<String> CONTINUATIONS = Set.of("++", "--", "*", "|", "&&", ">>", "=>");
  private static final Set<String> RESERVED =
      Set.of(
          ("break case catch class const continue debugger default delete do else enum export"
                  + " extends false finally for function if import in instanceof let new null return"
                  + " super switch this throw true try typeof var void while with yield await")
              .split(" "));
  private final InstructionBuilder scriptBuilder = new InstructionBuilder();
  InstructionBuilder builder = scriptBuilder;
  public boolean directFunctionEval, allowSuperCall, allowSuperProperty;
  private DynamicNames names = new DynamicNames(Set.of());
  // Eval code that runs in a function's variable scope: a later eval can add or delete its vars.
  private boolean functionEval;
  private Map<String, Binding> scope;
  // A monotonic count lets nested loops detect possible captures in their entire
  // header and body without rescanning the same instructions at every nesting level.
  private int captureSites;

  final boolean ts;
  private final SourceText file;
  public boolean moduleSyntax, dynamicImport;

  public ScriptCompiler(String source) {
    this(source, false);
  }

  public ScriptCompiler(String source, boolean ts) {
    this(source, ts, false);
  }

  public ScriptCompiler(String source, boolean ts, boolean sloppy) {
    super(source);
    file = new SourceText(source);
    builder.strict = !sloppy;
    this.ts = ts;
    advance();
  }

  boolean take(String s) {
    if (!token.equals(s)) return false;
    if (end - pos != s.length() && keyword(s) && !source.startsWith(s, pos))
      throw early("Escaped keyword");
    advance();
    return true;
  }

  void need(String s) {
    if (!take(s)) throw syntax("Expected " + s);
  }

  // Sloppy code reads let as a name unless a binding follows it.
  private boolean letDeclaration() {
    return probe(
        () -> {
          advance();
          return identifier(token) && !token.equals("in") && !token.equals("instanceof")
              || token.equals("[")
              || token.equals("{");
        });
  }

  // A let that a single statement cannot hold. After a line break only let [ is a declaration;
  // otherwise let is a name and the statement ends there.
  private boolean letInSingleStatement() {
    return probe(
        () -> {
          advance();
          return token.equals("[")
              || !lineBefore && (identifier(token) && !token.equals("in") || token.equals("{"));
        });
  }

  // var, const, or a let that starts a declaration rather than naming a variable.
  private boolean declarationStart() {
    return token.equals("var")
        || token.equals("const")
        || token.equals("let") && (strict() || letDeclaration());
  }

  private boolean reserved(String id) {
    if (id.length() < 2) return false;
    return switch (id) {
      case "yield" -> strict() || builder.generator || builder.yieldRestricted;
      case "await" -> builder.async || builder.awaitRestricted || dependencies != null;
      case "let",
          "static",
          "implements",
          "interface",
          "package",
          "private",
          "protected",
          "public" ->
          strict();
      default -> keyword(id);
    };
  }

  // Each reserved word has 2 to 10 lowercase ASCII letters, so most names need no set lookup.
  private static boolean keyword(String id) {
    int length = id.length();
    if (length < 2 || length > 10) return false;
    char first = id.charAt(0);
    return first >= 'a' && first <= 'y' && RESERVED.contains(id);
  }

  // Each compound assignment operator has two or more characters and ends with =.
  private static boolean compoundOperator(String token) {
    int length = token.length();
    return length >= 2 && token.charAt(length - 1) == '=' && COMPOUND.contains(token);
  }

  String name() {
    if (identifier(token) && reserved(token)) throw early("Reserved identifier " + token);
    if (!identifier(token)) throw syntax("Expected identifier");
    return advance();
  }

  static final boolean SPECIALIZE = !TierPolicy.GENERIC;

  private int emit(Op op, int dest, int left, int right, Object data) {
    return emitAt(pos, op, dest, left, right, data);
  }

  private int emitAt(int offset, Op op, int dest, int left, int right, Object data) {
    if (op == Op.FUNCTION || op == Op.CLASS || op == Op.EVAL) captureSites++;
    if (SPECIALIZE && op == Op.BINARY)
      op =
          switch ((String) data) {
            case "+" -> Op.ADD;
            case "<" -> Op.LESS;
            default -> op;
          };
    if (op == Op.SET && strict() && ("eval".equals(data) || "arguments".equals(data)))
      throw early("Restricted assignment");
    if ((op == Op.GET || op == Op.SET) && "arguments".equals(data)) {
      if (builder.classInitializer) throw early("Arguments in class initializer");
      builder.usesArguments = true;
    }
    if (!builder.strict && (strictRegion > 0 || builder.strictPcs != null)) {
      if (builder.strictPcs == null) builder.strictPcs = new BitSet();
      builder.strictPcs.set(builder.instructions.size(), strictRegion > 0);
    }
    builder.instructions.add(new Instruction(op, dest, left, right, data, offset));
    return dest;
  }

  private int value(Object v) {
    return emit(Op.VALUE, builder.alloc(), 0, 0, v);
  }

  private int mark() {
    return builder.instructions.size();
  }

  void patch(int i, Object data) {
    var x = builder.instructions.get(i);
    builder.instructions.set(
        i, new Instruction(x.op(), x.dest(), x.left(), x.right(), data, x.offset()));
  }

  public record Dependency(
      String source,
      Map<String, String> imports,
      boolean star,
      Kind kind,
      Map<String, String> attributes,
      String namespace) {
    public Dependency {
      imports = Map.copyOf(imports);
      attributes = Map.copyOf(attributes);
    }

    public boolean deferred() {
      return kind == Kind.DEFERRED_IMPORT;
    }

    public boolean sourcePhase() {
      return kind == Kind.SOURCE_IMPORT;
    }

    public String type() {
      return attributes.get("type");
    }
  }

  private Map<String, String> importAttributes() {
    if (!take("with")) return Map.of();
    need("{");
    var attributes = new LinkedHashMap<String, String>();
    while (!take("}")) {
      if (decoded == null && !identifier(token)) throw early("Invalid import attribute key");
      String key = decoded == null ? token : decoded;
      advance();
      if (attributes.containsKey(key)) throw early("Duplicate import attribute " + key);
      need(":");
      if (decoded == null) throw early("Import attribute requires a string");
      attributes.put(key, decoded);
      advance();
      if (!take(",")) {
        need("}");
        break;
      }
    }
    return attributes;
  }

  public record ModuleCode(
      Code code,
      List<Dependency> dependencies,
      Map<String, String> exports,
      boolean topLevelAwait) {
    public ModuleCode(Code code, List<Dependency> dependencies, Map<String, String> exports) {
      this(
          code,
          List.copyOf(dependencies),
          Map.copyOf(exports),
          code.instructions().stream().anyMatch(i -> i.op() == Op.YIELD));
    }
  }

  private List<Dependency> dependencies;
  private Map<String, String> exports;

  public ModuleCode module() {
    if (leadingHtmlComment) throw early("HTML comment in module");
    builder.async = true;
    builder.strict = true;
    dependencies = new ArrayList<>();
    exports = new LinkedHashMap<>();
    Code code = compile();
    return new ModuleCode(code, dependencies, exports);
  }

  private void export(String external, String local) {
    if (exports.putIfAbsent(external, local) != null) throw early("Duplicate export " + external);
  }

  void endItem() {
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
    var attributes = importAttributes();
    if (!erased) {
      if (names.containsKey("eval") || names.containsKey("arguments"))
        throw early("Restricted import binding");
      Kind kind =
          sourcePhase ? Kind.SOURCE_IMPORT : deferred ? Kind.DEFERRED_IMPORT : Kind.STATIC_IMPORT;
      dependencies.add(new Dependency(spec, names, false, kind, attributes, namespace));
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
      var attributes = importAttributes();
      if (alias == null)
        dependencies.add(new Dependency(spec, Map.of(), true, Kind.RE_EXPORT, attributes, null));
      else {
        String local = "@namespace:" + alias;
        export(alias, local);
        dependencies.add(
            new Dependency(spec, Map.of(local, "*"), false, Kind.RE_EXPORT, attributes, local));
      }
      endItem();
      return;
    }
    if (decoded != null) throw early("Unexpected string after export");
    if (TypeScriptSyntax.typeDeclaration(this)) return;
    if (ts && take("type")) {
      if (!token.equals("{")) throw syntax("Expected type export");
      TypeScriptSyntax.group(this);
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
        dependencies.add(
            new Dependency(spec, mapping, false, Kind.RE_EXPORT, importAttributes(), null));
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

  public void evalContext(Set<String> privateNames, boolean initializer) {
    enclosingPrivateNames = privateNames;
    builder.classInitializer = initializer;
  }

  /**
   * Tells the parser of direct eval code where it runs: in a function's variable scope, and inside
   * a with statement.
   */
  public void evalScope(boolean function, boolean inWith) {
    functionEval = function;
    scriptBuilder.evalNames = function;
    scriptBuilder.inWith = inWith;
  }

  // The vars of sloppy eval code in a function, which a nested eval can delete.
  private boolean deletableVars() {
    return functionEval && builder == scriptBuilder && !builder.strict;
  }

  private void usePrivate(String id) {
    if (!privateUses.isEmpty()) privateUses.peek().add(id);
    else if (!enclosingPrivateNames.contains(id)) throw early("Undeclared private name");
  }

  public Code compile() {
    block(true);
    Code code = finish(List.of()).withSpan(new SourceSpan(file, 0, source.length()));
    Set<Integer> marked = names.recompile();
    if (marked == null) return code;
    var parser = again(source, marked);
    code = parser.compile();
    moduleSyntax = parser.moduleSyntax;
    dynamicImport = parser.dynamicImport;
    return code;
  }

  // A parser for the same source that marks the functions with a sloppy direct eval from the
  // start. See DynamicNames.
  private ScriptCompiler again(String source, Set<Integer> evalFunctions) {
    var parser = new ScriptCompiler(source, ts, !scriptBuilder.strict);
    parser.names = new DynamicNames(evalFunctions);
    parser.directFunctionEval = directFunctionEval;
    parser.allowSuperCall = allowSuperCall;
    parser.allowSuperProperty = allowSuperProperty;
    parser.enclosingPrivateNames = enclosingPrivateNames;
    parser.scriptBuilder.classInitializer = scriptBuilder.classInitializer;
    parser.functionEval = functionEval;
    parser.scriptBuilder.evalNames = scriptBuilder.evalNames;
    parser.scriptBuilder.inWith = scriptBuilder.inWith;
    parser.sourceStart = sourceStart;
    parser.commonJSBody = commonJSBody;
    return parser;
  }

  @SuppressWarnings("unchecked")
  private Code finish(List<String> params) {
    // A parameter or top-level lexical binding named arguments replaces the arguments object.
    if (builder.usesArguments
        && !builder.arrow
        && (params.contains("arguments")
            || ((Map<?, ?>) builder.instructions.getFirst().data()).containsKey("arguments")))
      builder.usesArguments = false;
    // Parameters with defaults or patterns have their names in a scope of their own.
    Collection<String> parameterNames =
        builder.nonSimple
            ? ((Map<String, ?>) builder.instructions.getFirst().data()).keySet()
            : params;
    Set<String> blockFunctions =
        builder.blockFunctions.resolve(builder.instructions, parameterNames);
    // Function code declares them as vars. Script and eval code decide when they start. A var
    // named arguments would hide the arguments object, except in a body below parameters with
    // defaults or patterns, where the var starts as a copy of it.
    if (builder != root)
      for (String id : blockFunctions)
        if (!id.equals("arguments") || builder.nonSimple && !builder.arrow) builder.vars.add(id);
    DynamicNames.strictReads(builder, builder.strictPcs);
    names.finished(builder);
    List<String> parameters = List.copyOf(params);
    List<Instruction> body;
    // For a pending body, the count before the lowering. Code.registers() gives the count after it.
    int registers = builder.registers;
    Set<String> vars = Set.copyOf(builder.vars);
    if (builder == root) {
      // Script code has no register locals, and it runs at once.
      markStrict(builder, strict());
      body = List.copyOf(builder.instructions);
      builder.instructions = List.of();
    } else body = new LocalLowering.Pending(builder, vars, parameters, strict());
    return new Code(
        parameters,
        builder.nonSimple ? builder.shape : new ParameterShape(true, params.size(), false),
        builder.generator,
        builder.async,
        builder.usesArguments,
        builder.arrow,
        builder.classInitializer,
        strict(),
        vars,
        builder == root ? Set.copyOf(blockFunctions) : Set.of(),
        registers,
        body,
        null);
  }

  // Marks the instructions that must know if their code is strict. A class heritage or a computed
  // key in sloppy code is strict code, but it runs in the frame of the sloppy function.
  static void markStrict(InstructionBuilder builder, boolean strict) {
    var pcs = builder.strictPcs;
    if (!strict && pcs == null) return;
    var body = builder.instructions;
    for (int pc = 0; pc < body.size(); pc++) {
      var i = body.get(pc);
      if (Instructions.MODAL.contains(i.op()) && (strict || pcs.get(pc)))
        body.set(
            pc, new Instruction(i.op(), i.dest(), i.left(), i.right(), i.data(), i.offset(), true));
    }
  }

  private void declare(String id, Binding binding) {
    // Hoisted functions are created by ENTER and never emit FUNCTION.
    if (binding.function() != null) captureSites++;
    if (strict() && (id.equals("eval") || id.equals("arguments")))
      throw early("Restricted binding");
    var previous = scope.putIfAbsent(id, binding);
    if (previous == null) return;
    // Top-level function declarations are var-scoped in scripts and function bodies.
    if (previous.function() != null
        && binding.function() != null
        && builder.varScopes.size() == 1
        && (builder != scriptBuilder || dependencies == null)
        && (!builder.classInitializer || builder.arrow)) {
      scope.put(id, binding);
      return;
    }
    // Sloppy code may repeat a plain function declaration in a block (Annex B.3.3).
    if (!strict() && plainFunction(previous) && plainFunction(binding)) {
      scope.put(id, binding);
      return;
    }
    throw early("Duplicate binding " + id);
  }

  private static boolean plainFunction(Binding binding) {
    var code = binding.function();
    return code != null && !code.generator() && !code.async();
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
    var lexical = scope;
    // Functions directly in a body are var-scoped, so only other declarations there count.
    builder.blockFunctions.enter(
        builder.varScopes.size() == 1
            ? id -> lexical.get(id) instanceof Binding b && b.function() == null
            : lexical::containsKey);
    int start = mark();
    boolean parameterBody = builder.nonSimple && builder.varScopes.size() == 1;
    emit(Op.ENTER, 0, parameterBody ? 1 : 0, 0, null);

    List<Cleanup> cleanups = null;
    boolean directives = start == 0 || parameterBody, legacyPrologue = false;
    while (!token.isEmpty() && !token.equals("}")) {
      if (TypeScriptSyntax.typeDeclaration(this)) continue;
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
      boolean escape = legacyEscape;
      int before = mark();
      statement(true);
      directives =
          directives
              && (first.startsWith("'") || first.startsWith("\""))
              && mark() == before + (builder == scriptBuilder && dependencies == null ? 2 : 1);
      legacyPrologue |= directives && escape;
      if (directives && (first.equals("'use strict'") || first.equals("\"use strict\""))) {
        // A directive earlier in the same prologue was accepted before strictness was known.
        if (!strict() && legacyPrologue) throw early("Legacy numeric escape");
        builder.strict = true;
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
          && (b.function() == null
              || start != 0 && !parameterBody
              || script && dependencies != null)) throw early("Conflicting var " + id);
    }
    if (parameterBody) {
      Map<?, ?> params = (Map<?, ?>) builder.instructions.getFirst().data();
      for (var binding : scope.entrySet())
        if (binding.getValue().function() == null && params.containsKey(binding.getKey()))
          throw early("Parameter redeclared");
    }
    patch(start, Map.copyOf(scope));
    // Only nested blocks with lexical declarations allocate an environment.
    if (start != 0 && !scope.isEmpty()) emit(Op.LEAVE, 0, 0, 0, null);
    builder.blockFunctions.exit();
    scope = parent;
  }

  public record PrivateName(String id) {}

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

  public record Decorator(int function, int receiver) {}

  public record ClassMethod(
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

  public enum InferredName {
    FIELD
  }

  private void inferClassName(Object key) {
    ClassBody body = (ClassBody) builder.instructions.getLast().data();
    patch(
        mark() - 1,
        new ClassBody(
            null, key, body.constructor, body.methods, body.base, body.implicit, body.decorators));
  }

  public record ClassBody(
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
    strictRegion++;
    try {
      return strictClassBody(declaration, decorators);
    } finally {
      strictRegion--;
    }
  }

  private int strictClassBody(boolean declaration, List<Decorator> decorators) {
    int classStart = lastEnd - 5;
    if (declaration && (token.equals("{") || token.equals("extends")))
      throw early("Missing class name");
    String id = (token.equals("{") || token.equals("extends")) && !declaration ? null : name();
    if (declaration) declare(id, new Binding(false, null));
    // The class name is in the temporal dead zone during heritage and computed keys.
    if (id != null) emit(Op.ENTER, 0, 0, 0, Map.of(id, new Binding(true, null)));
    if (ts && token.equals("<")) TypeScriptSyntax.group(this);
    int base = take("extends") ? expression(13) : -1;
    if (ts && take("implements")) {
      do {
        TypeScriptSyntax.type(this);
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
        InstructionBuilder parent = builder;
        builder = new InstructionBuilder();
        names.nested(parent, builder, pos);
        builder.strict = true;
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
        TypeScriptSyntax.annotation(this);
        Code init = null;
        if (take("=")) {
          InstructionBuilder parent = builder;
          builder = new InstructionBuilder();
          names.nested(parent, builder, pos);
          builder.strict = true;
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
      if (kind == Op.GETTER && !code.params().isEmpty()
          || kind == Op.SETTER && (code.params().size() != 1 || code.shape().rest()))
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
              ParameterShape.NONE,
              false,
              false,
              false,
              false,
              false,
              true,
              Set.of(),
              Set.of(),
              0,
              List.of(new Instruction(Op.ENTER, 0, 0, 0, Map.of(), pos)),
              null);
    constructor = constructor.withSpan(new SourceSpan(file, Math.max(0, classStart), lastEnd));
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

  // In a lookahead, the groups that a scan passed. Each lookahead at an outer bracket scans the
  // inner groups, so without these the parse time grows with the square of the nesting. The
  // tokens depend only on the offset, so a lookahead can skip a group that it knows.
  private GroupEnds groups;
  // The deepest nesting since the start of the group scan in progress.
  private int peak;

  void bindingGroup() {
    enter();
    int start = pos, outerPeak = peak;
    if (probing > 0) {
      if (groups == null) groups = new GroupEnds(source.length());
      long known = groups.get(start);
      if (known < 0) known = groups.scan(source, start, NESTING - depth);
      if (known >= 0 && depth + GroupEnds.nesting(known) <= NESTING) {
        peak = Math.max(outerPeak, depth + GroupEnds.nesting(known));
        end = GroupEnds.end(known);
        advance();
        depth--;
        return;
      }
    }
    peak = depth;
    // A lookahead reads only the brackets in a group, not the spelling of its names.
    if (probing > 0) skipNames++;
    String close =
        switch (advance()) {
          case "[" -> "]";
          case "{" -> "}";
          default -> ")";
        };
    // Whether a slash here starts a regular expression and not a division. GroupEnds.scan uses
    // the same rule, so both scans find the same end.
    boolean operand = true, dot = false;
    while (!token.equals(close)) {
      String t = token;
      int from = pos, to = end;
      char c = t.isEmpty() ? 0 : t.charAt(0);
      boolean single = t.length() == 1;
      if (c == 0 || single && (c == ')' || c == ']' || c == '}')) throw syntax("Missing " + close);
      if (c == '`') {
        skipTemplate();
        operand = false;
      } else if (single && (c == '(' || c == '[' || c == '{')) {
        bindingGroup();
        operand = false;
      } else if (c == '/' && operand) {
        skipRegex();
        operand = false;
      } else {
        advance();
        operand =
            switch (c) {
              case '"', '\'' -> false;
              // A postfix update is the usual case of ++ or --.
              case '+', '-' -> single || t.charAt(1) == '=';
              case '.' -> single || t.charAt(1) == '.';
              default ->
                  Lexer.digit(c)
                      ? false
                      : Lexer.asciiStart(c) || c > 127 || c == '#'
                          ? !dot && GroupEnds.regexAfter(source, from, to)
                          : true;
            };
        dot = t.equals(".") || t.equals("?.");
        continue;
      }
      dot = false;
    }
    // The token after the group is a real token, because the caller reads it.
    if (probing > 0) skipNames--;
    advance();
    if (probing > 0) {
      if (groups == null) groups = new GroupEnds(source.length());
      groups.put(start, lastEnd, peak - depth);
    }
    peak = Math.max(outerPeak, peak);
    depth--;
  }

  private boolean pattern() {
    return token.equals("[") || token.equals("{");
  }

  public record NamedFunction(String id, Code code) {}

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
        && last.dest() == result
        && (mark() == start + 1 || classExpression && last.op() == Op.CLASS)
        && (last.op() == Op.FUNCTION && last.data() instanceof Code
            || last.op() == Op.CLASS && ((ClassBody) last.data()).name == null)) {
      if (last.op() == Op.CLASS) inferClassName(key);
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
    bindValue(id, input, mode, -1);
  }

  // A reference is the register of a RESOLVE that ran before the value was fetched, or -1.
  private void bindValue(String id, int input, String mode, int reference) {
    switch (mode) {
      case "var" -> {
        if (strict() && (id.equals("eval") || id.equals("arguments")))
          throw early("Restricted var binding");
        if (builder.exportingVars) export(id, id);
        builder.vars.add(id);
        for (var names : builder.varScopes) names.add(id);
        emit(Op.SET, 0, input, reference + 1, id);
      }
      case "assign" -> emit(Op.SET, 0, input, reference + 1, id);
      default -> {
        if ((mode.equals("let") || mode.equals("const")) && id.equals("let"))
          throw early("Lexical binding named let");
        declare(id, new Binding(mode.equals("const"), null));
        emit(Op.INIT, 0, input, 0, id);
      }
    }
  }

  private void binding(int input, String mode, boolean defaults) {
    boolean head = loopHead;
    loopHead = false;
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
      if (last.dest() == input
          && (last.op() == Op.STEP
              || last.op() == Op.REST
              || last.op() == Op.COPY
              || last.op() == Op.PROPERTY && defaults)) fetch = builder.instructions.removeLast();
      int start = mark(), target = primary(2);
      var ref = builder.instructions.getLast();
      for (int i = start; i < mark(); i++) {
        var op = builder.instructions.get(i);
        if (op.op() == Op.OPTIONAL && op.dest() == target)
          throw early("Optional chain in assignment pattern");
      }
      if (ref.op() == Op.IMPORT) throw early("Invalid import assignment target");
      if (ref.dest() == target && ref.op() == Op.GET) {
        builder.instructions.removeLast();
        String id = (String) ref.data();
        int reference = head ? -1 : targetReference(id, mode);
        if (fetch != null) builder.instructions.add(fetch);
        depth--;
        bindValue(id, defaults ? fallback(input, id) : input, mode, reference);
        return;
      }
      if (head && callTarget(target)) {
        invalidTarget(ref);
        depth--;
        return;
      }
      if (ref.dest() != target || ref.op() != Op.PROPERTY)
        throw early("Invalid assignment reference");
      builder.instructions.removeLast();
      if (fetch != null) builder.instructions.add(fetch);
      int value = defaults ? fallback(input, null) : input;
      emit(Op.PUT, ref.right(), ref.left(), value, ref.data());
    } else if (!pattern()) {
      String id = name();
      if (mode.equals("param")) TypeScriptSyntax.parameterType(this);
      int reference = head ? -1 : resolveBeforeFetch(id, mode, input, defaults);
      bindValue(id, defaults ? fallback(input, id) : input, mode, reference);
    } else {
      int start = pos;
      bindingGroup();
      if (mode.equals("param")) TypeScriptSyntax.annotation(this);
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

  // A destructuring target is resolved before its value is fetched. Where the result can differ
  // from a search at the end, this emits the RESOLVE and returns its register, or else -1.
  private int targetReference(String id, String mode) {
    boolean once =
        switch (mode) {
          case "var" -> builder.withDepth > 0 || deletableVars();
          case "assign" -> !stable(id) && names.dynamic(builder);
          default -> false;
        };
    return once ? emit(Op.RESOLVE, builder.alloc(), 0, 0, id) : -1;
  }

  // Likewise when the instruction that fetched the value is already emitted: it moves after.
  private int resolveBeforeFetch(String id, String mode, int input, boolean defaults) {
    Instruction fetch = null;
    var last = builder.instructions.getLast();
    if (last.dest() == input
        && (last.op() == Op.STEP
            || last.op() == Op.REST
            || last.op() == Op.COPY
            || last.op() == Op.PROPERTY && defaults)) fetch = builder.instructions.removeLast();
    int reference = targetReference(id, mode);
    if (fetch != null) builder.instructions.add(fetch);
    return reference;
  }

  private boolean stable(String id) {
    return DynamicNames.stable(builder, scope, id, deletableVars());
  }

  // Replaces the GET of id just emitted, for a compound assignment or update that writes back to
  // the binding it read. Returns the register of the reference, or -1 for the static form.
  private int resolveOnce(int value, String id) {
    if (stable(id) || !names.dynamic(builder)) return -1;
    var get = builder.instructions.removeLast();
    int reference = emitAt(get.offset(), Op.RESOLVE, builder.alloc(), 0, 0, id);
    emitAt(get.offset(), Op.GET_RESOLVED, value, reference, Instructions.RESOLVED_VALUE, id);
    return reference;
  }

  // A call through a name that a with object can hold passes that object as this. Replaces the
  // GET of the callee just emitted and returns the register of the this value, or -1.
  private int withReceiver(int fn) {
    var get = builder.instructions.getLast();
    if (get.op() != Op.GET || get.dest() != fn) return -1;
    String id = (String) get.data();
    if (!DynamicNames.withObject(builder) || DynamicNames.stable(builder, scope, id, false))
      return -1;
    builder.instructions.removeLast();
    int reference = emitAt(get.offset(), Op.RESOLVE, builder.alloc(), 0, 0, id);
    emitAt(get.offset(), Op.GET_RESOLVED, fn, reference, Instructions.RESOLVED_VALUE, id);
    return emitAt(
        get.offset(), Op.GET_RESOLVED, builder.alloc(), reference, Instructions.RESOLVED_THIS, id);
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
        int reference = resolveBeforeFetch(id, mode, item, true);
        bindValue(id, fallback(item, id), mode, reference);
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
    TypeScriptSyntax.annotation(this);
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
        int length = -1;
        while (!take(")")) {
          boolean rest = take("...");
          boolean defaulted =
              !rest
                  && probe(
                      () -> {
                        if (pattern()) bindingGroup();
                        else name();
                        TypeScriptSyntax.parameterType(this);
                        return token.equals("=");
                      });
          if ((rest || defaulted) && length < 0) length = params.size();
          // No source identifier can have this name. The parameter scope copies the value from it.
          String id = (rest ? "..." : defaulted ? "@=" : "@") + params.size();
          params.add(id);
          binding(emit(Op.GET, builder.alloc(), 0, 0, id), "param", !rest);
          builder.shape = new ParameterShape(false, length < 0 ? params.size() : length, rest);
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
      if (params.contains(id) && (strict() || builder.arrow || builder.method))
        throw early("Duplicate parameter");
      params.add(id);
      TypeScriptSyntax.parameterType(this);
      if (token.equals("=")) continue;
      if (!take(",")) {
        need(")");
        break;
      }
    }
    return params;
  }

  private boolean commonJSBody;
  // Whether the expression that called primary allows in. See expression.
  private boolean primaryNoIn;

  public record CommonJSCode(Code code, Set<String> declaredNames) {}

  public static CommonJSCode commonJS(String id, String body, boolean typescript, boolean strict) {
    if (body.startsWith("\ufeff")) body = body.substring(1);
    if (body.startsWith("#!")) body = "//" + body.substring(2);
    // Parse exactly one function. Extra statements cannot escape the wrapper.
    String prefix = "(exports,require,module,__filename,__dirname){\n";
    String source = prefix + body + "\n}";
    try {
      var parser = new ScriptCompiler(source, typescript, !strict);
      parser.sourceStart = prefix.length();
      parser.commonJSBody = true;
      var code = parser.function(false, false, 0);
      if (!parser.token.isEmpty()) throw parser.syntax("Invalid CommonJS body");
      if (parser.names.recompile() instanceof Set<Integer> marked)
        code = parser.again(source, marked).function(false, false, 0);
      // The first scope carries top-level lexical declarations, including functions.
      // Function-scoped var declarations may also occur inside nested statements.
      var lexical = (Map<?, ?>) code.instructions().getFirst().data();
      var names = new HashSet<>(code.vars());
      for (Object key : lexical.keySet()) names.add((String) key);
      return new CommonJSCode(code, Set.copyOf(names));
    } catch (GuestException e) {
      throw e.inSource(id, source, true);
    }
  }

  public static Code dynamicFunction(
      String parameters, String body, boolean generator, boolean async, boolean sloppy) {
    String prefix = "(" + parameters + "\n)";
    ScriptCompiler check = new ScriptCompiler(prefix, false, sloppy);
    check.parameters();
    if (!check.token.isEmpty()) throw check.syntax("Invalid function parameters");
    ScriptCompiler parser = new ScriptCompiler(prefix + "{\n" + body + "\n}", false, sloppy);
    Code code = parser.function(generator, async, 0);
    if (!parser.token.isEmpty()) throw parser.syntax("Invalid function body");
    if (parser.names.recompile() instanceof Set<Integer> marked)
      code = parser.again(parser.source, marked).function(generator, async, 0);
    String full =
        (async ? "async " : "")
            + (generator ? "function* anonymous" : "function anonymous")
            + prefix
            + " {\n"
            + body
            + "\n}";
    return code.withSpan(new SourceSpan(new SourceText(full), 0, full.length()));
  }

  private Code function(boolean generator, boolean async, int start) {
    return function(generator, async, start, false, false);
  }

  private Code function(
      boolean generator, boolean async, int start, boolean method, boolean derived) {
    if (ts && token.equals("<")) TypeScriptSyntax.group(this);
    var parent = builder;
    builder = new InstructionBuilder();
    names.nested(parent, builder, start);
    builder.strict = parent.strict || strictRegion > 0;
    builder.generator = generator;
    builder.async = async;
    builder.method = method;
    builder.derivedConstructor = derived;
    builder.formal = true;
    if (!token.equals("(")) throw early("Missing function parameter list");
    var params = parameters();
    builder.params = Set.copyOf(params);
    builder.formal = false;
    TypeScriptSyntax.annotation(this);
    if (!take("{")) throw early("Missing function body");
    block(false);
    if (strict()) strictParameters(params);
    else {
      // Only the last simple binding for a repeated name is visible.
      for (int i = 0; i < params.size(); i++)
        if (params.lastIndexOf(params.get(i)) != i) params.set(i, "#duplicate" + i);
    }
    var bindings = (Map<?, ?>) builder.instructions.getFirst().data();
    for (String param : params)
      if (bindings.get(param) instanceof Binding binding && binding.function() == null)
        throw early("Parameter redeclared");
    var code = finish(params).withSpan(new SourceSpan(file, start, lastEnd));
    builder = parent;
    return code;
  }

  // A body's directive makes its simple parameters strict after they were parsed.
  private void strictParameters(List<String> params) {
    if (new HashSet<>(params).size() != params.size()) throw early("Duplicate parameter");
    for (String p : params)
      if (p.equals("arguments") || p.equals("eval") || strictReserved(p))
        throw early("Restricted parameter");
  }

  private static boolean strictReserved(String id) {
    return switch (id) {
      case "yield",
          "let",
          "static",
          "implements",
          "interface",
          "package",
          "private",
          "protected",
          "public" ->
          true;
      default -> false;
    };
  }

  // Likewise a function's own name, which was parsed in the enclosing context.
  private void functionName(String id, Code code) {
    if (id != null
        && code.strict()
        && (id.equals("eval") || id.equals("arguments") || strictReserved(id)))
      throw early("Restricted function name");
  }

  // Nested productions that the parser accepts. Each one recurses on the JVM stack, so a deeper
  // source gives a SyntaxError and not a StackOverflowError.
  private static final int NESTING = 200;

  void enter() {
    if (++depth > NESTING) throw syntax("Nesting limit");
    if (depth > peak) peak = depth;
  }

  private boolean legacyDeclaration() {
    return !strict()
        && token.equals("function")
        && probe(
            () -> {
              advance();
              return !token.equals("*");
            });
  }

  // A function declaration as the body of an if in sloppy code acts as if a block held it
  // (Annex B.3.4).
  private void ifBody() {
    if (!legacyDeclaration()) {
      statement(false);
      return;
    }
    var parent = scope;
    scope = new LinkedHashMap<>();
    builder.varScopes.push(new HashSet<>());
    builder.blockFunctions.enter(scope::containsKey);
    int start = mark();
    emit(Op.ENTER, 0, 0, 0, null);
    statement(true);
    patch(start, Map.copyOf(scope));
    emit(Op.LEAVE, 0, 0, 0, null);
    builder.blockFunctions.exit();
    builder.varScopes.pop();
    scope = parent;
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
    if (!lexical.isEmpty()) {
      builder.varScopes.push(new HashSet<>());
      builder.blockFunctions.enter(lexical::contains);
    }
    statement(false);
    if (!lexical.isEmpty()) {
      builder.blockFunctions.exit();
      if (!Collections.disjoint(lexical, builder.varScopes.pop()))
        throw early("Loop binding redeclared in body");
    }
    builder.loop = parent;
    builder.iteration = iteration;
  }

  // Preserve the step charge, jump targets and source position as in local lowering.
  private void skipRebind(int pc) {
    var code = builder.instructions;
    code.set(pc, new Instruction(Op.LOCALS, 0, 0, 0, null, code.get(pc).offset()));
  }

  private void loopBody(int step, int done, List<String> labels, Set<String> lexical) {
    int env = emit(Op.SAVE_ENV, builder.alloc(), 0, 0, null);
    Loop loop = new Loop(env, step, builder.tryDepth, new ArrayList<>());
    iterationBody(loop, labels, lexical);
    emit(Op.JUMP, 0, 0, 0, step);
    patch(done, mark());
    for (int exit : loop.exits) patch(exit, mark());
  }

  // Declarators of the last var statement.
  private int varDeclarators;
  // Parsing the head of a for statement that may be for (var x = value in object).
  private boolean initializedVar;

  // Where x starts in a sloppy for (var x = value in object), which Annex B allows, or -1.
  private int initializedVarTarget() {
    if (strict()) return -1;
    int[] target = {-1};
    boolean match =
        probe(
            () -> {
              advance();
              target[0] = pos;
              name();
              return token.equals("=");
            });
    return match ? target[0] : -1;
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
    String mode = resource ? "const" : declarationStart() ? advance() : "assign";
    int lhs = pos;
    scanLoopTarget(!mode.equals("assign"));
    forEachLoop(await, resource, asyncResource, labels, mode, lhs);
  }

  // The head up to in or of is parsed. lhs is where the target starts.
  private void forEachLoop(
      boolean await,
      boolean resource,
      boolean asyncResource,
      List<String> labels,
      String mode,
      int lhs) {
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
    if (!await) {
      finish = mark();
      value = emit(Op.NEXT, builder.alloc(), it, 0, null);
    } else {
      int result = emit(Op.PULL, builder.alloc(), it, 0, null);
      result = emit(Op.YIELD, builder.alloc(), result, 0, "await");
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
    loopHead = true;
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

  private static final Set<String> CONTROL = Set.of("while", "do", "for", "if", "switch", "with");

  private boolean labelAhead() {
    int i = afterSpaces();
    if (i == source.length()) return false;
    char c = source.charAt(i);
    if (c == ':') return true;
    if (c != '/' && c > ' ' && c < 127) return false;
    return probe(
        () -> {
          advance();
          return token.equals(":");
        });
  }

  private void statementBody(boolean declarations, boolean forInitializer) {
    if (token.isEmpty()) throw early("Missing statement body");
    if (dependencies != null && (source.startsWith("<!--", pos) || source.startsWith("-->", pos)))
      throw early("HTML comment in module");
    if (identifier(token)
        && (!reserved(token) || token.equals("yield") || token.equals("await"))
        && labelAhead()) {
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
      // A labelled function is never the body of an if or a loop, however many labels it has.
      statement(declarations && (legacyDeclaration() || identifier(token) && labelAhead()));
      for (int exit : target.exits) patch(exit, mark());
      builder.labels.remove(label);
      return;
    }
    List<String> labels = builder.pendingLabels;
    builder.pendingLabels = null;
    if (builder == scriptBuilder && CONTROL.contains(token))
      emit(Op.RESULT, 0, value(Engine.UNDEFINED), 0, null);
    if (resourceStart(false)) throw early("Resource declaration outside a block or module");
    if (token.equals("with")) {
      if (strict()) throw early("Strict with statement");
      advance();
      if (!take("(")) throw early("Missing opening parenthesis in statement");
      int obj = sequence();
      need(")");
      emit(Op.ENTER, 0, -1, obj, Map.of());
      builder.withDepth++;
      builder.hasWith = true;
      statement(false);
      builder.withDepth--;
      emit(Op.LEAVE, 0, 0, 0, null);
      return;
    }
    if (!declarations
        && (token.equals("class")
            || token.equals("const")
            || token.equals("let") && letInSingleStatement()))
      throw early("Lexical declaration in single statement");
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
      if (token.equals("=") || compoundOperator(token))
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
            boolean declaration = !resource && declarationStart();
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
      boolean lexical =
          resource
              || token.equals("let") && (strict() || letDeclaration())
              || token.equals("const");
      int before = captureSites, firstRebind = -1;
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
        } else if (!resource) {
          firstRebind = mark();
          emit(Op.REBIND, 0, 0, 0, null);
        }
      } else if (token.equals("var")) {
        int target = initializedVarTarget();
        initializedVar = target >= 0;
        statementBody(false, true);
        initializedVar = false;
        if (token.equals("in")) {
          if (target < 0 || varDeclarators != 1) throw early("Initializer in for-in declaration");
          builder.noIn = false;
          forEachLoop(false, false, false, labels, "var", target);
          return;
        }
      } else if (!take(";")) {
        sequence();
        forSeparator();
      }
      builder.noIn = false;
      int test = mark();
      int cond = token.equals(";") ? value(true) : sequence();
      forSeparator();
      int done = mark();
      emit(Op.FALSE, 0, cond, 0, null);
      int body = mark();
      emit(Op.JUMP, 0, 0, 0, null);
      int step = mark();
      if (lexical && !resource) emit(Op.REBIND, 0, 0, 0, null);
      if (!token.equals(")")) {
        sequence();
      }
      if (token.equals(";")) throw early("Extra for loop separator");
      need(")");
      emit(Op.JUMP, 0, 0, 0, test);
      patch(body, mark());
      loopBody(step, done, labels, lexical ? scope.keySet() : Set.of());
      if (firstRebind >= 0 && SPECIALIZE && before == captureSites) {
        // No closure or direct eval can observe the identity of this iteration's bindings.
        skipRebind(firstRebind);
        skipRebind(step);
      }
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
      int test = sequence();
      need(")");
      take(";");
      emit(Op.TRUE, 0, test, 0, start);
      for (int exit : loop.exits) patch(exit, mark());
      return;
    }
    if (take("switch")) {
      if (!take("(")) throw early("Missing opening parenthesis in statement");
      int input = sequence();
      need(")");
      if (!take("{")) throw early("Missing switch block");
      var previousScope = scope;
      scope = new LinkedHashMap<>();
      builder.varScopes.push(new HashSet<>());
      builder.blockFunctions.enter(scope::containsKey);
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
          int candidate = sequence();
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
        while (!token.equals("case") && !token.equals("default") && !token.equals("}")) {
          // A plain break straight in a clause is a jump. A labelled one, or anything malformed,
          // takes the general path.
          if (token.equals("break")
              && probe(
                  () -> {
                    advance();
                    return lineBefore || token.equals(";") || token.equals("}");
                  })) {
            advance();
            take(";");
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
      builder.blockFunctions.exit();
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
                || strict() && (token.equals("arguments") || token.equals("eval")))
              throw early("Invalid catch parameter");
            param = name();
            TypeScriptSyntax.annotation(this);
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
          unpack(input, "catch");
          patch(catcher, Map.copyOf(scope));
          builder.blockFunctions.enter(scope::containsKey);
          seek(body);
        }
        block(false);
        if (patternStart >= 0) {
          builder.blockFunctions.exit();
          scope = outer;
        }
        if (param != null
            && ((Map<?, ?>) builder.instructions.get(catcher).data()).containsKey(param))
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
      int cond = sequence();
      need(")");
      int branch = mark();
      emit(Op.FALSE, 0, cond, 0, null);
      ifBody();
      if (take("else")) {
        int jump = mark();
        emit(Op.JUMP, 0, 0, 0, null);
        patch(branch, mark());
        ifBody();
        patch(jump, mark());
      } else patch(branch, mark());
      return;
    }
    if (take("while")) {
      int start = mark();
      if (!take("(")) throw early("Missing opening parenthesis in statement");
      int cond = sequence();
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
      functionName(id, functionCode);
      declare(id, new Binding(false, functionCode));
      if (!strict() && !generator && !async && builder.blockFunctions.inBlock()) {
        builder.blockFunctions.declare(id, mark());
        emitAt(fnStart, Op.HOIST, 0, 0, 0, id);
      }
      return;
    }
    if (token.equals("throw")) {
      advance();
      if (lineBefore) throw early("Line break after throw");
      int arg = sequence();
      emitAt(fnStart, Op.THROW, 0, arg, 0, null);
    } else if (take("var")) {
      varDeclarators = 0;
      do {
        varDeclarators++;
        if (pattern()) {
          declarationPattern("var");
          continue;
        }
        if (token.equals("=") || token.equals("--") || token.equals("++"))
          throw early("Invalid variable binding");
        String id = name();
        TypeScriptSyntax.annotation(this);
        if (strict() && (id.equals("eval") || id.equals("arguments")))
          throw early("Restricted var binding");
        if (builder.exportingVars) export(id, id);
        builder.vars.add(id);
        for (var names : builder.varScopes) names.add(id);
        if (take("=")) {
          int reference = targetReference(id, "var");
          int rhs = named(id);
          emit(Op.SET, 0, rhs, reference + 1, id);
        }
      } while (take(","));
    } else if (declarations
        && (token.equals("let") && source.startsWith("let", pos) && (strict() || letDeclaration())
            || token.equals("const"))) {
      boolean constant = advance().equals("const");
      do {
        if (pattern()) {
          declarationPattern(constant ? "const" : "let");
          continue;
        }
        String id = name();
        if (id.equals("let")) throw early("Lexical binding named let");
        TypeScriptSyntax.annotation(this);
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
      int r = bare ? value(Engine.UNDEFINED) : sequence();
      if (builder.async && builder.generator && !bare)
        r = emit(Op.YIELD, builder.alloc(), r, 0, "await");
      emit(Op.RETURN, 0, r, 0, null);
      if (newline) return;
    } else {
      int r = sequence();
      if (builder == scriptBuilder && dependencies == null) emit(Op.RESULT, 0, r, 0, null);
    }
    if (forInitializer && token.equals("of")) throw early("Initializer in for-of declaration");
    if (forInitializer && token.equals("in")) return;
    if (!lineBefore
        && !token.isEmpty()
        && (token.equals(":")
            || token.startsWith("'")
            || token.startsWith("\"")
            || Character.isDigit(token.charAt(0)))) throw early("Missing statement separator");
    if (!take(";") && !lineBefore && !token.equals("}") && !token.isEmpty()) {
      if (identifier(token) || compoundOperator(token) || CONTINUATIONS.contains(token))
        throw early("Invalid statement continuation");
      throw syntax("Expected ;");
    }
  }

  final InstructionBuilder root = builder;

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
    if (ts && token.equals("<")) TypeScriptSyntax.group(this);
    InstructionBuilder parent = builder;
    builder = new InstructionBuilder();
    names.nested(parent, builder, arrowStart);
    builder.strict = parent.strict || strictRegion > 0;
    builder.async = async;
    builder.arrow = true;
    builder.method = parent.method;
    builder.derivedConstructor = parent.derivedConstructor;
    builder.classInitializer = parent.classInitializer;
    builder.topArrow = parent == scriptBuilder || parent.topArrow;
    builder.formal = true;
    builder.awaitRestricted =
        parent.async || parent.awaitRestricted || parent.classInitializer && !parent.arrow;
    // Arrow parameters keep the enclosing generator's yield, the body does not.
    builder.yieldRestricted = parent.generator || parent.yieldRestricted;
    if (params.isEmpty()) {
      if (token.equals("(")) params.addAll(parameters());
      else params.add(name());
    }
    builder.formal = false;
    builder.awaitRestricted = builder.yieldRestricted = false;
    TypeScriptSyntax.annotation(this);
    if (strict() && (params.contains("eval") || params.contains("arguments")))
      throw early("Restricted arrow parameter");
    need("=>");
    if (take("{")) {
      block(false);
      var declared = (Map<?, ?>) builder.instructions.getFirst().data();
      for (String id : params) if (declared.containsKey(id)) throw early("Parameter redeclared");
    } else {
      emit(Op.ENTER, 0, 0, 0, Map.of());
      builder.noIn = parent.noIn;
      int result = expression(1);
      emit(Op.RETURN, 0, result, 0, null);
    }
    if (builder.strict && !parent.strict && strictRegion == 0) strictParameters(params);
    if (builder.usesArguments) parent.usesArguments = true;
    Code code = finish(params).withSpan(new SourceSpan(file, arrowStart, lastEnd));
    builder = parent;
    return emit(Op.FUNCTION, builder.alloc(), 0, 0, code);
  }

  private int assignment(String id, int site, boolean inferName) {
    // A declaration in the current scope already determines the reference, except in a with body
    // or for the vars of eval code, which an eval can delete.
    int resolved =
        (builder.vars.contains(id) && !deletableVars() || scope != null && scope.containsKey(id))
                && builder.withDepth == 0
            ? -1
            : emitAt(site, Op.RESOLVE, builder.alloc(), 0, 0, id);
    int rhs = inferName ? named(id) : expression(1);
    emitAt(site, Op.SET, 0, rhs, resolved + 1, id);
    return rhs;
  }

  // Expression permits a sequence. Arguments, initializers and for-of instead use
  // AssignmentExpression, where the enclosing production owns any comma.
  private int sequence() {
    int result = expression(1);
    while (take(",")) result = expression(1);
    return result;
  }

  private int expression(int min) {
    enter();
    if (min == 1 && TypeScriptSyntax.arrowAhead(this)) {
      int fn = arrow();
      if (token.equals("=") || compoundOperator(token)) throw early("Assignment to arrow function");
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
      boolean previous = builder.noIn, outer = primaryNoIn;
      primaryNoIn = previous;
      builder.noIn = false;
      r = primary(min);
      builder.noIn = previous;
      primaryNoIn = outer;
    }
    boolean logical = false, coalescing = false;
    if (unary && token.equals("**")) throw early("Unary exponent base requires parentheses");
    while (true) {
      if (ts && min <= 8 && !lineBefore && (take("as") || take("satisfies"))) {
        TypeScriptSyntax.type(this);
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
      if (builder.noIn && token.equals("in")) {
        if (initializedVar) break;
        throw early("Invalid in operator in for initializer");
      }
      int operator = pos;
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
      r = emitAt(operator, Op.BINARY, builder.alloc(), r, right, op);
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
    if (min == 1 && (token.equals("=") || compoundOperator(token))) {
      var ref = builder.instructions.getLast();
      boolean call = callTarget(r) && !Set.of("&&=", "||=", "??=").contains(token);
      if (!call && (ref.dest() != r || ref.op() != Op.GET && ref.op() != Op.PROPERTY))
        throw early("Invalid assignment target");
      for (int i = expressionStart; i < mark(); i++) {
        var ins = builder.instructions.get(i);
        if (ins.op() == Op.OPTIONAL && ins.dest() == r) throw early("Invalid optional assignment");
      }
      if (call) {
        invalidTarget(ref);
        advance();
        expression(1);
        depth--;
        return r;
      }
      int receiver = ref.op() == Op.GET ? -1 : ref.right() > 0 ? ref.right() - 1 : ref.left();
      if (take("=")) {
        builder.instructions.removeLast();
        if (receiver < 0) r = assignment((String) ref.data(), ref.offset(), false);
        else {
          r = expression(1);
          emitAt(ref.offset(), Op.PUT, ref.right(), ref.left(), r, ref.data());
        }
      } else r = compound(r, receiver, ref.data(), false);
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
      String raw = octal(advance().replace("_", ""));
      if (raw.endsWith("n")) return BigInt.parse(raw.substring(0, raw.length() - 1)).toString();
      if (raw.matches("0[xXbBoO].*")) return Engine.display(BigInt.parse(raw).doubleValue());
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
    if (receiver >= 0 && key instanceof Integer) key = normalizeKey().data();
    int reference = receiver < 0 ? resolveOnce(old, (String) key) : -1;
    int operator = pos;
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
    else emitAt(operator, Op.BINARY, result, old, rhs, op);
    if (receiver < 0) emitAt(operator, Op.SET, 0, result, reference + 1, key);
    else emitAt(operator, Op.PUT, 0, receiver, result, key);
    if (branch != null) patch(jump, mark());
    return result;
  }

  // The last call with arguments, which sloppy code may assign to.
  private Instruction argumentsCall;
  // The next binding is the target of a for-in or for-of head.
  private boolean loopHead;

  // An assignment to a call in sloppy code fails only when it runs, after the call (Annex B).
  private boolean callTarget(int r) {
    var ref = builder.instructions.getLast();
    return !strict() && ref.dest() == r && ref == argumentsCall;
  }

  private void invalidTarget(Instruction call) {
    emitAt(call.offset(), Op.THROW, 0, call.dest(), 0, "Invalid assignment target");
  }

  private Instruction normalizeKey() {
    var ref = builder.instructions.removeLast();
    int key = emit(Op.PROPERTY_KEY, builder.alloc(), (int) ref.data(), ref.left(), null);
    var normalized =
        new Instruction(Op.PROPERTY, ref.dest(), ref.left(), ref.right(), key, ref.offset());
    builder.instructions.add(normalized);
    return normalized;
  }

  private int update(int value, String op, boolean prefix) {
    var ref = builder.instructions.getLast();
    if (callTarget(value)) {
      invalidTarget(ref);
      return value;
    }
    if (ref.dest() != value || ref.op() != Op.GET && ref.op() != Op.PROPERTY)
      throw early("Invalid update target");
    if (ref.op() == Op.PROPERTY && ref.data() instanceof Integer) ref = normalizeKey();
    int reference = ref.op() == Op.GET ? resolveOnce(value, (String) ref.data()) : -1;
    int old = builder.alloc(), next = builder.alloc();
    emit(Op.UPDATE, next, value, old, op);
    if (ref.op() == Op.GET) emit(Op.SET, 0, next, reference + 1, ref.data());
    else emit(Op.PUT, ref.right(), ref.left(), next, ref.data());
    return prefix ? next : old;
  }

  private int regex() {
    var literal = scanRegex();
    return emit(Op.REGEXP, builder.alloc(), 0, 0, literal);
  }

  private RegExp.Literal scanRegex() {
    int begin = pos + 1;
    regexBody();
    String body = source.substring(begin, end - 1);
    int start = end;
    regexFlags();
    String flags = source.substring(start, end);
    advance();
    return new RegExp.Literal(body, flags);
  }

  // A lookahead skips a regular expression without a copy of its text.
  private void skipRegex() {
    regexBody();
    regexFlags();
    advance();
  }

  // Moves end past the slash that closes the regular expression at pos.
  private void regexBody() {
    end = pos + 1;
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
      if (c == '/' && !bracket) return;
    }
    throw early("Unterminated regular expression");
  }

  private void regexFlags() {
    while (end < source.length() && idPart(source.codePointAt(end)))
      end += Character.charCount(source.codePointAt(end));
    if (end < source.length() && source.charAt(end) == 92)
      throw early("Escaped regular expression flag");
  }

  public record Template(List<Object> cooked, List<String> raw, boolean module) {}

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
    patch(site, new Template(List.copyOf(cooked), List.copyOf(raw), moduleGoal() || commonJSBody));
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

  // At most nine decimal digits always fit in an int and convert exactly to double.
  private static double decimal(String text) {
    if (text.length() > 9) return Double.parseDouble(text);
    int value = 0;
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (!digit(c)) return Double.parseDouble(text);
      value = value * 10 + (c - '0');
    }
    return value;
  }

  // The register and the first instruction of the last object literal.
  private int lastObject = -1, lastObjectStart;
  private InstructionBuilder lastObjectBuilder;

  private int arrayLiteral() {
    int start = mark();
    int r = emit(Op.ARRAY, builder.alloc(), 0, 0, null);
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
      // An object that is an element goes into the array, so the optimizer cannot keep it in
      // locals. Thus it can fold in a function too.
      if (SPECIALIZE
          && !spread
          && item == lastObject
          && builder == lastObjectBuilder
          && lastObjectStart < mark()
          && builder.instructions.get(lastObjectStart).op() == Op.OBJECT
          && builder.instructions.get(lastObjectStart).dest() == item)
        builder.literal(lastObjectStart, item);
      if (dynamic) emit(Op.APPEND, 0, r, item, spread ? 1 : 0);
      else emit(Op.DEFINE, 0, r, item, (double) length++);
      if (!take(",")) {
        need("]");
        break;
      }
    }
    patch(start, length);
    if (SPECIALIZE && !dynamic) builder.arrayLiteral(start, r, length);
    return r;
  }

  private int objectLiteral() {
    int start = mark();
    int r = emit(Op.OBJECT, builder.alloc(), 0, 0, null);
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
        Code method = function(gen, async, methodStart, true, false);
        if (define == Op.GETTER && !method.params().isEmpty()
            || define == Op.SETTER && (method.params().size() != 1 || method.shape().rest()))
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
    // In a function, the optimizer can keep an object in locals only if it sees each definition.
    if (SPECIALIZE && builder == root) builder.literal(start, r);
    lastObject = r;
    lastObjectStart = start;
    lastObjectBuilder = builder;
    return r;
  }

  private int numberValue() {
    String literal = advance();
    if (literal.length() > 1 && literal.charAt(0) == '0' && Character.isDigit(literal.charAt(1))) {
      if (strict()) throw early("Invalid leading zero");
      literal = octal(literal);
    }
    if (literal.endsWith("n"))
      return value(BigInt.parse(literal.substring(0, literal.length() - 1)));
    int radix =
        literal.length() > 2 && literal.charAt(0) == '0'
            ? switch (literal.charAt(1)) {
              case 'x', 'X' -> 16;
              case 'b', 'B' -> 2;
              case 'o', 'O' -> 8;
              default -> 10;
            }
            : 10;
    return value(
        radix == 10
            ? decimal(literal)
            : new java.math.BigInteger(literal.substring(2), radix).doubleValue());
  }

  private int primary(int min) {
    if (plainName(token)) return reference(min, false);
    if (token.equals(".")) throw early("Member access requires a base expression");
    if (token.equals("++") || token.equals("--")) {
      String op = advance();
      int start = mark();
      if (token.isEmpty()) throw early("Missing update operand");
      int operand = expression(13);
      for (int i = start; i < mark(); i++) {
        var ins = builder.instructions.get(i);
        if (ins.op() == Op.OPTIONAL && ins.dest() == operand)
          throw early("Invalid optional update");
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
      if (last.op() == Op.PROPERTY && last.dest() == value) {
        if (last.data() instanceof PrivateName) throw early("Cannot delete private member");
        for (int i = start; i < mark(); i++) {
          var ins = builder.instructions.get(i);
          if (ins.op() == Op.OPTIONAL && ins.dest() == value)
            builder.instructions.set(
                i, new Instruction(Op.OPTIONAL, value, ins.left(), 1, ins.data(), ins.offset()));
        }
        builder.instructions.set(
            mark() - 1,
            new Instruction(
                Op.DELETE, value, last.left(), last.right(), last.data(), last.offset()));
        return value;
      }
      if (mark() == start + 1 && last.op() == Op.GET) {
        if (strict()) throw early("Cannot delete identifier");
        builder.instructions.set(
            start, new Instruction(Op.DELETE, value, -1, 0, last.data(), last.offset()));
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
      // Sloppy code reads yield as a name, so (yield x) stops here.
      if (!ts && identifier(token)) throw early("Invalid parenthesized continuation");
      need(")");
      var ref = builder.instructions.getLast();
      if (ref.op() == Op.PROPERTY && ref.dest() == r)
        receiver = ref.right() > 0 ? ref.right() - 1 : ref.left();
    } else if (take("this"))
      // The function's this binding, which a class heritage or computed key inside it shares.
      r =
          emit(
              Op.THIS,
              builder.alloc(),
              0,
              0,
              builder.strict || builder.arrow ? null : Boolean.TRUE);
    else if (take("[")) r = arrayLiteral();
    else if (take("{")) r = objectLiteral();
    else if (token.equals("@")) r = decoratedClass(false);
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
              : token.equals("await") && !async && dependencies == null
                      // Only a generator expression's own name is in its yield context.
                      || token.equals("yield") && !gen && !strict()
                  ? advance()
                  : name();
      if (gen && "yield".equals(id)) throw early("Generator expression named yield");
      var code = function(gen, async, methodStart);
      functionName(id, code);
      r = emit(Op.FUNCTION, builder.alloc(), 0, 0, id == null ? code : new NamedFunction(id, code));
    } else if (token.equals("typeof")
        || token.equals("void")
        || token.equals("~")
        || token.equals("!")
        || token.equals("-")
        || token.equals("+")) {
      int operator = pos;
      String op = advance();
      int start = mark();
      int arg = expression(13);
      // Only a bare reference may be unresolved under typeof.
      if (op.equals("typeof") && mark() == start + 1) {
        var ref = builder.instructions.get(start);
        if (ref.op() == Op.GET) {
          builder.instructions.set(
              start, new Instruction(Op.TYPE_NAME, arg, 0, 0, ref.data(), ref.offset()));
          return arg;
        }
      }
      // The result of void is a constant, which optimized code has without a helper. The
      // instruction stays at the same position, so the steps do not change.
      if (op.equals("void"))
        return emitAt(operator, Op.VALUE, builder.alloc(), 0, 0, Engine.UNDEFINED);
      return emitAt(operator, Op.UNARY, builder.alloc(), arg, 0, op);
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
      r = numberValue();
    } else return reference(min, construct);
    return postfix(r, min, receiver, parent, construct);
  }

  // The words that primary tests before it reads a name. Each has 3 to 8 lowercase letters.
  private static final Set<String> PRIMARY_WORDS =
      Set.of(
          "delete",
          "new",
          "true",
          "false",
          "null",
          "import",
          "super",
          "this",
          "class",
          "await",
          "function",
          "async",
          "typeof",
          "void");

  // A name that none of the tests in primary before the last one applies to. Most operands are
  // such names, so primary goes to reference at once for them.
  private static boolean plainName(String token) {
    int length = token.length();
    if (length == 0 || !asciiStart(token.charAt(0))) return false;
    char first = token.charAt(0);
    return length < 3 || length > 8 || first < 'a' || first > 'v' || !PRIMARY_WORDS.contains(token);
  }

  // An operand that is a name, and the assignment or postfix operators after it.
  private int reference(int min, boolean construct) {
    if (switch (token) {
      case ";", ",", ")", "]", "}", "=", "=>", "...", "?", "??", "*", ">", "&", ":" -> true;
      default -> false;
    }) throw early("Missing operand before " + token);
    int site = pos;
    String id = name();
    // The right side of an assignment belongs to the enclosing expression, which can be a for
    // initializer that does not allow in.
    if (!construct && min == 1 && take("=")) {
      builder.noIn = primaryNoIn;
      return assignment(id, site, true);
    }
    int r = emitAt(site, Op.GET, builder.alloc(), 0, 0, id);
    if (!construct && min == 1 && compoundOperator(token)) {
      builder.noIn = primaryNoIn;
      return compound(r, -1, id, true);
    }
    return postfix(r, min, -1, false, construct);
  }

  private int postfix(int r, int min, int receiver, boolean parent, boolean construct) {
    List<Integer> guards = null;
    while (true) {
      if (token.equals("`")) {
        if (guards != null) throw early("Optional tagged template");
        if (receiver < 0) receiver = withReceiver(r);
        r = tagged(r, receiver);
        receiver = -1;
        continue;
      }
      if (ts && !lineBefore && take("!")) continue;
      if (ts
          && token.equals("<")
          && probe(
              () -> {
                TypeScriptSyntax.group(this);
                return token.equals("(");
              })) TypeScriptSyntax.group(this);
      boolean optional = take("?.");
      if (optional && token.equals("(") && receiver < 0) receiver = withReceiver(r);
      if (optional) {
        if (construct) throw early("Optional constructor");
        if (guards == null) guards = new ArrayList<>();
        guards.add(mark());
        emit(Op.OPTIONAL, 0, r, 0, null);
      }
      if (token.equals("[") || token.equals(".") || optional && !token.equals("(")) {
        Object key;
        int site = pos;
        if (take("[")) {
          key = sequence();
          need("]");
        } else {
          if (!optional) need(".");
          site = pos;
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
        if (guards != null && (token.equals("=") || compoundOperator(token)))
          throw early("Invalid optional assignment");
        if (!construct && min == 1 && take("=")) {
          int receiverSlot = parent ? receiver + 1 : 0;
          int v = expression(1);
          emitAt(site, Op.PUT, receiverSlot, r, v, key);
          return v;
        }
        if (!parent) receiver = r;
        r = emitAt(site, Op.PROPERTY, builder.alloc(), r, parent ? receiver + 1 : 0, key);
        parent = false;
        if (!construct && min == 1 && compoundOperator(token))
          return compound(r, receiver, key, false);
      } else if (!construct && !lineBefore && (token.equals("++") || token.equals("--"))) {
        if (guards != null) throw early("Invalid optional update");
        return update(r, advance(), false);
      } else if (take("(")) {
        var ref = builder.instructions.getLast();
        boolean direct =
            !construct && ref.op() == Op.GET && ref.dest() == r && "eval".equals(ref.data());
        if (direct) {
          builder.usesArguments = true;
          // Direct eval can introduce import() even if this script contains none.
          dynamicImport = true;
          if (builder != scriptBuilder || functionEval) names.directEval(builder, strict());
        }
        if (!construct && receiver < 0) receiver = withReceiver(r);
        int callSite = lastEnd - 1;
        var args = callArguments();
        r =
            emitAt(
                callSite,
                construct ? Op.CONSTRUCT : direct ? Op.EVAL : Op.CALL,
                builder.alloc(),
                r,
                receiver,
                List.copyOf(args));
        if (!construct) argumentsCall = builder.instructions.getLast();
        construct = false;
        receiver = -1;
      } else {
        if (guards != null)
          for (int guard : guards) {
            var ins = builder.instructions.get(guard);
            builder.instructions.set(
                guard, new Instruction(Op.OPTIONAL, r, ins.left(), 0, mark(), ins.offset()));
          }
        return construct ? emit(Op.CONSTRUCT, builder.alloc(), r, -1, List.of()) : r;
      }
    }
  }
}
