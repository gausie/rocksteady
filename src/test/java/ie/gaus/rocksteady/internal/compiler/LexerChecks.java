package ie.gaus.rocksteady.internal.compiler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ie.gaus.rocksteady.JsException;
import org.junit.jupiter.api.Test;

/** Check maximal munch, source positions and the boundary with non-ASCII tokens. */
public final class LexerChecks {
  @Test
  void syntaxErrors() {
    error("0_1n", "Invalid numeric separator at offset 0");
    error("async\n(foo) => { }", "Invalid async arrow prefix at offset 6");
  }

  @Test
  void maximalMunch() {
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
  }

  @Test
  void sourcePositions() {
    var parser = new ScriptCompiler("x/*\n*/\n a=>a");
    assertThat(parser.lineBefore).isFalse();
    assertThat(parser.pos).isEqualTo(0);
    assertThat(parser.end).isEqualTo(1);
    parser.advance();
    assertThat(parser.lineBefore).isTrue();
    assertThat(parser.pos).isEqualTo(8);
    assertThat(parser.end).isEqualTo(9);
  }

  @Test
  void instructionBufferIsImmutable() {
    var code = new ScriptCompiler("var x=3; x;").compile();
    // The compiler transfers ownership of its buffer to the script.
    assertThatThrownBy(() -> code.instructions().clear())
        .isInstanceOf(UnsupportedOperationException.class);
  }

  // Strictness is decided when a token is consumed and when a directive is found, so the
  // tokens around a strict region follow the code they belong to.
  @Test
  void strictness() {
    sloppy("function f() { 'use strict' }\n010");
    sloppy("function f() { 'use strict' }\n'\\01'");
    sloppy("var C = class {}\n'\\01'");
    sloppyError("'use strict'\n010", "Invalid leading zero at offset 13");
    sloppyError("'use strict'; '\\01'", "Legacy numeric escape at offset 14");
    sloppyError("'\\01'; 'use strict'", "Legacy numeric escape at offset 19");
    sloppyError("function f() { '\\8'; 'use strict' }", "Legacy numeric escape at offset 34");
    sloppyError("`\\01`", "Legacy numeric escape at offset 0");
    sloppyError("function f(a, a) { 'use strict' }", "Duplicate parameter at offset 33");
    sloppyError("function f(static) { 'use strict' }", "Restricted parameter at offset 35");
    sloppyError("function static() { 'use strict' }", "Restricted function name at offset 34");
    sloppyError("(function eval() { 'use strict' })", "Restricted function name at offset 33");
    sloppyError("({ m(a, a) {} })", "Duplicate parameter at offset 9");
    // Arrows inherit sloppy mode; everything inside a class is strict.
    sloppy("var f = () => { with ({}) {} return 010 }");
    sloppy("({ m() { return 010 } })");
    sloppyError("class static {}", "Reserved identifier static at offset 6");
    sloppyError("class C extends (010, Object) {}", "Invalid leading zero at offset 17");
    sloppyError("class C { [010] = 1 }", "Invalid leading zero at offset 11");
    sloppyError("class C { x = 010 }", "Invalid leading zero at offset 14");
    sloppyError("class C { m() { return () => 010 } }", "Invalid leading zero at offset 29");
    // A legacy octal integer has no fraction, so a following dot starts a member.
    sloppy("07.toString(); 08.5; ({ 010: 1 })[8]");
    sloppyError("07.5", "Expected ; at offset 2");
    sloppyError("07e1", "Invalid leading zero at offset 0");
  }

  // A lookahead skips a bracket group that an earlier lookahead scanned. The result must be the
  // same as a new scan, also at the nesting limit and when the scan fails.
  @Test
  void lookaheadGroups() {
    sloppy("((a, b) => a + b)(1, 2)");
    sloppy("(((x) => x)(((y) => y)(5)))");
    sloppy("var a, b; [[a, b] = [1, 2]]; a + b");
    sloppy("({x: [{y} = {y: 4}][0].y})");
    sloppy("((a = `${(1)}`) => a)()");
    sloppy("(/[)]/.test(')'))");
    sloppy("({ 'a': [x, {y: z}] } = obj)");
    sloppy("([a] = [(b) => b]) => a");
    sloppy("f((a) => (b) => (c) => a + b + c)");
    sloppyError("(function(){}) => 1", "Reserved identifier function at offset 1");
    sloppyError("(a)\n=> 1", "Missing operand before => at offset 4");
    sloppyError("'use strict'; ((a, 010) => 1)", "Expected identifier at offset 19");
    sloppyError("({a: function(){}} = 1)", "Invalid assignment reference at offset 17");
    sloppyError("[({a})] = [1]", "Invalid assignment reference at offset 6");
    sloppy("x = " + "(".repeat(190) + "(a) => a" + ")".repeat(190));
    sloppyError(
        "x = " + "(".repeat(199) + "(a) => a" + ")".repeat(199), "Nesting limit at offset 202");
    sloppy("f(" + "{a:".repeat(190) + "1" + "}".repeat(190) + ")");
    sloppyError(
        "f(" + "{a:".repeat(199) + "1" + "}".repeat(199) + ")", "Nesting limit at offset 596");
  }

  private static void sloppy(String source) {
    new ScriptCompiler(source, false, true).compile();
  }

  private static void sloppyError(String source, String expected) {
    assertThatThrownBy(() -> new ScriptCompiler(source, false, true).compile())
        .as(source)
        .isInstanceOf(JsException.class)
        .hasMessage("SyntaxError: " + expected);
  }

  private static void error(String source, String expected) {
    assertThatThrownBy(() -> new ScriptCompiler(source).compile())
        .isInstanceOf(JsException.class)
        .hasMessage("SyntaxError: " + expected);
  }

  private static void tokens(String source, String... expected) {
    var parser = new ScriptCompiler(source);
    for (String item : expected) {
      assertThat(parser.token).as("token at %d", parser.pos).isEqualTo(item);
      parser.advance();
    }
    assertThat(parser.token).as("unconsumed token").isEmpty();
    assertThat(parser.pos).isEqualTo(source.length());
  }
}
