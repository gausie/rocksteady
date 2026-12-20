package ie.gaus.rocksteady.bindings;

import java.lang.annotation.*;

/// Exports a public instance method, as a function of a [JsModule] or a method of a [JsType].
///
/// Several Java methods may share a JavaScript name if they take different numbers of arguments. A
/// leading [ie.gaus.rocksteady.nativeapi.NativeContext] parameter is supplied by the engine and
/// does not count.
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.SOURCE)
public @interface JsFunction {
  /// The JavaScript name.
  ///
  /// @return the name, or an empty string to use the Java method name
  String value() default "";
}
