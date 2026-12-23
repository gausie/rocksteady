package ie.gaus.rocksteady.nativeapi;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.runtime.Values.arg;

/// The arguments of a call to a native function, method, constructor or accessor.
///
/// The typed getters do not convert values as JavaScript does. They accept only a value of the
/// expected type. For other values, they throw a `TypeError` into the script, and the error gives
/// the position of the argument. A missing argument has the value
/// [ie.gaus.rocksteady.Engine#UNDEFINED].
///
/// {@snippet :
/// NativeModule.builder()
///     .function("repeat", 2, (ctx, args) -> args.getString(0).repeat(args.getInt(1)))
///     .build();
/// }
///
/// An instance is valid only during the call that it was given to.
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

  /// Returns the number of arguments that the script gave.
  ///
  /// @return the argument count
  public int size() {
    return values == null ? 1 : values.length;
  }

  /// Copies the arguments into a new array, for example to send them to a different call.
  ///
  /// @return a new array of the arguments
  public Object[] toArray() {
    return values == null ? new Object[] {single} : values.clone();
  }

  /// Returns an argument, but does not convert it.
  ///
  /// @param index the zero-based position
  /// @return the argument, or [ie.gaus.rocksteady.Engine#UNDEFINED] if the script did not give it
  /// @throws IndexOutOfBoundsException if `index` is negative
  public Object get(int index) {
    if (index < 0) throw new IndexOutOfBoundsException(index);
    if (values == null) return index == 0 ? single : UNDEFINED;
    return arg(values, index);
  }

  /// Returns an argument that must be a string.
  ///
  /// @param i the zero-based position
  /// @return the string
  /// @throws ie.gaus.rocksteady.JsException of kind `TYPE_ERROR` if the argument is not a string
  public String getString(int i) {
    if (get(i) instanceof String v) return v;
    throw expected(i, "string");
  }

  /// Returns an argument that must be a number.
  ///
  /// @param i the zero-based position
  /// @return the number
  /// @throws ie.gaus.rocksteady.JsException of kind `TYPE_ERROR` if the argument is not a number
  public double getDouble(int i) {
    if (get(i) instanceof Double v) return v;
    throw expected(i, "number");
  }

  /// Returns an argument that must be a boolean.
  ///
  /// @param i the zero-based position
  /// @return the boolean
  /// @throws ie.gaus.rocksteady.JsException of kind `TYPE_ERROR` if the argument is not a boolean
  public boolean getBoolean(int i) {
    if (get(i) instanceof Boolean v) return v;
    throw expected(i, "boolean");
  }

  /// Returns an argument that must be a number with an exact `int` value.
  ///
  /// @param i the zero-based position
  /// @return the integer
  /// @throws ie.gaus.rocksteady.JsException of kind `TYPE_ERROR` if the argument is not a number,
  ///   has a fractional part or is not in the `int` range
  public int getInt(int i) {
    double n = getDouble(i);
    if (n == (int) n) return (int) n;
    throw expected(i, "integer");
  }

  /// Returns the Java object of an argument. The argument must be an instance of a native type from
  /// this realm.
  ///
  /// @param <T> the Java type
  /// @param i the zero-based position
  /// @param type the native type registration
  /// @return the Java object
  /// @throws ie.gaus.rocksteady.JsException of kind `TYPE_ERROR` if the argument is not an instance
  ///   of `type` in this realm
  public <T> T get(int i, NativeType<T> type) {
    return type.unwrap(context, get(i));
  }

  private ie.gaus.rocksteady.JsException expected(int i, String name) {
    return context.typeError("Expected " + name + " at argument " + i);
  }
}
