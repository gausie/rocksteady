package rocksteady.nativeapi;

import static rocksteady.internal.runtime.Values.arg;

/** Strict conversions. Missing values are undefined. Numbers are never silently truncated. */
public final class NativeArguments {
  private final NativeContext context;
  private final Object[] values;

  NativeArguments(NativeContext context, Object[] values) {
    this.context = context;
    this.values = values;
  }

  public int size() {
    return values.length;
  }

  /** A copy for forwarding arguments to a host dispatcher. */
  public Object[] toArray() {
    return values.clone();
  }

  public Object get(int index) {
    if (index < 0) throw new IndexOutOfBoundsException(index);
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

  private rocksteady.JsException expected(int i, String name) {
    return context.typeError("Expected " + name + " at argument " + i);
  }
}
