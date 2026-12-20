package ie.gaus.rocksteady.bindings;

import java.lang.annotation.*;

/// Exports a public static method, as a function of a [JsModule] or a static method of a [JsType]
/// class. Overloading works as for [JsFunction].
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.SOURCE)
public @interface JsStaticFunction {
  /// The JavaScript name.
  ///
  /// @return the name, or an empty string to use the Java method name
  String value() default "";
}
