/// Compiles and runs JavaScript and TypeScript from Java.
///
/// Compile the source with [Engine]. Then run it in a [Realm]:
///
/// {@snippet :
/// var realm = new Realm();
/// realm.function("double", (context, args) -> args.getDouble(0) * 2);
/// Object result = realm.run(Engine.compile("double(21)")); // 42.0
/// }
///
/// - [Engine] compiles scripts and modules. It does not need a realm.
/// - [Realm] runs scripts and modules. It holds globals, loaded modules and the promise job queue.
/// - [ModuleResolver] sets where modules come from and which modules can load.
/// - [JsException] reports compilation errors and runtime errors.
///
/// To make Java classes and objects available to scripts, refer to [ie.gaus.rocksteady.nativeapi].
///
/// ## Values
///
/// The table shows how JavaScript values come to Java. When Java gives values to JavaScript, the
/// realm accepts the same representations.
///
/// | JavaScript | Java |
/// | --- | --- |
/// | `undefined` | [Engine#UNDEFINED] |
/// | `null` | `null` |
/// | boolean | [Boolean] |
/// | number | [Double]. The realm converts each other [Number] that Java gives. |
/// | bigint | [java.math.BigInteger] |
/// | string | [String] |
/// | symbol, object, array, function | an opaque handle |
///
/// Handles belong to the realm that created them. Give them back only to that realm, for example to
/// [Realm#call(Object, Object...)]. To examine them, use
/// [ie.gaus.rocksteady.nativeapi.NativeContext]. You cannot give other Java objects to a realm:
///
/// - A realm method throws [IllegalArgumentException].
/// - If a callback returns such an object, the call fails with a JavaScript error.
///
/// To make these objects available to scripts, use a [ie.gaus.rocksteady.nativeapi.NativeType].
package ie.gaus.rocksteady;
