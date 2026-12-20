/// Compile and run JavaScript and TypeScript from Java.
///
/// Compile source with [Engine], then run it in a [Realm]:
///
/// {@snippet :
/// var realm = new Realm();
/// realm.export("double", args -> (Double) args[0] * 2);
/// Object result = realm.run(Engine.compile("double(21)")); // 42.0
/// }
///
/// - [Engine] compiles scripts and modules, independently of any realm.
/// - [Realm] runs them, and holds globals, loaded modules and the promise job queue.
/// - [ModuleResolver] decides where modules come from and which may load.
/// - [JsException] reports compilation and runtime errors.
///
/// To expose Java classes and objects to scripts, see [ie.gaus.rocksteady.nativeapi].
///
/// ## Values
///
/// JavaScript values reach Java as follows. The same representations are accepted when passing
/// values in.
///
/// | JavaScript | Java |
/// | --- | --- |
/// | `undefined` | [Undefined#INSTANCE], also [Engine#UNDEFINED] |
/// | `null` | `null` |
/// | boolean | [Boolean] |
/// | number | [Double]; any other [Number] passed in is converted |
/// | bigint | [java.math.BigInteger] |
/// | string | [String] |
/// | symbol, object, array, function | an opaque handle |
///
/// Handles belong to the realm that created them. Pass them back to that realm, for example to
/// [Realm#call(Object, Object...)], or inspect them with
/// [ie.gaus.rocksteady.nativeapi.NativeContext]. Other Java objects cannot be passed: a realm
/// method throws [IllegalArgumentException], and a callback returning one fails the call with a
/// JavaScript error. Expose them through a [ie.gaus.rocksteady.nativeapi.NativeType] instead.
package ie.gaus.rocksteady;
