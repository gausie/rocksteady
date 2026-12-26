package ie.gaus.rocksteady.internal.compiler;

import ie.gaus.rocksteady.internal.ir.Instructions.Binding;
import ie.gaus.rocksteady.internal.ir.Instructions.Handler;
import ie.gaus.rocksteady.internal.ir.Instructions.Op;
import java.util.*;

/// Parses `using` and `await using` declarations for [ScriptCompiler] and emits the disposal of
/// their resources.
final class ResourceSyntax {
  record Cleanup(int index, int stack, boolean async) {}

  static boolean resourceStart(ScriptCompiler parser, boolean loop) {
    if (!parser.token.equals("using") && !parser.token.equals("await")) return false;
    return parser.probe(
        () -> {
          boolean async = parser.take("await");
          if (async && parser.lineBefore || !parser.take("using") || parser.lineBefore)
            return false;
          if (parser.token.equals("{")) return true;
          if (parser.token.equals("["))
            return parser.probe(
                () -> {
                  parser.advance();
                  return parser.token.equals("]");
                });
          if (parser.token.equals("in") || parser.token.equals("instanceof")) return false;
          if (loop && !async && parser.take("of")) return parser.token.equals("=");
          return Lexer.identifier(parser.token);
        });
  }

  static boolean resourcePrefix(ScriptCompiler parser) {
    boolean async = parser.token.equals("await");
    if (async) {
      if (!parser.builder.async || !parser.source.startsWith("await", parser.pos))
        throw parser.early("Invalid await using declaration");
      parser.advance();
    }
    if (!parser.source.startsWith("using", parser.pos)) throw parser.early("Escaped using keyword");
    parser.need("using");
    if (parser.pattern()) throw parser.early("Resource declaration requires a binding identifier");
    return async;
  }

  static Cleanup protectResource(ScriptCompiler parser, int value, boolean async) {
    int stack = parser.emit(Op.RESOURCE, parser.builder.alloc(), value, 0, async);
    Cleanup cleanup = new Cleanup(parser.mark(), stack, async);
    parser.emit(Op.TRY, 0, 0, 1, null);
    parser.builder.tryDepth++;
    return cleanup;
  }

  static void resourceList(ScriptCompiler parser, boolean async, List<Cleanup> cleanups) {
    do {
      if (parser.pattern())
        throw parser.early("Resource declaration requires a binding identifier");
      String id = parser.name();
      parser.declare(id, new Binding(true, null));
      if (!parser.take("=")) throw parser.early("Missing resource initializer");
      int v = parser.named(id);
      cleanups.add(protectResource(parser, v, async));
      parser.emit(Op.INIT, 0, v, 0, id);
    } while (parser.take(","));
  }

  static void finishResources(ScriptCompiler parser, List<Cleanup> cleanups) {
    if (cleanups != null)
      for (Cleanup c : cleanups.reversed()) {
        parser.emit(Op.COMPLETE, 0, 0, 0, null);
        int cleanup = parser.mark();
        int v = parser.emit(Op.DISPOSE, parser.builder.alloc(), c.stack, 0, null);
        if (c.async) parser.emit(Op.YIELD, parser.builder.alloc(), v, 0, "await");
        parser.emit(Op.RESUME, 0, 0, 0, null);
        parser.patch(c.index, new Handler(-1, null, cleanup, parser.mark()));
        parser.builder.tryDepth--;
      }
  }
}
