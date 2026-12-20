package ie.gaus.rocksteady.bindings;

import java.lang.annotation.*;

/// Generates a [ie.gaus.rocksteady.nativeapi.NativeModule] for a class.
///
/// {@snippet :
/// @JsModule("catalog")
/// public final class Catalog {
///   @JsFunction
///   public double lookup(String sku) { return sku.equals("tea") ? 7 : 3; }
/// }
///
/// var realm = new Realm().nativeModule(CatalogBindings.ID, CatalogBindings.create(new Catalog()));
/// }
///
/// For a class `Catalog` the processor generates `CatalogBindings` with:
///
/// - `ID`, the module ID to register it under, and
/// - `create(Catalog)`, which builds the module around an instance. If the class only exports
///   static methods, `create()` takes no arguments.
///
/// The module exports the class's [JsFunction] and [JsStaticFunction] methods, the [JsType]
/// classes nested directly inside it and the classes listed in [#types()].
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.SOURCE)
public @interface JsModule {
  /// The module ID.
  ///
  /// @return the ID, or an empty string to use the Java class name
  String value() default "";

  /// Further [JsType] classes to export, in addition to those nested in this class. They must be
  /// compiled in the same compilation.
  ///
  /// @return the classes
  Class<?>[] types() default {};
}
