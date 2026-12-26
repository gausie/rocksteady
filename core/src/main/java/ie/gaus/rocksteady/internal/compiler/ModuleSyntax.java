package ie.gaus.rocksteady.internal.compiler;

import ie.gaus.rocksteady.ModuleResolver.Kind;
import ie.gaus.rocksteady.internal.ir.Dependency;
import ie.gaus.rocksteady.internal.ir.Instructions.Binding;
import ie.gaus.rocksteady.internal.ir.Instructions.Op;
import java.util.*;

/// Parses the import and export declarations of a module for [ScriptCompiler].
final class ModuleSyntax {
  private static Map<String, String> importAttributes(ScriptCompiler parser) {
    if (!parser.take("with")) return Map.of();
    parser.need("{");
    var attributes = new LinkedHashMap<String, String>();
    while (!parser.take("}")) {
      if (parser.decoded == null && !Lexer.identifier(parser.token))
        throw parser.early("Invalid import attribute key");
      String key = parser.decoded == null ? parser.token : parser.decoded;
      parser.advance();
      if (attributes.containsKey(key)) throw parser.early("Duplicate import attribute " + key);
      parser.need(":");
      if (parser.decoded == null) throw parser.early("Import attribute requires a string");
      attributes.put(key, parser.decoded);
      parser.advance();
      if (!parser.take(",")) {
        parser.need("}");
        break;
      }
    }
    return attributes;
  }

  static void export(ScriptCompiler parser, String external, String local) {
    if (parser.exports.putIfAbsent(external, local) != null)
      throw parser.early("Duplicate export " + external);
  }

  static boolean importExpression(ScriptCompiler parser) {
    return parser.token.equals("import")
        && parser.probe(
            () -> {
              parser.advance();
              return parser.token.equals("(") || parser.token.equals(".");
            });
  }

  private static boolean moduleWord(ScriptCompiler parser, String word) {
    if (!parser.token.equals(word)) return false;
    if (!parser.source.startsWith(word, parser.pos)) throw parser.early("Escaped module keyword");
    parser.advance();
    return true;
  }

  private static String moduleName(ScriptCompiler parser) {
    if (parser.decoded == null) {
      if (!Lexer.identifier(parser.token)) throw parser.syntax("Expected module name");
      return parser.advance();
    }
    String value = parser.decoded;
    if (value.codePoints().anyMatch(ch -> ch >= 0xd800 && ch <= 0xdfff))
      throw parser.early("Unpaired surrogate in module name");
    parser.advance();
    return value;
  }

  static void importItem(ScriptCompiler parser) {
    boolean erased =
        parser.ts
            && parser.token.equals("type")
            && parser.probe(
                () -> {
                  parser.advance();
                  return !parser.token.equals("from");
                });
    if (erased) parser.advance();
    boolean sourcePhase =
        parser.token.equals("source")
            && parser.probe(
                () -> {
                  parser.advance();
                  if (!Lexer.identifier(parser.token)) return false;
                  parser.advance();
                  return parser.token.equals("from");
                });
    if (sourcePhase) moduleWord(parser, "source");
    boolean deferred =
        parser.token.equals("defer")
            && parser.probe(
                () -> {
                  parser.advance();
                  return parser.token.equals("*");
                });
    if (deferred) {
      if (!parser.source.startsWith("defer", parser.pos))
        throw parser.early("Escaped defer keyword");
      parser.advance();
    }
    String namespace = null;
    Map<String, String> names = new LinkedHashMap<>();
    if (parser.decoded == null) {
      boolean primary = !parser.token.equals("*") && !parser.token.equals("{");
      if (primary) names.put(parser.name(), "default");
      if (primary && !parser.take(",")) {
        // The default binding is the entire import clause.
      } else if (parser.take("*")) {
        if (!moduleWord(parser, "as")) throw parser.early("Missing namespace alias");
        namespace = parser.name();
        if (names.putIfAbsent(namespace, "*") != null) throw parser.early("Duplicate import");
      } else if (parser.take("{")) {
        while (!parser.take("}")) {
          if (parser.ts
              && parser.token.equals("type")
              && parser.probe(
                  () -> {
                    parser.advance();
                    return !Set.of("as", ",", "}").contains(parser.token);
                  })) {
            parser.advance();
            parser.name();
            if (moduleWord(parser, "as")) parser.name();
            if (!parser.take(",")) {
              parser.need("}");
              break;
            }
            continue;
          }
          boolean literal = parser.decoded != null;
          String external = moduleName(parser);
          boolean alias = moduleWord(parser, "as");
          if (!alias && (literal || parser.reserved(external)))
            throw parser.early("Import requires a local binding");
          String local = alias ? parser.name() : external;
          if (names.putIfAbsent(local, external) != null) throw parser.early("Duplicate import");
          if (!parser.take(",")) {
            parser.need("}");
            break;
          }
        }
      } else throw parser.early("Invalid import clause");
      if (!moduleWord(parser, "from")) throw parser.syntax("Missing module source");
    }
    if (parser.decoded == null) throw parser.syntax("Expected module specifier");
    String spec = parser.decoded;
    parser.advance();
    var attributes = importAttributes(parser);
    if (!erased) {
      if (names.containsKey("eval") || names.containsKey("arguments"))
        throw parser.early("Restricted import binding");
      Kind kind =
          sourcePhase ? Kind.SOURCE_IMPORT : deferred ? Kind.DEFERRED_IMPORT : Kind.STATIC_IMPORT;
      parser.dependencies.add(new Dependency(spec, names, false, kind, attributes, namespace));
    }
    parser.endItem();
  }

