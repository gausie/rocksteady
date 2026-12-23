/// Gives JavaScript access to Java functions, objects and classes.
///
/// - [NativeModule] is a set of named functions, constants, values and types. Scripts can import it
///   as a module, or the host can install it as globals.
/// - [NativeType] is a JavaScript class that a Java type supplies.
/// - [NativeContext] lets Java make, examine and call JavaScript values. It also keeps the state of
///   each realm for callbacks.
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
/// Scripts can get access only to the items that you register. Scripts cannot use reflection, and
/// they cannot get access to other Java classes. Definitions are immutable, and realms on different
/// threads can share them. Callbacks always run on the thread of the realm that calls them.
///
/// The `rocksteady-bindings` annotation processor can generate these registrations from annotated
/// classes. See `ie.gaus.rocksteady.bindings`.
package ie.gaus.rocksteady.nativeapi;
