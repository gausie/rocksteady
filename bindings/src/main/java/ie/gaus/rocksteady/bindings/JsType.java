package ie.gaus.rocksteady.bindings;

import java.lang.annotation.*;

/// Generates a [ie.gaus.rocksteady.nativeapi.NativeType] for a class.
///
/// For a class `Item` the processor generates `ItemBindings`, or `Outer_ItemBindings` for a nested
/// class, with a static `TYPE` field holding the registration. Only members annotated with
/// [JsConstructor], [JsFunction], [JsStaticFunction] or [JsProperty] are exposed.
///
/// Types nested directly in a [JsModule] class are exported by that module automatically.
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.SOURCE)
public @interface JsType {
  /// The JavaScript class name.
  ///
  /// @return the name, or an empty string to use the Java class name
  String value() default "";
}
