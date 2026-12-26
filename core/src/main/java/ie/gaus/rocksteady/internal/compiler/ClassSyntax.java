package ie.gaus.rocksteady.internal.compiler;

import ie.gaus.rocksteady.internal.bytecode.CompiledBody;
import ie.gaus.rocksteady.internal.ir.ClassBody;
import ie.gaus.rocksteady.internal.ir.ClassMethod;
import ie.gaus.rocksteady.internal.ir.Decorator;
import ie.gaus.rocksteady.internal.ir.InferredName;
import ie.gaus.rocksteady.internal.ir.Instructions.Binding;
import ie.gaus.rocksteady.internal.ir.Instructions.Code;
import ie.gaus.rocksteady.internal.ir.Instructions.Instruction;
import ie.gaus.rocksteady.internal.ir.Instructions.Op;
import ie.gaus.rocksteady.internal.ir.Instructions.ParameterShape;
import ie.gaus.rocksteady.internal.ir.Instructions.SourceSpan;
import ie.gaus.rocksteady.internal.ir.PrivateName;
import java.util.*;

/// Parses classes, private names and decorators for [ScriptCompiler].
final class ClassSyntax {
  static void usePrivate(ScriptCompiler parser, String id) {
    if (!parser.privateUses.isEmpty()) parser.privateUses.peek().add(id);
    else if (!parser.enclosingPrivateNames.contains(id))
      throw parser.early("Undeclared private name");
  }

  private static List<Decorator> decorators(ScriptCompiler parser) {
    if (!parser.token.equals("@")) return List.of();
    var list = new ArrayList<Decorator>();
    while (parser.take("@")) {
      int fn, receiver = -1;
      if (parser.take("(")) {
        fn = parser.expression(1);
        parser.need(")");
      } else {
        fn = parser.emit(Op.GET, parser.builder.alloc(), 0, 0, parser.name());
        while (parser.take(".")) {
          Object key;
          if (parser.token.startsWith("#")) {
            usePrivate(parser, parser.token);
            key = new PrivateName(parser.advance());
          } else {
            if (!Lexer.identifier(parser.token)) throw parser.early("Expected decorator property");
            key = parser.advance();
          }
          receiver = fn;
          fn = parser.emit(Op.PROPERTY, parser.builder.alloc(), receiver, 0, key);
        }
        if (parser.take("(")) {
          var args = parser.callArguments();
          fn = parser.emit(Op.CALL, parser.builder.alloc(), fn, receiver, args);
          receiver = -1;
        }
      }
      list.add(new Decorator(fn, receiver));
    }
    return list.reversed().stream().toList();
  }

  static int decoratedClass(ScriptCompiler parser, boolean declaration) {
    var decorators = decorators(parser);
    if (!parser.take("class")) throw parser.early("Expected decorated class");
    return classBody(parser, declaration, decorators);
  }

  static void inferClassName(ScriptCompiler parser, Object key) {
    ClassBody body = (ClassBody) parser.builder.instructions.getLast().data();
    parser.patch(
        parser.mark() - 1,
        new ClassBody(
            null,
            key,
            body.constructor(),
            body.methods(),
            body.base(),
            body.implicit(),
            body.decorators()));
  }

  static int classBody(ScriptCompiler parser, boolean declaration) {
    return classBody(parser, declaration, List.of());
  }

  private static int classBody(
      ScriptCompiler parser, boolean declaration, List<Decorator> decorators) {
    parser.strictRegion++;
    try {
      return strictClassBody(parser, declaration, decorators);
    } finally {
      parser.strictRegion--;
    }
  }

