package ie.gaus.rocksteady.internal.compiler;

import ie.gaus.rocksteady.JsException;

/** Check maximal munch, source positions and the boundary with non-ASCII tokens. */
public final class LexerChecks {
  public static void run() {
    error("0_1n", "Invalid numeric separator at offset 0");
    error("async\n(foo) => { }", "Invalid async arrow prefix at offset 6");
    String symbols =
        "( ) [ ] { } ; : , @ ~ . ... + ++ += - -- -= * ** *= **= / /= % %= ^ ^= ! != !== = == === => < <= << <<= > >= >> >>= >>> >>>= & &= && &&= | |= || ||= ? ?. ?? ??=";
    tokens(symbols, symbols.split(" "));
    tokens("a?.3:.25", "a", "?", ".3", ":", ".25");
    tokens("a?.b??=x>>>1", "a", "?.", "b", "??=", "x", ">>>", "1");
    tokens(
        "a123_b $x Aβ æ2 ab\\u0063 #foo a\\u{62}c",
        "a123_b",
        "$x",
        "Aβ",
        "æ2",
        "abc",
        "#foo",
        "abc");
    tokens(
        "0 1_000 3. 4e-2 5.0E+4 0x1_Fn 0o70 0B10 .1_2 1n",
        "0",
        "1000",
        "3.",
        "4e-2",
        "5.0E+4",
        "0x1Fn",
        "0o70",
        "0B10",
        ".12",
        "1n");
    tokens(" ".repeat(1024) + "a1 a2 a1 abc abd abc", "a1", "a2", "a1", "abc", "abd", "abc");
    var parser = new ScriptCompiler("x/*\n*/\n a=>a");
    if (parser.lineBefore || parser.pos != 0 || parser.end != 1) throw new AssertionError();
    parser.advance();
    if (!parser.lineBefore || parser.pos != 8 || parser.end != 9) throw new AssertionError();
    var code = new ScriptCompiler("var x=3; x;").compile();
    try {
      code.instructions().clear();
      throw new AssertionError("Mutable instruction buffer");
    } catch (UnsupportedOperationException expected) {
      // The compiler transfers ownership of its buffer to the script.
    }
  }

  private static void error(String source, String expected) {
    try {
      new ScriptCompiler(source).compile();
      throw new AssertionError("Expected a syntax error");
    } catch (JsException ex) {
      if (!ex.getMessage().equals("SyntaxError: " + expected)) throw new AssertionError(ex);
    }
  }

  private static void tokens(String source, String... expected) {
    var parser = new ScriptCompiler(source);
    for (String item : expected) {
      if (!item.equals(parser.token))
        throw new AssertionError(
            "Token at " + parser.pos + " expected " + item + " got " + parser.token);
      parser.advance();
    }
    if (!parser.token.isEmpty() || parser.pos != source.length())
      throw new AssertionError("Unconsumed token " + parser.token);
  }
}
