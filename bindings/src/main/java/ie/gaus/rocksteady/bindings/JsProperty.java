package ie.gaus.rocksteady.bindings;

import java.lang.annotation.*;

/// Exports a getter as a read-only property of a [JsType] instance.
///
/// To make the property writable, also annotate a public `void` method taking one parameter of the
/// getter's type, with the same JavaScript name:
///
/// {@snippet :
/// @JsProperty("quantity")
/// public int count() { return count; }
///
/// @JsProperty("quantity")
/// public void setCount(int value) { count = value; }
/// }
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.SOURCE)
public @interface JsProperty {
  /// The JavaScript name.
  ///
  /// @return the name, or an empty string to use the Java method name
  String value() default "";
}
