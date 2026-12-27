package ie.gaus.rocksteady.internal.compiler;

import ie.gaus.rocksteady.Engine;
import ie.gaus.rocksteady.internal.ir.Instructions.Binding;
import ie.gaus.rocksteady.internal.ir.Instructions.Instruction;
import ie.gaus.rocksteady.internal.ir.Instructions.Op;
import ie.gaus.rocksteady.internal.ir.Operator;
import java.util.*;

/// Parses destructuring patterns for [ScriptCompiler] and emits the bindings of their names.
final class PatternSyntax {
  private static int fallback(ScriptCompiler parser, int input, String id) {
    if (!parser.take("=")) return input;
    int result = parser.emit(Op.MOVE, parser.builder.alloc(), input, 0, null);
    int absent =
        parser.emit(
            Op.BINARY,
            parser.builder.alloc(),
            input,
            parser.value(Engine.UNDEFINED),
            Operator.STRICT_EQUALS);
    int skip = parser.mark();
    parser.emit(Op.FALSE, 0, absent, 0, null);
    parser.emit(Op.MOVE, result, parser.named(id), 0, null);
    parser.patch(skip, parser.mark());
    return result;
  }

  private static void bindValue(ScriptCompiler parser, String id, int input, String mode) {
    bindValue(parser, id, input, mode, -1);
  }

  // A reference is the register of a RESOLVE that ran before the value was fetched, or -1.
  private static void bindValue(
      ScriptCompiler parser, String id, int input, String mode, int reference) {
    switch (mode) {
      case "var" -> {
        if (parser.strict() && (id.equals("eval") || id.equals("arguments")))
          throw parser.early("Restricted var binding");
        if (parser.builder.exportingVars) ModuleSyntax.export(parser, id, id);
        parser.builder.vars.add(id);
        for (var names : parser.builder.varScopes) names.add(id);
        parser.emit(Op.SET, 0, input, reference + 1, id);
      }
      case "assign" -> parser.emit(Op.SET, 0, input, reference + 1, id);
      default -> {
        if ((mode.equals("let") || mode.equals("const")) && id.equals("let"))
          throw parser.early("Lexical binding named let");
        parser.declare(id, new Binding(mode.equals("const"), null));
        parser.emit(Op.INIT, 0, input, 0, id);
      }
    }
  }

  static void binding(ScriptCompiler parser, int input, String mode, boolean defaults) {
    boolean head = parser.loopHead;
    parser.loopHead = false;
    parser.enter();
    if (mode.equals("assign")
        && parser.probe(
            () -> {
              if (parser.pattern()) parser.bindingGroup();
              else if (Lexer.identifier(parser.token)) parser.advance();
              else return parser.token.equals("(");
              return parser.token.equals("[")
                  || parser.token.equals(".")
                  || parser.token.equals("?.")
                  || parser.token.equals("(");
            })) {
      // Destructuring evaluates a member reference before fetching its value.
      // A loop head has already obtained its value before binding begins.
      Instruction fetch = null;
      var last = parser.builder.instructions.getLast();
      if (last.dest() == input
          && (last.op() == Op.STEP
              || last.op() == Op.REST
              || last.op() == Op.COPY
              || last.op() == Op.PROPERTY && defaults))
        fetch = parser.builder.instructions.removeLast();
      int start = parser.mark(), target = parser.primary(2);
      var ref = parser.builder.instructions.getLast();
      for (int i = start; i < parser.mark(); i++) {
        var op = parser.builder.instructions.get(i);
        if (op.op() == Op.OPTIONAL && op.dest() == target)
          throw parser.early("Optional chain in assignment pattern");
      }
      if (ref.op() == Op.IMPORT) throw parser.early("Invalid import assignment target");
      if (ref.dest() == target && ref.op() == Op.GET) {
        parser.builder.instructions.removeLast();
        String id = (String) ref.data();
        int reference = head ? -1 : targetReference(parser, id, mode);
        if (fetch != null) parser.builder.instructions.add(fetch);
        parser.depth--;
        bindValue(parser, id, defaults ? fallback(parser, input, id) : input, mode, reference);
        return;
      }
      if (head && parser.callTarget(target)) {
        parser.invalidTarget(ref);
        parser.depth--;
        return;
      }
      if (ref.dest() != target || ref.op() != Op.PROPERTY)
        throw parser.early("Invalid assignment reference");
      parser.builder.instructions.removeLast();
      if (fetch != null) parser.builder.instructions.add(fetch);
      int value = defaults ? fallback(parser, input, null) : input;
      parser.emit(Op.PUT, ref.right(), ref.left(), value, ref.data());
    } else if (!parser.pattern()) {
      String id = parser.name();
      if (mode.equals("param")) TypeScriptSyntax.parameterType(parser);
      int reference = head ? -1 : resolveBeforeFetch(parser, id, mode, input, defaults);
      bindValue(parser, id, defaults ? fallback(parser, input, id) : input, mode, reference);
    } else {
      int start = parser.pos;
      parser.bindingGroup();
      if (mode.equals("param")) TypeScriptSyntax.annotation(parser);
      int source = defaults ? fallback(parser, input, null) : input;
      int after = parser.pos;
      boolean newline = parser.lineBefore;
      parser.seek(start);
      unpack(parser, source, mode);
      parser.seek(after);
      parser.lineBefore = newline;
    }
    parser.depth--;
  }

