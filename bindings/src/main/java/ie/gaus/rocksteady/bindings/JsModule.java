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
/// var modules = ModuleResolver.builder()
///     .nativeModule(CatalogBindings.ID, CatalogBindings.create(new Catalog()))
///     .directory(scripts)
///     .build();
/// var realm = Realm.builder().modules(modules).build();
/// }
///
/// For a class `Catalog`, the processor generates the class `CatalogBindings`. This class has these
/// members:
///
/// - `ID`, the specifier that you use to register the module.
/// - `create(Catalog)`, which makes the module for an instance of the class. If the class exports
///   only static methods, `create()` has no parameters.
///
/// The module exports these items:
///
/// - The [JsFunction] and [JsStaticFunction] methods of the class.
/// - The [JsType] classes that are nested directly in the class.
/// - The classes in [#types()].
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.SOURCE)
public @interface JsModule {
  /// The module ID.
  ///
  /// @return the ID, or an empty string to use the name of the Java class
  String value() default "";

  /// More [JsType] classes to export, in addition to the classes nested in this class. The
  /// same compilation must compile these classes.
  ///
  /// @return the classes
  Class<?>[] types() default {};
}
