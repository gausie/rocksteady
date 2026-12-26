package ie.gaus.rocksteady.internal.compiler;

import static ie.gaus.rocksteady.internal.compiler.Lexer.identifier;

import java.util.*;

final class TypeScriptSyntax {
  private static final Set<String> PREFIXES =
      Set.of("keyof", "typeof", "readonly", "unique", "infer");

  private static boolean typeAtom(String token) {
    if (token.isEmpty()) return false;
    for (int i = 0; i < token.length(); i++) {
      char c = token.charAt(i);
      if (!Lexer.asciiStart(c) && !Lexer.digit(c) && !(i > 0 && c == '.')) return false;
    }
    return true;
  }

  static void group(ScriptCompiler parser) {
    parser.enter();
    String close =
        switch (parser.advance()) {
          case "(" -> ")";
          case "[" -> "]";
          case "{" -> "}";
          case "<" -> ">";
          default -> throw parser.syntax("Expected type group");
        };
    while (!parser.token.equals(close)) {
      if (close.equals(">") && parser.token.startsWith(">")) {
        parser.end = parser.pos + 1;
        parser.advance();
        parser.depth--;
        return;
      }
      if (parser.token.isEmpty() || Set.of(")", "]", "}").contains(parser.token))
        throw parser.syntax("Unclosed type");
      if (Set.of("(", "[", "{", "<").contains(parser.token)) group(parser);
      else parser.advance();
    }
    parser.advance();
    parser.depth--;
  }

  static void type(ScriptCompiler parser) {
    parser.enter();
    if (parser.token.equals("|") || parser.token.equals("&")) parser.advance();
    do {
      while (PREFIXES.contains(parser.token)) parser.advance();
      if (parser.token.equals("<")) group(parser);
      if (parser.token.equals("(")) {
        group(parser);
        if (parser.take("=>")) type(parser);
      } else if (parser.token.equals("[") || parser.token.equals("{")) group(parser);
      else {
        parser.take("-");
        if (parser.decoded == null && !typeAtom(parser.token)) throw parser.syntax("Expected type");
        parser.advance();
        while (parser.take(".")) parser.name();
        if (parser.token.equals("<")
            && parser.probe(
                () -> {
                  group(parser);
                  return true;
                })) group(parser);
      }
      while (parser.token.equals("[") && !parser.lineBefore) group(parser);
    } while (parser.take("|") || parser.take("&"));
    parser.depth--;
  }

  static void annotation(ScriptCompiler parser) {
    if (parser.ts && parser.take(":")) type(parser);
  }

  static void parameterType(ScriptCompiler parser) {
    if (parser.ts) {
      parser.take("?");
      annotation(parser);
    }
  }

  static boolean typeDeclaration(ScriptCompiler parser) {
    if (!parser.ts) return false;
    if (parser.token.equals("enum")) throw parser.syntax("Enums require transformation");
    if (!Set.of("type", "interface").contains(parser.token)
        || !parser.probe(
            () -> {
              parser.advance();
              parser.name();
              return true;
            })) return false;
    boolean alias = parser.advance().equals("type");
    parser.name();
    if (parser.token.equals("<")) group(parser);
    if (alias) {
      parser.need("=");
      type(parser);
      parser.endItem();
    } else {
      if (parser.take("extends")) {
        do {
          type(parser);
        } while (parser.take(","));
      }
      if (!parser.token.equals("{")) throw parser.syntax("Expected interface body");
      group(parser);
      parser.take(";");
    }
    return true;
  }

  // Words that cannot start a parameter list. Without this test, the lookahead for an arrow scans
  // each wrapper such as (function () { ... }), and that can be the whole source.
  private static final List<String> NOT_PARAMETERS =
      List.of("function", "new", "typeof", "void", "delete", "this", "true", "false", "null");

  // False if the text after an opening parenthesis surely does not start parameters. True if the
  // lookahead must scan the group.
  private static boolean parameterStart(String source, int at) {
    int n = source.length();
    while (at < n && (source.charAt(at) == ' ' || source.charAt(at) == '\t')) at++;
    if (at == n) return true;
    char c = source.charAt(at);
    if (Lexer.digit(c) || "'\"`!~(+-".indexOf(c) >= 0) return false;
    if (!Lexer.asciiStart(c)) return true;
    int stop = at + 1;
    while (stop < n && (Lexer.asciiStart(source.charAt(stop)) || Lexer.digit(source.charAt(stop))))
      stop++;
    if (stop < n && (source.charAt(stop) == '\\' || source.charAt(stop) > 127)) return true;
    for (String word : NOT_PARAMETERS)
      if (word.length() == stop - at && source.startsWith(word, at)) return false;
    return true;
  }

  static boolean arrowAhead(ScriptCompiler parser) {
    if (!parser.token.equals("(")
        && !parser.token.equals("async")
        && !(parser.ts && parser.token.equals("<"))) {
      if (!identifier(parser.token)) return false;
      int i = parser.afterSpaces();
      if (parser.source.startsWith("=>", i)) return true;
      if (!parser.source.startsWith("/*", i)) return false;
      return parser.probe(
          () -> {
            parser.advance();
            return !parser.lineBefore && parser.token.equals("=>");
          });
    }
    if (parser.token.equals("(") && !parameterStart(parser.source, parser.end)) return false;
    return parser.probe(
        () -> {
          if (parser.take("async")) {
            if (parser.token.equals("=>")) return !parser.lineBefore;
            if (identifier(parser.token)) {
              if (parser.lineBefore) return false;
              parser.advance();
              return !parser.lineBefore && parser.token.equals("=>");
            }
          }
          if (parser.token.equals("<")) group(parser);
          if (!parser.token.equals("(")) return false;
          parser.bindingGroup();
          annotation(parser);
          return !parser.lineBefore && parser.token.equals("=>");
        });
  }
}
