package ie.gaus.rocksteady.bindings;

import java.lang.annotation.*;

/// Exports a public instance method as a function of a [JsModule] or as a method of a [JsType].
///
/// Two or more Java methods can have the same JavaScript name if they have different numbers of
/// parameters. If the first parameter has the type [ie.gaus.rocksteady.nativeapi.NativeContext],
/// the engine gives its value, and that parameter does not count.
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.SOURCE)
public @interface JsFunction {
  /// The JavaScript name.
  ///
  /// @return the name, or an empty string to use the name of the Java method
  String value() default "";
}
