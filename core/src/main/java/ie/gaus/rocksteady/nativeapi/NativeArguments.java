package ie.gaus.rocksteady.nativeapi;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.runtime.Values.arg;

/**
 * Strict conversions. Missing values are undefined. Numbers are never silently truncated. A realm
 * can reuse its empty arguments. {@link #toArray()} always returns a separate copy.
 */
public final class NativeArguments {
  private final NativeContext context;
  private final Object[] values;
  private final Object single;

  NativeArguments(NativeContext context, Object[] values) {
    this.context = context;
    this.values = values;
    this.single = null;
  }

  // A direct unary call can keep the argument itself, even when that argument is null.
  NativeArguments(NativeContext context, Object single) {
    this.context = context;
    this.values = null;
    this.single = single;
  }

  public int size() {
    return values == null ? 1 : values.length;
  }

  /** A copy for forwarding arguments to a host dispatcher. */
  public Object[] toArray() {
    return values == null ? new Object[] {single} : values.clone();
  }

  public Object get(int index) {
    if (index < 0) throw new IndexOutOfBoundsException(index);
    if (values == null) return index == 0 ? single : UNDEFINED;
    return arg(values, index);
  }

  public String getString(int i) {
    if (get(i) instanceof String v) return v;
    throw expected(i, "string");
  }

  public double getDouble(int i) {
    if (get(i) instanceof Double v) return v;
    throw expected(i, "number");
  }

  public boolean getBoolean(int i) {
    if (get(i) instanceof Boolean v) return v;
    throw expected(i, "boolean");
  }

  public int getInt(int i) {
    double n = getDouble(i);
    if (n == (int) n) return (int) n;
    throw expected(i, "integer");
  }

  public <T> T get(int i, NativeType<T> type) {
    return type.unwrap(context, get(i));
  }

  private ie.gaus.rocksteady.JsException expected(int i, String name) {
    return context.typeError("Expected " + name + " at argument " + i);
  }
}