  private static int strictClassBody(
      ScriptCompiler parser, boolean declaration, List<Decorator> decorators) {
    int classStart = parser.lastEnd - 5;
    if (declaration && (parser.token.equals("{") || parser.token.equals("extends")))
      throw parser.early("Missing class name");
    String id =
        (parser.token.equals("{") || parser.token.equals("extends")) && !declaration
            ? null
            : parser.name();
    if (declaration) parser.declare(id, new Binding(false, null));
    // The class name is in the temporal dead zone during heritage and computed keys.
    if (id != null) parser.emit(Op.ENTER, 0, 0, 0, Map.of(id, new Binding(true, null)));
    if (parser.ts && parser.token.equals("<")) TypeScriptSyntax.group(parser);
    int base = parser.take("extends") ? parser.expression(13) : -1;
    if (parser.ts && parser.take("implements")) {
      do {
        TypeScriptSyntax.type(parser);
      } while (parser.take(","));
    }
    if (!parser.take("{")) throw parser.early("Invalid class heritage or missing class body");
    var methods = new ArrayList<ClassMethod>();
    int privateScope = parser.mark();
    parser.emit(Op.ENTER, 0, 0, 0, null);
    parser.privateUses.push(new HashSet<>());
    Map<String, Boolean> privateStatic = new HashMap<>();
    Map<String, Set<Op>> privateKeys = new HashMap<>();
    Code constructor = null;
    while (!parser.take("}")) {
      if (parser.take(";")) continue;
      var annotations = decorators(parser);
      boolean isStatic =
          parser.token.equals("static")
              && parser.source.startsWith(parser.token, parser.pos)
              && parser.probe(
                  () -> {
                    parser.advance();
                    return !Set.of("(", "=", ";", "}").contains(parser.token);
                  });
      if (isStatic) parser.advance();
      if (isStatic && parser.take("{")) {
        if (!annotations.isEmpty()) throw parser.early("Decorated static block");
        InstructionBuilder parent = parser.builder;
        parser.builder = new InstructionBuilder();
        parser.names.nested(parent, parser.builder, parser.pos);
        parser.builder.strict = true;
        parser.builder.classInitializer = true;
        parser.builder.awaitRestricted = true;
        parser.block(false);
        methods.add(
            new ClassMethod(null, true, Op.ENTER, parser.finish(List.of()), List.of(), false));
        parser.builder = parent;
        continue;
      }
      boolean accessor =
          parser.token.equals("accessor")
              && parser.source.startsWith("accessor", parser.pos)
              && parser.probe(
                  () -> {
                    parser.advance();
                    return !parser.lineBefore && !Set.of("(", "=", ";", "}").contains(parser.token);
                  });
      if (accessor) parser.advance();
      int methodStart = parser.pos;
      boolean async = !accessor && parser.methodAsync(), gen = parser.take("*");
      Op kind = Op.DEFINE;
      if (!async
          && !accessor
          && !gen
          && parser.source.startsWith(parser.token, parser.pos)
          && (parser.token.equals("get") || parser.token.equals("set"))
          && parser.probe(
              () -> {
                parser.advance();
                return !(parser.lineBefore && parser.token.equals("*"))
                    && !Set.of("(", "=", ";", "}").contains(parser.token);
              })) kind = parser.advance().equals("get") ? Op.GETTER : Op.SETTER;
      Object key;
      if (parser.take("[")) {
        key = parser.expression(1);
        parser.need("]");
      } else if (parser.token.startsWith("#")) {
        String idKey = parser.advance();
        key = new PrivateName(idKey);
        Set<Op> used = privateKeys.computeIfAbsent(idKey, n -> new HashSet<>());
        Boolean previous = privateStatic.putIfAbsent(idKey, isStatic);
        if (previous != null && previous != isStatic
            || idKey.equals("#constructor")
            || !used.add(kind)
            || used.size() > 1 && used.contains(Op.DEFINE))
          throw parser.early("Duplicate private member");
      } else key = parser.key();
      if (isStatic && key.equals("prototype")) throw parser.early("Invalid static name");
      if (!parser.token.equals("(") && !(parser.ts && parser.token.equals("<"))) {
        if (kind != Op.DEFINE || gen || async || key.equals("constructor"))
          throw parser.early("Invalid field");
        TypeScriptSyntax.annotation(parser);
        Code init = null;
        if (parser.take("=")) {
          InstructionBuilder parent = parser.builder;
          parser.builder = new InstructionBuilder();
          parser.names.nested(parent, parser.builder, parser.pos);
          parser.builder.strict = true;
          parser.builder.classInitializer = true;
          parser.emit(Op.ENTER, 0, 0, 0, Map.of());
          int val = parser.named(InferredName.FIELD);
          parser.emit(Op.RETURN, 0, val, 0, null);
          init = parser.finish(List.of());
          parser.builder = parent;
        }
        if (!parser.take(";") && !parser.lineBefore && !parser.token.equals("}"))
          throw parser.early("Missing class field separator");
        methods.add(new ClassMethod(key, isStatic, Op.INIT, init, annotations, accessor));
        continue;
      }
      if (accessor) throw parser.early("Accessor requires a field");
      boolean constructorKey = !isStatic && key.equals("constructor");
      if (constructorKey && (gen || async || !annotations.isEmpty()))
        throw parser.early("Invalid class constructor");
      Code code = parser.function(gen, async, methodStart, true, constructorKey && base >= 0);
      if (kind == Op.GETTER && !code.params().isEmpty()
          || kind == Op.SETTER && (code.params().size() != 1 || code.shape().rest()))
        throw parser.early("Invalid accessor arity");
      if (!isStatic && key.equals("constructor")) {
        if (constructor != null || kind != Op.DEFINE)
          throw parser.early("Invalid class constructor");
        constructor = code;
      } else {
        if (isStatic && key.equals("prototype")) throw parser.early("Invalid static property");
        methods.add(new ClassMethod(key, isStatic, kind, code, annotations, false));
      }
    }
    var privateBindings = new LinkedHashMap<String, Binding>();
    for (String key : privateKeys.keySet()) privateBindings.put(key, new Binding(true, null));
    parser.patch(privateScope, Map.copyOf(privateBindings));
    var uses = parser.privateUses.pop();
    uses.removeAll(privateKeys.keySet());
    if (!parser.privateUses.isEmpty()) parser.privateUses.peek().addAll(uses);
    else if (!parser.enclosingPrivateNames.containsAll(uses))
      throw parser.early("Undeclared private name");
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
              List.of(new Instruction(Op.ENTER, 0, 0, 0, Map.of(), parser.pos)),
              null,
              new CompiledBody());
    constructor =
        constructor.withSpan(new SourceSpan(parser.file, Math.max(0, classStart), parser.lastEnd));
    int result =
        parser.emit(
            Op.CLASS,
            parser.builder.alloc(),
            privateKeys.isEmpty() ? 0 : 1,
            0,
            new ClassBody(id, null, constructor, List.copyOf(methods), base, implicit, decorators));
    if (id != null) parser.emit(Op.LEAVE, 0, 0, 0, null);
    if (declaration) parser.emit(Op.INIT, 0, result, 0, id);
    return result;
  }
}
