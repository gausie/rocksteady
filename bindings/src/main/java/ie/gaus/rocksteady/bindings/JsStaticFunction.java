package ie.gaus.rocksteady.bindings;

import java.lang.annotation.*;

/// Exports a public static method as a function of a [JsModule] or as a static method of a [JsType]
/// class. Two or more methods can have the same JavaScript name, with the same rules as for
/// [JsFunction].
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.SOURCE)
public @interface JsStaticFunction {
  /// The JavaScript name.
  ///
  /// @return the name, or an empty string to use the name of the Java method
  String value() default "";
}
