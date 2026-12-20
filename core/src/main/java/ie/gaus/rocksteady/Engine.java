package ie.gaus.rocksteady;

import ie.gaus.rocksteady.internal.compiler.ScriptCompiler;
import ie.gaus.rocksteady.internal.runtime.Errors.ErrorValue;
import ie.gaus.rocksteady.internal.runtime.Functions.Closure;
import ie.gaus.rocksteady.internal.runtime.Values;

/// Entry points for compiling source and configuring realms.
///
/// Compilation is independent of any realm. A [CompiledScript] or [CompiledModule] can be run in
/// many realms, on any thread, and keeps its generated JVM code between runs.
///
/// All source is compiled as strict-mode code. TypeScript is accepted only in its erasable form:
/// type annotations, interfaces, aliases, generics, `as`, `satisfies`, non-null assertions and
/// type-only imports are removed without type checking. Enums, namespaces with runtime code,
/// parameter properties, decorators and TSX are rejected.
///
/// {@snippet :
/// var script = Engine.compile("[1, 2, 3].map(n => n * 2).join()");
/// String doubled = (String) new Realm().run(script); // "2,4,6"
/// }
public final class Engine {
  private Engine() {}

  /// The JavaScript `undefined` value. The same object as [Undefined#INSTANCE].
  public static final Undefined UNDEFINED = Undefined.INSTANCE;

  /// Starts configuring a realm. The realm belongs to the thread that calls [Realm.Builder#build].
  ///
  /// @return a builder with the default settings of [Realm#Realm()]
  public static Realm.Builder realm() {
    return new Realm.Builder();
  }

  /// Compiles a JavaScript script.
  ///
  /// @param source the script text
  /// @return the compiled script
  /// @throws JsException of kind `SyntaxError` if the source does not parse
  public static CompiledScript compile(String source) {
    return new CompiledScript(new ScriptCompiler(source));
  }

  /// Compiles a TypeScript script by erasing its types.
  ///
  /// @param source the script text
  /// @return the compiled script
  /// @throws JsException of kind `SyntaxError` if the source does not parse or uses TypeScript
  ///   syntax that needs code generation
  public static CompiledScript compileTypeScript(String source) {
    return new CompiledScript(new ScriptCompiler(source, true));
  }

  /// Compiles a JavaScript ES module. Imports are resolved later, when the module is linked in a
  /// realm with [Realm#runModule(String, CompiledModule, ModuleResolver)].
  ///
  /// @param source the module text
  /// @return the compiled module
  /// @throws JsException of kind `SyntaxError` if the source does not parse
  public static CompiledModule compileModule(String source) {
    return new CompiledModule(new ScriptCompiler(source));
  }

  /// Compiles a TypeScript ES module by erasing its types.
  ///
  /// @param source the module text
  /// @return the compiled module
  /// @throws JsException of kind `SyntaxError` if the source does not parse or uses TypeScript
  ///   syntax that needs code generation
  public static CompiledModule compileTypeScriptModule(String source) {
    return new CompiledModule(new ScriptCompiler(source, true));
  }

  /// Formats a value for diagnostics without running any JavaScript.
  ///
  /// Numbers use JavaScript formatting, so `42.0` becomes `42`. An `Error` shows its intrinsic kind
  /// and own string message, even if the script replaced `toString` or installed throwing getters.
  /// Functions show as `[function]`. Use [ie.gaus.rocksteady.nativeapi.NativeContext#string] when
  /// you want JavaScript's own string conversion instead.
  ///
  /// @param v any value returned by or passed to JavaScript
  /// @return a short description of the value
  public static String display(Object v) {
    if (v instanceof ErrorValue error) return error.diagnostic();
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