  // A destructuring target is resolved before its value is fetched. Where the result can differ
  // from a search at the end, this emits the RESOLVE and returns its register, or else -1.
  static int targetReference(ScriptCompiler parser, String id, String mode) {
    boolean once =
        switch (mode) {
          case "var" -> parser.builder.withDepth > 0 || parser.deletableVars();
          case "assign" -> !parser.stable(id) && parser.names.dynamic(parser.builder);
          default -> false;
        };
    return once ? parser.emit(Op.RESOLVE, parser.builder.alloc(), 0, 0, id) : -1;
  }

  // Likewise when the instruction that fetched the value is already emitted: it moves after.
  private static int resolveBeforeFetch(
      ScriptCompiler parser, String id, String mode, int input, boolean defaults) {
    Instruction fetch = null;
    var last = parser.builder.instructions.getLast();
    if (last.dest() == input
        && (last.op() == Op.STEP
            || last.op() == Op.REST
            || last.op() == Op.COPY
            || last.op() == Op.PROPERTY && defaults))
      fetch = parser.builder.instructions.removeLast();
    int reference = targetReference(parser, id, mode);
    if (fetch != null) parser.builder.instructions.add(fetch);
    return reference;
  }

  static void endRest(ScriptCompiler parser, String end) {
    if (parser.token.equals("=")) throw parser.early("Rest element cannot have a default");
    if (parser.token.equals(",")) throw parser.early("Rest element must be last");
    parser.need(end);
  }

  static void unpack(ScriptCompiler parser, int source, String mode) {
    if (parser.take("[")) {
      int it = parser.emit(Op.ITER, parser.builder.alloc(), source, 0, null);
      int guard = parser.protectIterator();
      while (!parser.take("]")) {
        if (parser.take("...")) {
          binding(parser, parser.emit(Op.REST, parser.builder.alloc(), it, 0, null), mode, false);
          endRest(parser, "]");
          break;
        }
        int item =
            parser.emit(
                Op.STEP, parser.builder.alloc(), it, parser.token.equals(",") ? 1 : 0, null);
        if (!parser.token.equals(",")) binding(parser, item, mode, true);
        if (!parser.take(",")) {
          parser.need("]");
          break;
        }
      }
      parser.finishIterator(guard, it);
      return;
    }
    parser.need("{");
    parser.emit(Op.COERCE, 0, source, 0, null);
    var excluded = new ArrayList<Object>();
    while (!parser.take("}")) {
      if (parser.take("...")) {
        binding(
            parser,
            parser.emit(Op.COPY, parser.builder.alloc(), source, 0, List.copyOf(excluded)),
            mode,
            false);
        endRest(parser, "}");
        break;
      }
      boolean shorthand = Lexer.identifier(parser.token);
      Object key;
      if (parser.take("[")) {
        key = parser.expression(1);
        parser.need("]");
      } else key = parser.key();
      if (parser.token.equals("(")
          || (("get".equals(key) || "set".equals(key)) && Lexer.identifier(parser.token)))
        throw parser.early("Method in object binding pattern");
      if (key instanceof Integer k)
        key = parser.emit(Op.PROPERTY_KEY, parser.builder.alloc(), k, source, null);
      excluded.add(key);
      int item = parser.emit(Op.PROPERTY, parser.builder.alloc(), source, 0, key);
      if (parser.take(":")) binding(parser, item, mode, true);
      else if (shorthand && key instanceof String id && id.matches(ScriptCompiler.ID)) {
        if (parser.reserved(id)) throw parser.early("Reserved shorthand binding " + id);
        int reference = resolveBeforeFetch(parser, id, mode, item, true);
        bindValue(parser, id, fallback(parser, item, id), mode, reference);
      } else throw parser.syntax("Expected binding");
      if (!parser.take(",")) {
        parser.need("}");
        break;
      }
    }
  }

  static void declarationPattern(ScriptCompiler parser, String mode) {
    int start = parser.pos;
    parser.bindingGroup();
    TypeScriptSyntax.annotation(parser);
    parser.need("=");
    int rhs = parser.expression(1);
    int after = parser.pos;
    boolean newline = parser.lineBefore;
    parser.seek(start);
    unpack(parser, rhs, mode);
    parser.seek(after);
    parser.lineBefore = newline;
  }
}