  static void exportItem(ScriptCompiler parser) {
    if (parser.take("*")) {
      String alias = moduleWord(parser, "as") ? moduleName(parser) : null;
      if (!moduleWord(parser, "from")) throw parser.early("Missing module source");
      if (parser.decoded == null) throw parser.syntax("Expected module specifier");
      String spec = parser.decoded;
      parser.advance();
      var attributes = importAttributes(parser);
      if (alias == null)
        parser.dependencies.add(
            new Dependency(spec, Map.of(), true, Kind.RE_EXPORT, attributes, null));
      else {
        String local = "@namespace:" + alias;
        export(parser, alias, local);
        parser.dependencies.add(
            new Dependency(spec, Map.of(local, "*"), false, Kind.RE_EXPORT, attributes, local));
      }
      parser.endItem();
      return;
    }
    if (parser.decoded != null) throw parser.early("Unexpected string after export");
    if (TypeScriptSyntax.typeDeclaration(parser)) return;
    if (parser.ts && parser.take("type")) {
      if (!parser.token.equals("{")) throw parser.syntax("Expected type export");
      TypeScriptSyntax.group(parser);
      if (moduleWord(parser, "from")) {
        if (parser.decoded == null) throw parser.syntax("Expected module specifier");
        parser.advance();
      }
      parser.endItem();
      return;
    }
    if (parser.take("{")) {
      Map<String, String> list = new LinkedHashMap<>();
      boolean needsSource = false;
      while (!parser.take("}")) {
        needsSource |= parser.decoded != null;
        String local = moduleName(parser);
        String external = moduleWord(parser, "as") ? moduleName(parser) : local;
        if (list.putIfAbsent(external, local) != null) throw parser.early("Duplicate export");
        if (!parser.take(",")) {
          parser.need("}");
          break;
        }
      }
      if (moduleWord(parser, "from")) {
        if (parser.decoded == null) throw parser.syntax("Expected module specifier");
        Map<String, String> mapping = new LinkedHashMap<>();
        list.forEach(
            (external, local) -> {
              String key = "@export:" + external;
              mapping.put(key, local);
              export(parser, external, key);
            });
        String spec = parser.decoded;
        parser.advance();
        parser.dependencies.add(
            new Dependency(spec, mapping, false, Kind.RE_EXPORT, importAttributes(parser), null));
      } else {
        if (needsSource) throw parser.early("String export requires a module source");
        list.forEach((external, local) -> export(parser, external, local));
      }
      parser.endItem();
      return;
    }
    if (parser.token.equals("default") && !parser.source.startsWith(parser.token, parser.pos))
      throw parser.early("Escaped default export");
    if (parser.take("default")) {
      // Declaration exports retain their local live binding. An expression
      // instead initializes a distinct cell when the module body executes.
      boolean async = parser.asyncFunction();
      if (parser.token.equals("function") || async) {
        int start = parser.pos;
        if (async) parser.advance();
        parser.need("function");
        boolean generator = parser.take("*");
        String id = parser.token.equals("(") ? "*default*" : parser.name();
        parser.declare(id, new Binding(false, parser.function(generator, async, start)));
        export(parser, "default", id);
        if (!parser.lineBefore && parser.token.equals("("))
          throw parser.early("Invocation after default function declaration");
      } else if (parser.take("class")) {
        if (parser.token.equals("{") || parser.token.equals("extends")) {
          parser.declare("*default*", new Binding(true, null));
          int cls = ClassSyntax.classBody(parser, false);
          ClassSyntax.inferClassName(parser, "default");
          parser.emit(Op.INIT, 0, cls, 0, "*default*");
          export(parser, "default", "*default*");
        } else {
          String id = parser.token;
          ClassSyntax.classBody(parser, true);
          export(parser, "default", id);
        }
      } else {
        parser.declare("*default*", new Binding(true, null));
        int value = parser.named("default");
        parser.emit(Op.INIT, 0, value, 0, "*default*");
        export(parser, "default", "*default*");
        parser.endItem();
      }
      return;
    }
    if (!Set.of("var", "const", "let", "function", "async", "class").contains(parser.token))
      throw parser.syntax("Unsupported export");
    if (parser.token.equals("var")) {

      parser.builder.exportingVars = true;
      parser.statement(true);
      parser.builder.exportingVars = false;
      return;
    }
    int count = parser.scope.size();
    parser.statement(true);
    if (parser.scope.size() == count) throw parser.syntax("Expected export declaration");
    for (String id : parser.scope.keySet()) if (count-- <= 0) export(parser, id, id);
  }
}
