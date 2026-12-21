/// Expose Java functions, objects and classes to JavaScript.
///
/// - [NativeModule] is a set of named functions, constants, values and types, importable as a
///   module or installed as globals.
/// - [NativeType] is a JavaScript class backed by a Java type.
/// - [NativeContext] creates, inspects and calls JavaScript values from Java, and holds per-realm
///   state for callbacks.
/// - [NativeArguments] gives callbacks typed access to their arguments.
///
/// {@snippet :
/// var counter = NativeType.<AtomicInteger>builder("Counter")
///     .constructor(1, (ctx, args) -> new AtomicInteger(args.getInt(0)))
///     .method("increment", 0, (c, ctx, args) -> c.incrementAndGet())
///     .build();
/// var api = NativeModule.builder()
///     .type(counter)
///     .function("upper", 1, (ctx, args) -> args.getString(0).toUpperCase(Locale.ROOT))
///     .build();
/// var modules = ModuleResolver.builder()
///     .nativeModule("app", api)
///     .resolver(id -> """
///         import {Counter, upper} from 'app';
///         export const n = new Counter(41).increment();
///         export const s = upper('ok');
///         """)
///     .build();
/// var exports = new Realm().runModule("main", modules);
/// }
///
/// Scripts can only reach what is registered: there is no reflection and no access to other Java
/// classes. Definitions are immutable and can be shared by realms on different threads; callbacks
/// always run on the thread of the realm that calls them.
///
/// The `rocksteady-bindings` annotation processor can generate these registrations from annotated
/// classes; see `ie.gaus.rocksteady.bindings`.
package ie.gaus.rocksteady.nativeapi;
