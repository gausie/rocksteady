package ie.gaus.rocksteady.bindings;

import java.lang.annotation.*;

/// Exports a getter as a read-only property of a [JsType] instance.
///
/// To make the property writable, also put this annotation on a setter, with the same JavaScript
/// name. The setter must be a public `void` method that has one parameter of the getter's type:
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
  /// @return the name, or an empty string to use the name of the Java method
  String value() default "";
}
