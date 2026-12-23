package ie.gaus.rocksteady.bindings;

import java.lang.annotation.*;

/// Generates a [ie.gaus.rocksteady.nativeapi.NativeType] for a class.
///
/// For a class `Item`, the processor generates the class `ItemBindings`. For a nested class, it
/// generates `Outer_ItemBindings`. This class has a static `TYPE` field that contains the
/// registration. Scripts can see only the members that have the annotation [JsConstructor],
/// [JsFunction], [JsStaticFunction] or [JsProperty].
///
/// A [JsModule] class automatically exports the types that are nested directly in it.
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.SOURCE)
public @interface JsType {
  /// The JavaScript class name.
  ///
  /// @return the name, or an empty string to use the name of the Java class
  String value() default "";
}
