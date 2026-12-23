package ie.gaus.rocksteady;

import ie.gaus.rocksteady.internal.compiler.ScriptCompiler;
import ie.gaus.rocksteady.internal.runtime.Errors.ErrorValue;
import ie.gaus.rocksteady.internal.runtime.Functions.Closure;
import ie.gaus.rocksteady.internal.runtime.GuestException;
import ie.gaus.rocksteady.internal.runtime.HostFunction;
import ie.gaus.rocksteady.internal.runtime.Values;
import java.util.Objects;

/// Entry points that compile source.
///
/// Compilation does not depend on a realm. You can run a [CompiledScript] or a [CompiledModule] in
/// many realms and on any thread. It keeps its generated JVM code between runs.
///
/// The engine compiles a JavaScript script as sloppy-mode code, unless the script starts with a
/// `"use strict"` directive. Modules and TypeScript are always strict-mode code. To compile a
/// script as strict-mode code without the directive, use [#compileStrict(String)].
///
/// The engine accepts TypeScript only in its erasable form. The engine removes these items and does
/// not check the types:
///
/// - Type annotations, interfaces, aliases and generics.
/// - `as`, `satisfies` and non-null assertions.
/// - Type-only imports.
///
/// The engine rejects enums, namespaces with runtime code, parameter properties, decorators and
/// TSX.
///
/// {@snippet :
/// var script = Engine.compile("[1, 2, 3].map(n => n * 2).join()");
/// String doubled = (String) new Realm().run(script); // "2,4,6"
/// }
public final class Engine {
  private Engine() {}

  /// The JavaScript `undefined` value.
  public static final Undefined UNDEFINED = Undefined.INSTANCE;

  /// Compiles a JavaScript script. The script is sloppy-mode code, unless it starts with a `"use
  /// strict"` directive.
  ///
  /// @param source the script text
  /// @return the compiled script
  /// @throws JsException of kind `SYNTAX_ERROR` if the parser cannot parse the source
  public static CompiledScript compile(String source) {
    return new CompiledScript(new ScriptCompiler(source, false, true), null);
  }

  /// Compiles a JavaScript script and gives it an ID.
  ///
  /// Stack traces use the ID as the name of the script. The dynamic `import()` calls of the script
  /// use the ID as their base. For a syntax error, [JsException#frames()] gives the ID and the
  /// position.
  ///
  /// @param source the script text
  /// @param id the ID of the script, for example a file name
  /// @return the compiled script
  /// @throws JsException of kind `SYNTAX_ERROR` if the parser cannot parse the source
  public static CompiledScript compile(String source, String id) {
    return compile(source, Objects.requireNonNull(id), false, false);
  }

  /// Compiles a JavaScript script as strict-mode code. The result is the same as when the script
  /// starts with a `"use strict"` directive.
  ///
  /// Use this method to keep the behavior of strict mode for scripts that do not have the
  /// directive. For example, an assignment to an undeclared name then throws a `ReferenceError`. It
  /// does not create a global. To make the code that a realm compiles while it runs also strict,
  /// use [Realm.Builder#forceStrict()].
  ///
  /// @param source the script text
  /// @return the compiled script
  /// @throws JsException of kind `SYNTAX_ERROR` if the parser cannot parse the source
  public static CompiledScript compileStrict(String source) {
    return new CompiledScript(new ScriptCompiler(source), null);
  }

  /// Compiles a JavaScript script as strict-mode code and gives it an ID. Refer to
  /// [#compileStrict(String)] and [#compile(String, String)].
  ///
  /// @param source the script text
  /// @param id the ID of the script, for example a file name
  /// @return the compiled script
  /// @throws JsException of kind `SYNTAX_ERROR` if the parser cannot parse the source
  public static CompiledScript compileStrict(String source, String id) {
    return compile(source, Objects.requireNonNull(id), false, true);
  }

  /// Compiles a TypeScript script. The engine erases the types of the script. The script is always
  /// strict-mode code.
  ///
  /// @param source the script text
  /// @return the compiled script
  /// @throws JsException of kind `SYNTAX_ERROR` if the parser cannot parse the source, or if the
  ///   source uses TypeScript syntax that needs code generation
  public static CompiledScript compileTypeScript(String source) {
    return new CompiledScript(new ScriptCompiler(source, true), null);
  }

  /// Compiles a TypeScript script and gives it an ID. The engine erases the types of the script.
  /// Refer to [#compile(String, String)].
  ///
  /// @param source the script text
  /// @param id the ID of the script, for example a file name
  /// @return the compiled script
  /// @throws JsException of kind `SYNTAX_ERROR` if the parser cannot parse the source, or if the
  ///   source uses TypeScript syntax that needs code generation
  public static CompiledScript compileTypeScript(String source, String id) {
    return compile(source, Objects.requireNonNull(id), true, true);
  }

  private static CompiledScript compile(
      String source, String id, boolean typeScript, boolean strict) {
    try {
      return new CompiledScript(new ScriptCompiler(source, typeScript, !strict), id);
    } catch (GuestException e) {
      throw e.inSource(id, source, false);
    }
  }

  /// Compiles a JavaScript ES module. The imports are resolved later, when a realm links the module
  /// with [Realm#runModule(String, CompiledModule, ModuleResolver)].
  ///
  /// @param source the module text
  /// @return the compiled module
  /// @throws JsException of kind `SYNTAX_ERROR` if the parser cannot parse the source
  public static CompiledModule compileModule(String source) {
    return new CompiledModule(new ScriptCompiler(source));
  }

  /// Compiles a TypeScript ES module. The engine erases the types of the module.
  ///
  /// @param source the module text
  /// @return the compiled module
  /// @throws JsException of kind `SYNTAX_ERROR` if the parser cannot parse the source, or if the
  ///   source uses TypeScript syntax that needs code generation
  public static CompiledModule compileTypeScriptModule(String source) {
    return new CompiledModule(new ScriptCompiler(source, true));
  }

  /// Formats a value for diagnostics. This method does not run JavaScript.
  ///
  /// Numbers use JavaScript formatting. For example, `42.0` becomes `42`. An `Error` shows its
  /// intrinsic kind and its own string message. This is also true if the script replaced `toString`
  /// or installed getters that throw. Functions show as `[function]`. If you want the string
  /// conversion of JavaScript, use [ie.gaus.rocksteady.nativeapi.NativeContext#string].
  ///
  /// @param v a value that JavaScript returned, or a value that the host gave to JavaScript
  /// @return a short description of the value
  public static String display(Object v) {
    if (v instanceof ErrorValue error) return error.diagnostic();
    // An engine error a script caught has no error object. Never show its Java class.
    if (v instanceof JsException error) return error.getMessage();
    if (v instanceof Double n) {
      if (Math.abs(n) < 1e16 && n == n.longValue()) return Values.integerString(n.longValue());
      if (Math.abs(n) == Double.MIN_VALUE) return n < 0 ? "-5e-324" : "5e-324";
      String shortest = Double.toString(n);
      int e = shortest.indexOf('E');
      if (e < 0) return shortest;
      int exponent = Integer.parseInt(shortest.substring(e + 1));
      if (exponent >= -6 && exponent < 21)
        return java.math.BigDecimal.valueOf(n).stripTrailingZeros().toPlainString();
      String mantissa = shortest.substring(0, e);
      if (mantissa.endsWith(".0")) mantissa = mantissa.substring(0, mantissa.length() - 2);
      return mantissa + "e" + (exponent > 0 ? "+" : "") + exponent;
    }
    if (v instanceof Closure || v instanceof HostFunction) return "[function]";
    return String.valueOf(v);
  }
}
