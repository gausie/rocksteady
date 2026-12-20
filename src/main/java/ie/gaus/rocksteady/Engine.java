package ie.gaus.rocksteady;

import ie.gaus.rocksteady.internal.compiler.ScriptCompiler;
import ie.gaus.rocksteady.internal.runtime.Errors.ErrorValue;
import ie.gaus.rocksteady.internal.runtime.Functions.Closure;
import ie.gaus.rocksteady.internal.runtime.Values;

/** Compile JavaScript or erasable TypeScript for use in one or more realms. */
public final class Engine {
  private Engine() {}

  public static final Undefined UNDEFINED = Undefined.INSTANCE;

  /** Configure an isolated realm for the current thread. */
  public static Realm.Builder realm() {
    return new Realm.Builder();
  }

  public static CompiledScript compile(String source) {
    return new CompiledScript(new ScriptCompiler(source));
  }

  public static CompiledScript compileTypeScript(String source) {
    return new CompiledScript(new ScriptCompiler(source, true));
  }

  public static CompiledModule compileModule(String source) {
    return new CompiledModule(new ScriptCompiler(source));
  }

  public static CompiledModule compileTypeScriptModule(String source) {
    return new CompiledModule(new ScriptCompiler(source, true));
  }

  /**
   * Format a guest value without running JavaScript. Errors use their intrinsic kind and any own
   * string message. For guest coercion, use a native context's string method.
   */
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
