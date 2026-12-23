/// Annotations that generate [ie.gaus.rocksteady.nativeapi.NativeModule] and
/// [ie.gaus.rocksteady.nativeapi.NativeType] registrations at compile time.
///
/// Add `rocksteady-bindings` as a compile-only dependency and as an annotation processor. It has no
/// function at runtime. The compiler discards the annotations, and the generated classes call your
/// methods directly through the usual [ie.gaus.rocksteady.nativeapi] builders.
///
/// {@snippet lang=groovy :
/// dependencies {
///     compileOnly 'ie.gaus:rocksteady-bindings:VERSION'
///     annotationProcessor 'ie.gaus:rocksteady-bindings:VERSION'
/// }
/// }
///
/// Annotated methods can use these types for parameters and results:
///
/// - `int`, `double` and `boolean`.
/// - [String]. The value must not be null.
/// - [JsType] classes.
/// - [Object], for all JavaScript values.
///
/// A `void` method returns `undefined`. If the first parameter has the type
/// [ie.gaus.rocksteady.nativeapi.NativeContext], it gets the context of the realm. The compiler
/// gives an error for all other signatures. For these signatures, use the builders.
///
/// ## TypeScript declarations
///
/// To also generate a `.d.ts` file for each module, give the option `-Arocksteady.typescript=true`
/// to the compiler. The processor writes these files to `META-INF/rocksteady/types/` in the class
/// output. TypeScript projects can use them.
package ie.gaus.rocksteady.bindings;
