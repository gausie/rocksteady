/// Annotations that generate [ie.gaus.rocksteady.nativeapi.NativeModule] and
/// [ie.gaus.rocksteady.nativeapi.NativeType] registrations at compile time.
///
/// Add `rocksteady-bindings` as a compile-only dependency and annotation processor. It has no
/// runtime role: the annotations are discarded after compilation, and the generated classes call
/// your methods directly through the ordinary [ie.gaus.rocksteady.nativeapi] builders.
///
/// {@snippet lang=groovy :
/// dependencies {
///     compileOnly 'ie.gaus:rocksteady-bindings:VERSION'
///     annotationProcessor 'ie.gaus:rocksteady-bindings:VERSION'
/// }
/// }
///
/// Annotated methods may use `int`, `double`, `boolean`, non-null [String], [JsType] classes and
/// [Object] for any JavaScript value, as parameters and results. A `void` method returns
/// `undefined`. A first parameter of type [ie.gaus.rocksteady.nativeapi.NativeContext] receives the
/// realm's context. Other signatures are compile errors; use the builders for those.
///
/// ## TypeScript declarations
///
/// Pass `-Arocksteady.typescript=true` to the compiler to also generate a `.d.ts` file for each
/// module, under `META-INF/rocksteady/types/` in the class output, for use in TypeScript projects.
package ie.gaus.rocksteady.bindings;
