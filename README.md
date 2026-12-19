# Rocksteady

An experimental JavaScript engine written in Java 25. All guest code runs through generated JVM bytecode. The runtime has no third-party dependencies. [PLAN.md](PLAN.md) covers the longer-term ECMAScript 2026 target.

The [Java source guide](src/main/java/rocksteady/README.md) traces a script from parsing to execution and points to the built-in implementations.

## Execution policy

All JavaScript and type-stripped TypeScript runs in strict mode, including scripts, modules, direct and indirect eval, and dynamically constructed functions. No directive or flag is required. This intentionally differs from browsers for dynamically compiled source without a strict directive. Plain function calls preserve undefined receivers, arguments never alias parameters, and eval declarations stay local to eval. Legacy syntax such as `with` is rejected.

Default and raw Test262 variants are still exercised under this policy. Their outcomes measure how those inputs behave in Rocksteady and cannot establish sloppy-mode conformance.

## Run

With JDK 25 installed, run the following from the project root. The default build includes Intl and Temporal. For smaller installations, [choose the components you need](#choose-a-distribution).

```sh
./gradlew check installDist
build/install/rocksteady/bin/rocksteady examples/counter.js
build/install/rocksteady/bin/rocksteady examples/invoice.js
build/install/rocksteady/bin/rocksteady examples/invoice.ts
echo '6 * 7;' | build/install/rocksteady/bin/rocksteady
```

The counter prints 41, 42 and 43. The CLI prints the final script value unless it is undefined.

Both invoice examples print 108. No TypeScript toolchain, Node installation or generated bindings are required. File execution is also available in Java.

```java
var realm = new rocksteady.Realm();
realm.export("print", values -> {
    System.out.println(rocksteady.Engine.display(values[0]));
    return rocksteady.Engine.UNDEFINED;
});
realm.run(java.nio.file.Path.of("examples/invoice.ts"));
realm.drainJobs();
```

### Type stripping and files

The Java parser consumes common erasable TypeScript syntax without type checking. It preserves original source offsets. Supported forms include variable, parameter and return annotations, interfaces, aliases, optional parameters, generic declarations and calls, non-null assertions, `as`, `satisfies` and explicit type-only imports. Both languages share the JVM compiler and use the same runtime checks. The type grammar is partial. Balanced type groups skip their contents, so malformed types can be accepted. Enums, parameter properties, namespaces requiring runtime code, TSX and decorators are unsupported. The CLI runs without tsconfig or Node package discovery. Java hosts can [opt in to CommonJS](#opt-in-to-commonjs).

Use `Engine.compileTypeScript(text)` for an in-memory script. Plain `Engine.compile(text)` and CLI stdin use JavaScript. File execution recognizes .ts, .cts and .mts as TypeScript. The .mts and .mjs extensions force module execution. Top-level imports or exports also select the module loader. File modules resolve explicit relative paths within the entry directory, including the extension. The existing host-provided module resolver remains available. Module runs through the file API return undefined.

### Generated class cache

File runs reuse generated class bytes under `~/.rocksteady-cache` when a private owner-only POSIX directory is available. Use `-Drocksteady.cacheDir=/private/path` to choose a trusted directory or `-Drocksteady.cacheDir=` to disable disk caching. Treat the cache as executable code. Checksums detect accidental damage only. The 1,024 slots hold baseline opcode sequences and numeric specializations keyed by their emitted operands, JDK feature version and compiler ABI. Parsing, linking and realm creation still run. Runtime values and Java callbacks are resolved afresh. Inspect `realm.diskCacheHits()` and `realm.diskCacheMisses()` for cumulative counts.

### Optional JDK startup cache

For repeated short CLI runs from a trusted checkout, run `tools/train-aot` with JDK 25, then `tools/run-aot examples/invoice.ts`. Training runs the counter example once and creates a local JAR snapshot and JVM cache in `build/aot`. Retrain after changing the engine or the JDK, moving the checkout or cleaning the build. Keep the directory private. See the [JDK 25 launcher reference](https://docs.oracle.com/en/java/javase/25/docs/specs/man/java.html) for AOT cache options.

`tools/file-benchmarks --aot` measures the trained JAR in addition to the existing classes-directory series. It excludes training and warms the generated class cache before timing six new JVMs for each input language. The JSON report includes both sets of medians.

## Choose a distribution

For the complete engine use `org.rocksteady:rocksteady:0.1.0-preview`.
This is the same standalone JAR used by the CLI, ZIP and startup cache.
Run `./gradlew jar` and then
`java -jar build/libs/rocksteady-0.1.0-preview.jar examples/invoice.ts`
to try it. It prints 108.

During local development, declare the same dependency in your Gradle
application and run `./gradlew --include-build ../rocksteady test` there.
Point the flag at this checkout. Gradle assembles the engine JAR from the
component projects without publishing it first.

**Upgrading an earlier preview** requires recompiling Java callers. Update
imports to `rocksteady`, `rocksteady.nativeapi` and `rocksteady.bindings` as
needed. Switch dependencies and module declarations to the names below,
regenerate binding adapters and update JVM options to use `-Drocksteady.*`.
The CLI is now `rocksteady`. Retrain any optional JDK startup cache.

For a smaller installation, declare the components in one row below.
Use matching versions and a single class loader. Both the Java 25 classpath
and the module path are supported. Choose either the standalone JAR or the
components. Combining them duplicates the engine packages.

| Features | Declare | Additional runtime dependencies | Installed bytes |
| --- | --- | --- | ---: |
| Standalone | `rocksteady` | None | 999,344 |
| Core | `rocksteady-core` | None | 741,023 |
| Core and Intl | `rocksteady-intl` | Core, time | 958,565 |
| Core and Temporal | `rocksteady-temporal` | Core, time | 823,309 |
| All components | `rocksteady-intl`, `rocksteady-temporal` | Core, time | 1,005,274 |

These are compressed JAR sizes from the preview build. Gradle and Maven
resolve `rocksteady-core` and the internal `rocksteady-time` once, even when
both optional libraries are present. Run `./gradlew jarSizes` to refresh
`build/jar-sizes.json` for the current sources.

### Using the Java module path

For the complete JAR, add `requires org.rocksteady;` to your application's
`module-info.java`. To use components, start with this declaration instead.

```java
module my.application {
    requires org.rocksteady.core;
}
```

Put core on the module path, then add the desired provider JARs
(`org.rocksteady.intl` and/or `org.rocksteady.temporal`) and their shared
dependency `org.rocksteady.time` at runtime. The Java launcher binds the
available providers through `ServiceLoader`. An application can also require
a specific provider explicitly to make its presence mandatory.

The exported packages are `rocksteady` for embedding and `rocksteady.nativeapi`
for host bindings. The module path enforces internal package boundaries.
The classpath keeps the same supported API by convention.

To run the modular CLI after `./gradlew jar`, use the Java launcher.

```sh
java --module-path build/libs --module org.rocksteady/rocksteady.cli.Main examples/invoice.ts
```

### Local Gradle and Maven consumers

Run `./gradlew localPreviewRepository` in this checkout. It copies the
JARs, POMs and Gradle metadata into `build/repository` for local testing.
It runs no publishing tasks and does not write to `~/.m2`. Replace the
absolute path in the examples with your checkout's location.

A Gradle application can add Intl to core with one dependency.

```groovy
repositories {
    maven { url = uri('/absolute/path/to/rocksteady/build/repository') }
}
dependencies {
    implementation 'org.rocksteady:rocksteady-intl:0.1.0-preview'
}
```

The equivalent Maven project uses the generated POM.

```xml
<repositories>
  <repository>
    <id>rocksteady-preview</id>
    <url>file:///absolute/path/to/rocksteady/build/repository</url>
  </repository>
</repositories>
<dependencies>
  <dependency>
    <groupId>org.rocksteady</groupId>
    <artifactId>rocksteady-intl</artifactId>
    <version>0.1.0-preview</version>
  </dependency>
</dependencies>
```

### Behavior with optional libraries omitted

Every installation supports strict JS, erasable TS, the Java embedding API,
host bindings, Math, JSON, Date and Unicode regular expressions. Each realm
creates its own built-ins on first access.

* Without Temporal, `Temporal` and `Date.prototype.toTemporalInstant` are absent.
  Intl still handles duration strings.
* Without Intl, `Intl` is absent. Locale methods use ordinary number and date
  representations and locale-independent case conversion. `localeCompare`
  orders strings by UTF-16 code units after NFC normalization. Arrays and
  typed arrays call each element's `toLocaleString()` without arguments.
  Temporal locale methods return the ordinary string representation. These
  fallbacks ignore locale and formatting options.
* With both libraries, Intl can format Temporal values and ranges.

## Embed

The pre-release API now uses top-level types in `rocksteady`. Recompile callers
with `Realm`, `CompiledScript`, `CompiledModule`, `JsException`, `ExecutionMode`, `HostFunction`,
`ModuleResolver` and `Undefined`. Import native bindings from `rocksteady.nativeapi`. Callbacks receive
`NativeContext` and `NativeArguments`. For the optional weak link, extend `NativeObject`.

Treat the public Java and generated binding APIs as provisional through
alpha. Pin the runtime and binding generator to the same version. When
upgrading, regenerate bindings, recompile the host and run its scripts
against the new artifacts. The public packages are `rocksteady`,
`rocksteady.nativeapi` and the optional `rocksteady.bindings`. Internal
packages and generated JVM classes are implementation details.

```java
import rocksteady.Engine;
import rocksteady.Realm;

var compiled = Engine.compile("""
    function counter(n) {
        return function () { n = n + 1; return n; };
    }
    const next = counter(40);
    record(next());
    record(next());
    next;
    """);
var realm = new Realm();
realm.export("record", args -> {
    System.out.println(Engine.display(args[0]));
    return Engine.UNDEFINED;
});
Object next = realm.run(compiled);
Object result = realm.call(next); // Double 43.0
```

Reuse compiled scripts across realms. A realm retains global bindings between runs and belongs to its creating thread. Invoke returned JS functions in the originating realm. Java callbacks receive boxed values. Numeric inputs become doubles. Java null and Engine.UNDEFINED are distinct. JsException exposes the error kind.

For a command prompt, `realm.evaluate(source, "command line")` gives each
command a fresh declaration scope. A local `const` can shadow a host export
and the next command still sees the original export. Explicit changes to
`globalThis` persist. Use `run(compiled)` for shared global declarations.

Opt in to source traces with `Engine.realm().captureStack().build()`.
`JsException.frames()` lists up to 32 synchronous calls, innermost first.
A native callback can read `context.stackTrace()` for its callers or
`context.stackTrace(error)` for an Error's creation site. These snapshots
contain names and one-based line and column numbers. They never read
guest-defined stack getters. Proper tail calls can replace frames and an
async suspension ends the synchronous stack. The CLI prints these locations
on failure. A directly executed TypeScript file keeps its own path and token
positions, including characters skipped when parsing type annotations.

`ShadowRealm.evaluate` runs strict code in a separate realm and shares the caller's execution budget. Only primitives and wrapped callables cross between realms. Use explicit `globalThis` properties to persist values between evaluations. Declarations stay local to each evaluation. `importValue` uses the host module resolver available at construction. Treat this experimental feature as a language API and keep untrusted code in a separate process.

The Test262 host runs `$262.agent` workers on virtual threads with a separate realm per worker. Broadcasts create local SharedArrayBuffer wrappers sharing the same bytes and FIFO wait queues. Worker runs have a 100 million step budget for spin loops, a 15 second cluster deadline and a limit of 32 workers. The host interrupts and joins them after each test. The ordinary embedding API exposes no worker launcher and disallows blocking `Atomics.wait`. Use `drainJobs()` on the owning thread to process `Atomics.waitAsync` notifications and timeouts. The checkpoint itself does not wait for a future deadline.

Hosts that accept synchronous or asynchronous entry points can call
`realm.await(result)`. This drains the job queue, returns ordinary results or
fulfilled values and throws `JsException` for rejections. Check
`hasThrownValue()` before reading `thrownValue()`, which can be null. The
`PendingPromise` kind means the queue emptied without settling the result.
The host may drive external events and try again. To report other unhandled
rejections once per checkpoint, build the realm with
`Engine.realm().onUnhandledRejection(reasons::add).build()`. This is opt-in.
Each realm owns its pending rejections. A second command in another realm
can finish while the first is inside a Java callback. The first script
can still catch its rejection before its own checkpoint. Use a separate
handler per realm to keep each command's diagnostics together.

For diagnostics, use `Engine.display(reason)` for a rejection or a thrown
value. An Error shows its intrinsic kind and any own string message. This
also works if a script installed throwing getters or a custom `toString`.
Use `context.string(value)` when you intend to run JavaScript coercion.
The exception's `detail()` omits the kind and `frames()` retains the call
sites when stack capture is enabled.

`FinalizationRegistry` uses JVM weak references. At the start of `drainJobs()`, the realm queues cleanup callbacks for collected targets. They run on the owning thread after pending jobs. Collection and callback timing are nondeterministic.

To support a Stop button, build with `.interruptWhen(stopRequested::get)`
using an `AtomicBoolean`. The realm polls the predicate on its own thread
at the first step, about every 8,192 steps and when entering and leaving
exported functions, native methods, constructors and accessors. Keep it
cheap and avoid calling JavaScript from it. A native callback can also
`throw context.abort("Stopped")`. Both paths bypass guest catch clauses
and promise rejection handlers, run synchronous finally blocks under the
remaining budget, and surface a `JsException` of kind `Aborted`. Replace the
realm after this exception. Polling pauses during cleanup so a `finally`
block can still call the host. Cleanup cannot suspend or suppress the abort.
A callback that catches a `JsException` from a nested call should rethrow
aborts. Returning a fallback or translating the error cannot resume the
interrupted script.

Each outer run or call defaults to one million instruction steps. Set a
positive limit with `Engine.realm().budget(steps)`. Nested callbacks share
the remaining budget. Exhaustion, excessive call depth or thread
interruption retires the realm. Use a fresh realm after cancellation.

Only run trusted scripts. The execution budget does not bound memory,
compilation or blocking Java code. For hard resource limits, run scripts in
a separate process with an external deadline and memory limit.

### Report locations in original sources

Opt in when a build tool produces JavaScript with a trailing
`//# sourceMappingURL=...` comment. Keep a `SourceMaps` instance with
the scripts it describes. New registrations for an ID replace the previous
reference. The map resolver has its own access policy. For example, this host
permits local `.map` files under `root` and inline JSON maps.

```java
var maps = new SourceMaps(ModuleResolver.builder()
    .directory(root)
    .allow((request, id) -> id.endsWith(".map")
        || request.specifier().startsWith("data:"))
    .build());
var scripts = ModuleResolver.builder()
    .directory(root)
    .allow((request, id) -> id.endsWith(".js"))
    .sourceMaps(maps)
    .build();
var realm = Engine.realm().modules(scripts).captureStack().commonJS().build();
try {
    var entry = realm.loadCommonJS("bundle.js");
    realm.await(realm.entryPoint(entry, "main").call());
} catch (JsException error) {
    System.err.println(error.getMessage());
    for (var frame : maps.original(error.frames())) {
        System.err.println("    at " + frame);
    }
}
```

The module resolver records references when it reads the generated text,
after checking access. For code supplied directly, call
`maps.register(id, source)` with the same text and ID you pass to
`realm.evaluate`. Keep the original frames for debugging. Only
`maps.original(frames)` reads and decodes maps. A diagnostic checks
`SOURCE_MAP` access again each time. External names are relative to the
generated file with directory and classpath resolvers. Inline maps use
the generated ID as the access target. The map's source names are labels.
Rocksteady never loads those files or runs guest code to map a location.

The reader supports flat version 3 mappings with a base64 JSON data URL
or an external file. It uses the nearest preceding segment on the same
generated line and preserves the function name. An explicit unmapped
segment, missing or denied file, invalid map or unsupported index map
leaves the generated position in place. Built-in readers limit map input
to 16 MiB. A third-party resolver should bound reads before returning text.
See the [source map checks](tools/source-maps/README.md) for real bundler
examples and the limits of mapping optimised code.

### Numeric Java bindings

For repeated numeric work you can export a Java `DoubleUnaryOperator` and bind a JavaScript function as a `DoubleUnaryOperator` or `DoubleBinaryOperator`.

```java
var realm = new Realm();
realm.exportDouble("price", id -> id == 0 ? 25 : 40);
var script = Engine.compile(java.nio.file.Files.readString(java.nio.file.Path.of("examples/order.js")));
var order = realm.bindBinary(realm.run(script));
double total = order.applyAsDouble(1, 3); // 108.0
```

Bindings retain their realm and its execution limits. The typed export converts its first argument to a number. The typed Java caller converts the JS result to a number. Ineligible functions use the general JVM implementation. Host access remains explicit through exports, namespaces and module resolvers. There is no automatic class lookup or Rhino API adapter.

### Execution

`Engine.compile` parses source and builds register instructions. At execution time the baseline compiler emits hidden JVM classes in chunks of up to 128 operations. They call shared runtime methods and resume through a jump table after control transfers. A bounded cache shares generated code by opcode sequence. Property reads use `invokedynamic` with a guarded slot cache for small object literals. Missing keys, accessors and inherited properties use the general lookup rules.

Compiled scripts keep their linked baseline methods and successful numeric templates for reuse across calls and realms. A bounded cache also shares up to 256 numeric methods between different functions with equivalent instructions, embedded constants and calling conventions. Each closure resolves its own host and JS bindings. The shared methods retain no callbacks or realm objects.

The default `ExecutionMode.TIERED` mode attempts specialization on call 64 or earlier for JS calls with inferred numeric arguments. The compiler tracks numeric literals, locals and arithmetic expressions. A specialized caller can directly invoke one numeric leaf function with up to two primitive arguments. A binding identity guard handles reassignment. Typed bindings request it immediately. Use `new Realm(1_000_000, ExecutionMode.BASELINE)` to keep general JVM code or `EAGER` to attempt specialization on the first call. `realm.compiledCalls()` counts specialized invocations only. `realm.propertyCacheHits()` counts matching property cache guards.

Specialization supports numeric locals, arithmetic, comparisons, branches, loops, some nonescaping literals and a single unary callback from an immutable global binding. Dynamic callback results can stay boxed until a numeric operation consumes them. Argument guards run before guest effects. The compiler declines functions with unsupported control flow, unresolved initialization, more than 256 input registers or more than 512 instructions. The general path handles other inputs and functions.

### Explicit native bindings

```java
import rocksteady.Realm;
import rocksteady.nativeapi.NativeModule;
import rocksteady.nativeapi.NativeType;

var count = NativeType.<java.util.concurrent.atomic.AtomicInteger>builder("Count")
    .constructor(1, (ctx, args) -> new java.util.concurrent.atomic.AtomicInteger(args.getInt(0)))
    .property("value", (counter, ctx, args) -> counter.get())
    .method("increment", 0, (counter, ctx, args) -> counter.incrementAndGet())
    .build();
var api = NativeModule.builder()
    .type(count)
    .constant("version", 1)
    .function("uppercase", 1, (ctx, args) -> args.getString(0).toUpperCase(java.util.Locale.ROOT))
    .build();
var realm = new Realm().nativeModule("counter", api);
var exports = realm.runModule("main", id -> """
    import {Count, uppercase} from 'counter';
    const count = new Count(41);
    export const answer = count.increment();
    export const label = uppercase('items');
    """);
```

Register the exact ID returned by the host resolver. Native IDs take precedence over script source for ordinary imports. Use `realm.nativeGlobal("host", api)` for an explicit global namespace. A type with no registered constructor is available for wrapping existing objects. Return `ctx.wrap(type, value)` from a callback and use `args.get(index, type)` to recover the Java object after checking its realm and registration.

Use `realm.nativeGlobals(api)` to expose individual exports directly as
read-only globals. An existing own global or binding prevents the entire
installation. Register the same module for imports to share its values.
`NativeModule.Builder.value` computes a value once per realm on first use.

Build a large native library once and bind its Java state per realm. The
same definition can serve multiple threads, each using its own realm.

```java
var state = new NativeContext.Key<java.util.concurrent.atomic.AtomicInteger>();
var library = NativeModule.builder()
    .function("next", (ctx, args) -> ctx.get(state).incrementAndGet())
    .build();
var realm = new Realm();
realm.nativeContext().bind(state, new java.util.concurrent.atomic.AtomicInteger());
realm.nativeGlobals(library);
```

Keys use object identity and bind once in each realm. The context keeps
the bound value alive for the realm's lifetime. Use this for the host
session or services. Use `wrap` for individual objects handed to JavaScript.

### Optional native signatures

When a Java callback has a predictable result, add a signature after its
`function` registration. The result type comes first, followed by the exact
argument types. This example uses the `count` registration above.

```java
import static rocksteady.nativeapi.NativeSignature.Primitive.*;
import rocksteady.nativeapi.NativeSignature;

var queries = NativeModule.builder()
    .function("read", 1, (ctx, args) -> args.get(0, count).get())
    .specialize("read", new NativeSignature(NUMBER, count))
    .function("ready", 0, (ctx, args) -> true)
    .specialize("ready", new NativeSignature(BOOLEAN))
    .build();
```

Arguments match by arity and primitive kind (`NUMBER`, `BOOLEAN`, `STRING`)
or by the exact `NativeType` in the calling realm. Matching performs no
coercion. The original function handles other inputs and keeps its JS
`length`. A host that can skip expensive overload resolution may supply an
equivalent callback as a third argument to `specialize`. It must preserve
the original conversions, errors and effects for every matching input.

For expressions such as `read(counter) * 3 + 1` and `ready() ? x + 1 : x - 1`,
tiered and eager execution can use JVM primitives after the last call in
a function. The callback still returns a normal host value. The engine
checks that value and the other inputs before using specialized code. A
mismatch continues with the actual result. A thrown exception propagates
normally. Neither path calls the host again.

`realm.specializedNativeCalls()` counts signature matches in all modes,
including calls that throw. `realm.compiledCalls()` counts specialized JS
executions, including these expressions. Baseline mode only uses the native
dispatch optimization. See [the benchmark protocol](LIBRARY_BENCHMARKS.md#native-signatures).

### Running independent requests

[ScriptHost.java](examples/ScriptHost.java) runs the same CommonJS file for
two shopping carts. Both invocations share a `ModuleCache`, a native module
and a host type. Each invocation creates a realm and binds its own cart.
The guest calls a Java function, which calls a guest callback for each item.
The entry point returns a promise. The example prints `42` and `7` because
the second invocation starts with a fresh module.

From a preview distribution, run the example with Java 25.

```sh
java --class-path 'lib/*' examples/ScriptHost.java
```

Release references to a finished realm, its guest handles and its callbacks
together. Retaining a guest function can also keep its globals and host
session alive. To run requests concurrently, create each realm on the
thread that will execute it. Callbacks shared by multiple realms should use
immutable definitions or synchronize access to any shared mutable state.

### Reentering JavaScript

A native callback can call `ctx.call(function, args...)` on the realm thread.
This works with callable proxies, built-ins and Java callbacks explicitly
exported in that realm. For example, a reusable definition can accept a
guest function without retaining a particular realm.

```java
var library = NativeModule.builder()
    .function("visit", 2, (ctx, args) -> ctx.call(args.get(0), args.get(1)))
    .build();
```

The guest can immediately call back into the same Java code. Keep per-call
state on the stack and expect nested calls to share the outer step budget.
A guest exception can propagate back to its caller. A returned promise stays
a guest value until the host reaches a job checkpoint. For a synchronous
host entry point that also accepts async results, call `realm.await(result)`
once the outermost guest call returns.

### Working with guest values

The callback context is available to Java hosts as `realm.nativeContext()`.
Use it on the realm's owning thread. For example, a host can pass a record
containing a native object and read back a JavaScript array.

```java
var ctx = realm.nativeContext();
var counter = ctx.wrap(count, new java.util.concurrent.atomic.AtomicInteger(7));
var input = ctx.object(java.util.Map.of("item", counter));
var read = realm.run(Engine.compile("row => [row.item, row.item.value]"));
var result = ctx.elements(realm.call(read, input));
assert ctx.unwrap(count, result.get(0)).get() == 7;
assert result.get(1).equals(7.0);
```

`ctx.array(list)` and `ctx.object(map)` copy the container into the guest.
`ctx.elements(array)` and `ctx.properties(object)` take shallow snapshots
back into Java. Nested objects retain their identity, including references
back to the original container. Property snapshots include enumerable own
string keys. Reads can invoke getters and proxy traps under the realm budget.
`ctx.get(object, name)` follows prototypes and returns `Engine.UNDEFINED` for a
missing property. Use `ctx.isInstance(type, value)` before unwrapping an
unknown value. `ctx.constructor(type)` gives the realm's constructor object.

For nested Java data, use `ctx.copyToGuest(value)`. It copies lists and
string-keyed maps into arrays and objects, preserving shared children and
cycles within one copy. Guest handles from this realm, including wrapped
payloads, keep their identity. Wrap application objects explicitly before
including them. Other Java objects and non-string map keys are rejected.

```java
var order = ctx.copyToGuest(Map.of("lines", List.of(Map.of("item", counter, "quantity", 3))));
```

When several registrations share a Java payload type, collect the accepted
registrations with `Set.of(...)` or `Set.copyOf(definitions)`. A single
`ctx.unwrapOrNull(accepted, value)` recovers the payload or returns `null`
if the registration or realm differs. Wrapping a null payload is disallowed.

Omit the argument count in `method(name, callback)` or
`staticFunction(name, callback)` for a function that accepts any number
of arguments. For example, one `toJSON` method can support direct calls
and the key supplied by `JSON.stringify`. Use an explicit count for
fixed overloads. A name cannot mix the two forms.

Use `NativeType.Builder.staticProperty` for a read-only getter on a constructor.
The getter receives the context and registration, so it can return an instance
of its own type. The optional `sealed()` setting prevents adding properties to
instances while preserving registered setters.

**Instance lifetime.** A live JS wrapper keeps its Java payload alive. Within one realm and type registration, constructors and `ctx.wrap` reuse the same live wrapper for the same Java object, even across modules and globals. Separate registrations and realms have separate wrappers.

The identity cache holds weak references. Keeping only the Java payload allows the wrapper to be collected. For example, if JS sets `counter.label = "cart"` and drops its last reference, a later export of that Java counter can have the same count but no `label`. Keep the wrapper itself reachable if JS-added properties must survive, or store persistent state on the Java object. A JS `WeakRef` follows the usual job rules. Call `realm.drainJobs()` at job boundaries to finish the checkpoint. Ordinary native instances require no explicit release.

**Frequent construction.** If you control the Java class, it can extend [`NativeObject`](src/main/java/rocksteady/nativeapi/NativeObject.java). This adds one field for a weak link to the first wrapper, avoiding the identity hash and table lookup when constructing new instances. Additional realms and registrations can use the ordinary identity index. The constructor, methods, `ctx.wrap` and lifetime rules stay the same. Classes with another superclass and Java records can use the regular API unchanged. Compare [LinkedDate](src/test/java/embedding/LinkedDate.java) and [MyNativeDate](src/test/java/embedding/MyNativeDate.java).


Typed readers reject incompatible values, including fractional or out-of-range integers. Use `throw ctx.typeError(message)` for a public diagnostic. Other Java exceptions become a generic guest error. Exported values are read-only, and a property is writable only when its setter is registered. Callbacks determine which operations are available. No Java reflection bridge is installed.

### Generated Java bindings

The optional `rocksteady-bindings` compiler plugin generates the same
`NativeModule` and `NativeType` calls as the explicit API. Add these two
Gradle dependencies alongside any of the five runtime installations.

```groovy
dependencies {
    compileOnly 'org.rocksteady:rocksteady-bindings:0.1.0-preview'
    annotationProcessor 'org.rocksteady:rocksteady-bindings:0.1.0-preview'
}
```

Named modules add `requires static org.rocksteady.bindings;`. With javac,
put the tool JAR on the compilation path and on `--processor-path` or
`--processor-module-path`. It has no runtime role. The annotations have
source retention and generated adapters call Java directly.

```java
import rocksteady.bindings.*;

@JsModule("catalog")
public final class Catalog {
    @JsFunction
    public double lookup(String sku) {
        return sku.equals("tea") ? 7 : 3;
    }
}
```

Register the generated module with an existing realm or resolver.

```java
var catalog = new Catalog();
var realm = new Realm().nativeModule(CatalogBindings.ID, CatalogBindings.create(catalog));
var exports = realm.runModule("main", id ->
    "import {lookup} from 'catalog'; export const total = lookup('tea') * 6;");
```

* Use `@JsFunction` on public instance methods and `@JsStaticFunction` on
  static methods. Modules with only static exports use `create()`. Set a
  visible name with `@JsFunction("lookup")`. Overloads need different JS
  argument counts. Export names use ASCII identifiers.
* Directly nested `@JsType` classes are exported automatically. Include
  other types with `@JsModule(value="catalog", types=Line.class)` in the same
  compilation. Each generated type adapter has one `TYPE` registration.
  Nested class names use underscores, as in `Catalog_ItemBindings.TYPE`.
  A type allows guest construction only with an explicit `@JsConstructor`.
  A `@JsProperty` getter is read-only unless paired with a matching
  one-argument void setter under the same name.
* Parameters and results support `int`, `double`, `boolean`, non-null
  `String`, exported native types and raw guest values as `Object`.
  A leading `NativeContext` parameter is supplied by the engine.
  A void method returns JS `undefined`. Unsupported signatures and duplicate
  names fail compilation. For other conversions use the explicit builders.

See the [catalog fixture](src/test/java/embedding/Catalog.java) for the
complete example. `./gradlew verifyBindings` checks compiler diagnostics,
classpath and module-path consumers, and execution without the processor.

#### TypeScript declarations

To generate ambient module declarations, pass `-Arocksteady.typescript=true`
to javac or add this line to your Gradle build.

```groovy
tasks.named('compileJava') { options.compilerArgs += ['-Arocksteady.typescript=true'] }
```

Include the generated `META-INF/rocksteady/types/<qualified binding name>.d.ts`
from the compiler's class output in your TypeScript project. For example,
the [catalog declarations](src/test/bindings/catalog.d.ts) describe imports
from `"catalog"`. Use a unique, non-relative module ID. An alias registered
later by a host needs its own declaration. JS integers and doubles both
appear as `number`, with integer range checks at runtime. Raw values use
`unknown`. Types without a guest constructor get a private constructor.
If `tsc` is available, `verifyBindings` also type-checks a consumer with
both valid calls and expected errors.

Run `./gradlew benchmarkBindings` for the [binding comparison](LIBRARY_BENCHMARKS.md#java-binding-styles).
It compares generated adapters with handwritten registrations and a host
that registers callbacks from its own metadata. Each tracked commit includes
fresh startup, registration, load, first invocation, warmed lookup and native
construction timings and allocations.

## Application compatibility

Run `./gradlew compatibility` for five [offline npm package fixtures and two TypeScript workflows](src/test/compat/README.md). These checks also run with `check` on each tracked commit. The CommonJS cases use `requireMain`.

## Preview scope

The compiler emits register instructions as an intermediate representation for var, let, const, function declarations, anonymous functions, calls, assignment, lexical blocks, if/else, while, return, throw, try/catch/finally, basic arithmetic, comparisons and strict equality. Functions capture mutable environments. Object literals support data properties, shorthand methods, accessors, dot and bracket access, assignment, method receivers and literal __proto__ inheritance. Sparse array literals support indexed writes and length changes. Symbol keys preserve identity. String primitives support indexing and padStart/padEnd.

The preview supports optional chaining, nullish coalescing, logical assignment, abstract equality, exponentiation and BigInt arithmetic. Java BigInteger values cross the host boundary as BigInt. The engine limits BigInt results to roughly one million bits.

The preview also handles destructuring, templates, async generators, derived classes, resource disposal, static and dynamic imports, and top-level await in modules. Library support includes iterator helpers, proxies, JSON, regular expressions, dates, buffers and typed arrays.

Temporal supports ISO calendar operations and a subset of non-ISO calendars including Gregorian, Hebrew, Coptic, Persian, Japanese and Islamic variants. The Umm al-Qura implementation uses JDK dates for years 1300–1600 and tabular arithmetic outside that range. The Persian calendar uses an arithmetic cycle. Chinese and Dangi month tables come from ICU4C 79.1 and cover lunar years 1600–2399. The generator uses Hong Kong Observatory tables to correct the [1987 leap month](https://www.hko.gov.hk/en/gts/time/calendar/pdf/files/1987e.pdf) and New Year dates for [2027](https://www.hko.gov.hk/en/gts/time/calendar/pdf/files/2027e.pdf) and [2030](https://www.hko.gov.hk/en/gts/time/calendar/pdf/files/2030e.pdf). Other years repeat this 800-year block as an approximation. The Java runtime reads the generated data without requiring ICU. Temporal and Intl preserve named zone identifiers and compare their primary names using IANA tzdb 2026b metadata. Transition rules come from the installed JDK. Regenerate the table with `python3 tools/time-zones.py <tzdata-directory> > src/time/resources/rocksteady/internal/time/zones.txt` using `tzdata.zi` and `zone.tab` from the same release. Intl uses JDK locale data with partial formatting and locale negotiation. Some formats use English rules, and results can vary with the JDK and system locale. Regular expressions use a subset of Java Pattern with JavaScript-specific handling and Unicode 17 character properties and simple case folding generated by `tools/unicode-properties` from UCD.zip. The `v` flag supports nested set operations and string alternatives. Regenerate the Unicode 17 emoji tables with `tools/unicode-sequences <emoji-data-directory> > src/main/resources/rocksteady/sequences17.tsv` using the [Unicode sequence files](https://www.unicode.org/Public/17.0.0/emoji/). Shared memory operations run on a single owner thread. See [COVERAGE.md](COVERAGE.md) for missing semantics. Unsupported programs may fail or produce incorrect results.

Intl uses JDK collation with partial tailoring for European Latin ordering and individual emoji. Emoji sequences may sort differently from ICU. Regenerate those tables, plural rules, locale aliases and localized calendar names using ICU4C 79.1 on macOS with Homebrew.

```sh
dir=$(brew --prefix icu4c@79)
for table in eor emoji-order plural plural-ranges locale-aliases calendar-names
do
  clang++ -std=c++20 -I"$dir/include" -L"$dir/lib" "tools/$table.cpp" -licui18n -licuuc -o "/tmp/$table" &&
    "/tmp/$table" > "src/intl/resources/rocksteady/internal/locale/$table.txt"
done
```

Run [examples/Embed.java](examples/Embed.java) with the distribution JAR on the classpath to exercise host-supplied modules. Static imports, re-exports and dynamic imports accept `with { type: "json" }` or `with { type: "text" }` using the host resolver. Each type has its own default export and identity within the graph. By default each runModule call links a new graph and returns a snapshot of the entry exports. Imports within that graph read live bindings. Module identifiers default to exact host map keys. Call realm.drainJobs() after evaluation to process queued promise reactions. The CLI does this automatically.

### Reuse compiled modules

Compile an entry once with `Engine.compileModule` or `Engine.compileTypeScriptModule`.
The host supplies its ID and the resolver for its dependencies on each run.

```java
var entry = Engine.compileModule("""
    import {tax} from 'rates';
    export function total(price) { return price + tax; }
    """);
var realm = new Realm();
var exports = realm.runModule("order.mjs", entry, id ->
    id.equals("rates") ? "export const tax = 3;" : null);
Object total = realm.call(exports.get("total"), 39); // 42.0
```

Compiled entries can be shared between threads with separate realms. Each
realm also caches up to 128 successful source compilations with a combined
limit of 1,048,576 UTF-16 code units. The cache key includes the exact text
and the JS or TS parse mode. A new graph still resolves and reads its sources,
so edits and permission changes take effect. `realm.moduleCodeHits()` counts
automatic hits. New graphs have independent evaluation, bindings, tagged
template objects and `import.meta`. For repeated calls to one instance, retain
the exported function and invoke it in its original realm.

For a host that creates a fresh realm for each invocation, pass the same
`ModuleCache` to each builder. The cache is thread-safe. It stores compiled
ES modules and CommonJS wrappers keyed by source text, language and module
format. It never stores resolved dependencies, globals or host bindings.

```java
var cache = new ModuleCache(32, 2 * 1024 * 1024);
var files = Map.of("entry.js", "let n = 0; exports.next = () => ++n;");
for (int run = 0; run < 2; run++) {
    var realm = Engine.realm().modules(files::get).commonJS().moduleCache(cache).build();
    var entry = realm.requireMain("entry.js");
    System.out.println(realm.callExport(entry, "next")); // 1.0 both times
}
cache.clear();
```

The two limits bound the entry count and total source length in UTF-16
code units. Compiled instructions and generated JVM classes take additional
memory. Oversized sources still run without entering the cache. Clearing
the cache drops its references to compiled code. Existing modules keep their
own code until their realm and handles are released. To share an evaluated
module within a realm, use `reuseModules()`.

The module benchmarks compare compiling and loading the order module, loading it
from cached code, and reusing an evaluated instance. Each measurement includes
one pricing call. A separate series measures calling an existing export.

### Module requests and access policy

`ModuleResolver.builder()` composes resolvers in registration order. A custom
resolver receives the canonical importer ID, specifier, request kind and
immutable import attributes. Return `null` for an unhandled request. Returning
a resolution commits to that provider. Missing source, a provider exception
or a denied request stops the load.

```java
var sources = Map.of("main", "export {price} from 'prices';",
                     "prices", "export const price = 42;");
var modules = ModuleResolver.builder()
    .custom(request -> sources.containsKey(request.specifier())
        ? ModuleResolver.Resolution.from(request.specifier(), sources::get)
        : null)
    .allow((request, id) -> sources.containsKey(id))
    .build();
var result = new Realm().runModule("main", modules);
```

Every policy must accept the original request and resolved ID. The check
precedes reading the source, instantiating native exports and returning a
cached module. Use `Resolution.from` to defer source or byte reads until
after authorization. `Resolution.source` accepts text already held in memory.
Compiled entries use the ID supplied by Java. Their dependencies still go
through resolution. Static imports, re-exports, deferred, source and dynamic
imports and `ShadowRealm.importValue` all use this policy. Host failures
surface as `ResolutionError` for a synchronous load or a rejected promise for
a dynamic import.

### Configure module roots

```java
var modules = ModuleResolver.builder()
    .alias("@rates", "./rates.ts")
    .nativeModule("catalog", ctx -> NativeModule.builder()
        .function("lookup", 1, (c, a) -> a.getString(0).length())
        .build())
    .directory(Path.of("scripts"))
    .classpath("/shared")
    .allow((request, id) -> !id.endsWith("private.ts"))
    .build();
var realm = Engine.realm().modules(modules).build();
var exports = realm.run("main.ts");
```

`run(String)` loads a module by specifier. Aliases are exact redirects relative
to the configured roots. Custom resolvers see the redirected specifier, and
the policy sees the original specifier and final ID. For permissions, check
the **canonical ID** as well as any request-specific restrictions. File IDs
are real paths. A classpath resource has an ID such as
`classpath:/shared/rates.ts`. Use `classpath(loader, root)` to supply a class
loader. Include extensions. Relative imports resolve against the importing
module. Directory traversal and symlinks outside the root are rejected.
Keep roots and class loaders under host control. These checks do not provide
process isolation or protect against concurrent filesystem changes.

Files use UTF-8 for source, JSON and text. For raw bytes use
`with {type: "bytes"}`. A registered native factory runs once per realm on
first authorized use. A failed factory is retried on the next load. Reusing
the resolver shares its configuration across realms. Native state can be
created inside the factory for each realm. An exact `realm.nativeModule`
registration also works with a configured resolver.

An explicit resolver or `run(Path)` retains its own lookup rules. The
realm's configured access policy still applies. The file API checks the
real path of the entry before opening it, including when the file turns
out to be a script. Each dependency must stay inside the entry directory.
A compiled script run with that configuration uses `<script>` as its ID
unless Java supplies one.

### Reuse module instances

Use `Engine.realm().modules(modules).reuseModules().build()` for stateful
applications. By default each load creates a fresh graph. With reuse enabled,
loads using the configured resolver share one graph in that realm. Aliases
to the same canonical ID and module type share evaluation and live bindings.
JSON, text, byte and source imports have separate identities. Each Java
result is a new snapshot of export values at the time of the call.

Each request still goes through the resolver and access policy. Reusing an
entry also rechecks the policy on its linked imports. The graph keeps
successfully linked modules, including evaluation failures, until
`realm.clearModules()`. Resolution, syntax and linking errors can be retried
immediately. A load with a different resolver or an explicitly compiled
entry has its own graph.

Clear the graph after changing sources or to discard persistent state. This
keeps the bounded compilation cache and realm-native registrations. Existing
functions and pending imports retain their original graph. To revoke existing
handles or reset globals and native state, discard the realm.

### Opt in to CommonJS

```java
var files = Map.of("price.cjs", """
    const tax = require('tax.cjs');
    exports.total = price => price + tax;
    """, "tax.cjs", "module.exports = 3;");
var realm = Engine.realm().modules(files::get).commonJS().build();
Object prices = realm.requireMain("price.cjs");
Object total = realm.callExport(prices, "total", 39); // 42.0
```

The JVM compiler runs a strict function with local `exports`, `require`,
`module`, `__filename` and `__dirname`. It binds `this` to the original
`exports`. Each local `require.main` refers to the entry module that first
loaded that wrapper, including for dependencies required later from an
exported function. Its `id` is the entry's canonical resolver ID. A cyclic
require sees the current `module.exports`. A wrapper
that throws is evicted. The cache lasts until `clearModules()` or realm
disposal, independently of the ES module reuse setting. Each require,
including a cache hit, consults the resolver and access policy.

Supply exact specifiers. CommonJS has no package discovery, extension probing,
Node globals or implicit host access. Use `.ts` or `.cts` for erasable
TypeScript. A required `.json` file returns its parsed value. A required
`.mjs` or `.mts` file returns an ES module namespace. The synchronous loader
rejects graphs containing top-level await before guest evaluation. Use
`import()` for those graphs. Native definitions use the same realm-local
namespace across `require` and `import`.

For diagnostics, `realm.loadCommonJS("price.cjs")` returns a `CommonJSModule`
with `id()`, `exports()` and `declaredNames()`. For example, a host can warn
when a file declares a function without exporting it. Only names are exposed.
Block-local bindings, nested functions and wrapper parameters are excluded.
Use `realm.nativeContext().has(exports, "name")` on an object to distinguish
a missing export from one explicitly set to `undefined`.

For a program with an entry point, resolve it once in the loading realm.

```java
var module = realm.loadCommonJS("order.cjs");
var main = realm.entryPoint(module, "main");
if (main.isCallable()) {
    Object result = realm.await(main.call(39));
}
```

`entryPoint` selects a `default` property marked by `__esModule === true`,
then the named member, then a directly exported function. An explicit
non-callable member takes precedence over the direct function. Use
`isPresent()` to distinguish an absent entry from an explicit `undefined`.
Property lookup follows prototypes and can run getters or proxy traps.
The handle captures the selected value and receiver. Named and marked
default methods see `module.exports` as `this`. A directly exported function
receives `undefined`. Calling a non-callable entry throws `TypeError`.
Guest exceptions propagate to Java. Resolve again to observe a replacement.

`callExport` accepts the object returned by `requireMain` or a Java snapshot
from an ES module. For CommonJS own methods the receiver is the exports
object. The name `"default"` selects a transpiled default export or a
directly exported function. For a function value, `realm.call(fn, 39)`
also works. Guest failures reach Java as `JsException`. The benchmarks measure
repeated `requireMain` plus a pricing call and calls to the retained function
separately.

## Local preview and release gate

**Maven publication requires the user's prior explicit approval.** This
includes Maven Central, remote staging, uploads and automated publishing.
A roadmap item, a green check or a release request without that explicit
approval authorizes local verification only.

This checkout has no project-wide license file. The Unicode notice
in the standalone, core, time and Intl JARs covers data used by the engine.
The [third-party script fixtures](src/test/compat/README.md) and their
licenses stay in the test tree. Review the project license and notices
before distributing a release.

After measuring HEAD, run `tools/qualify --preview` to build two local ZIPs
from that commit in `build/qualification`. The first contains the standalone
CLI, examples, coverage checklist, measurements and Test262 evidence. The
second contains a Maven repository with the five runtime JARs, the optional
bindings processor, POMs and Gradle module metadata. Unzip it and use its `repository` directory in the
[consumer examples](#local-gradle-and-maven-consumers). Both include a
qualification report. No artifacts are uploaded.

The preview checks the installed CLI, ZIP, standalone JAR and JDK startup
cache with both JS and TS, then runs Java and stdin examples. It also runs
`tools/verify-distributions` to inspect JARs, reject broken installations
and build five isolated consumer projects with Gradle module metadata,
Maven POMs and a composite build. To check the local artifacts, run
`./gradlew localPreviewRepository jarSizes && tools/verify-distributions`.

Use `tools/qualify --preview --verify-modes` with the pinned Test262 checkout
for seven full runs. It compares four complete runtimes with the tracked
evidence, checks each [reduced installation](#reduced-installations) and
keeps their compressed results in `build/qualification/<commit>-installations`.
Both preview ZIPs include the comparison table in `QUALIFICATION.md`.
Run `tools/qualify` without options to audit the upstream release gate. It
writes a report and exits unsuccessfully while variants or review items remain unresolved.
A successful preview does not imply a passing release gate.

## Verification

`./gradlew check` runs the engine checks including isolation, recursive calls, lexical errors, host reentry, cancellation and the order evaluator. It includes `verifyInstallations`, which checks each row of the [distribution table](#choose-a-distribution) on the classpath and from a named consumer on the module path. The named consumer also verifies that JPMS blocks access to internal runtime classes. These checks cover host bindings, JSON imports, TypeScript, shadow and worker realms, and the behavior of omitted libraries.

The optional [cross-engine checks](COVERAGE.md#cross-engine-checks) compare
strict scripts and modules with local V8 and SpiderMonkey installations.

To run seven upstream block-local let and const initialization cases, fetch the pinned Test262 checkout once.

```sh
git init test262
git -C test262 fetch --depth 1 https://github.com/tc39/test262.git "$(cat test262.rev)"
git -C test262 checkout --detach FETCH_HEAD
./gradlew conformance
```

The smoke tests run upstream assert.js and sta.js. They also verify that failed assertions and wrong exception constructors fail the run.

## Benchmark modes

`./gradlew benchmarks` measures pricing, loops and object access. Each round checks the aggregate of 50,000 invocations. The benchmarks compare the dynamic API (Rocksteady), typed bindings (Typed), general JVM code (Baseline), Rhino and handwritten Java. Pricing uses the same Java price function. Typed pricing uses `exportDouble` and `bindBinary`. The dynamic and baseline cases use `export` and `call`.

`./gradlew verifyNativeLifetime` runs two million temporary date constructions per binding in one 32 MiB JVM heap. It runs as part of `check`. Run `./gradlew benchmarkNativeDate` for the [public NativeType comparison](LIBRARY_BENCHMARKS.md#public-native-date) alone. The tracked benchmarks include it on every commit. The Date workloads compare construction, repeated methods and allocations for plain Java classes, `NativeObject` and core `Date`.

The `3x5-jvm` protocol adds the extra modes. Warm timings exclude compilation. The Git note also records one parse, run and typed bind sample per workload per fork under `bind_ns` in an already running JVM. Tiny workloads with alternating inputs are sensitive to inlining and constant folding. The [embedding checks](COVERAGE.md#embedding-checks) measure retained memory and application workloads separately.

Run `./gradlew classes && tools/file-benchmarks` to measure the two invoice files. Each commit measures six fresh Java processes per language and cache state, including process startup, file I/O, parsing, compilation, execution, output validation and exit. The report gives medians in milliseconds. The cache can cost more than regeneration on small scripts. The benchmark uses the Java executable on PATH and the compiled class directory.

## Commit hooks

After checking out Test262 as above, enable both hooks with
`git config --local core.hooksPath .githooks`. Requires Python 3, Git, tar and JDK 25.

Before each commit, Spotless checks the staged versions of changed Java files.
The hook leaves the index and working tree untouched and skips commits without
Java changes. Run `./gradlew preCommit` to check all Java sources or
`./gradlew spotlessApply` to format the working tree. Review the diff and
stage the intended edits again before committing.

### Commit measurements

Each commit runs checks, the full suite inventory and all benchmarks on a clean archive of HEAD. Run `tools/track` to retry or replace the current measurement.
On macOS, the tracker records the power source and mode reported by `pmset`
before and after the run when available. Check the `power` field in the metrics
note to compare timings under the same power conditions.
Read summaries with `git log --show-notes=metrics` and inspect per-variant results with
`gzip -dc "$(git rev-parse --git-dir)/metrics/$(git rev-parse HEAD)/suite.tsv.gz"`.
Notes and compressed files stay local. A failed post-commit run warns without undoing the commit.

ES2027 is a moving draft. We pin the complete Test262 tree including staging, Annex B and Intl, excluding fixture files. Those groups are reported separately. This is a progress indicator only. The upstream runner evaluates unmodified assert.js, sta.js and requested includes in fresh realms, except for raw cases. The upstream report uses the original harness and fixtures. The strict compatibility run is described below. A harness-pass records successful execution. Strict semantics, module support and host hooks remain incomplete. Async tests require one success signal through doneprintHandle.js. Earlier proxy runs used a Java assertion substitute. Deltas reset when the runner changes. From the error-attribution checkpoint onward, negative passes require the specified phase, error type and an identified cause. Recognized lexical and early errors, module linkage errors (missing or ambiguous exports and verified dependency syntax errors), uninitialized binding accesses and thrown guest error objects qualify. Runtime evidence also includes early errors during eval, restricted global declarations and unresolvable assignment targets captured before the right-hand side runs. For tests whose expected result depends on an absent binding, the runner checks the reviewed upstream source digest, exact identifier, final expression offset and runtime read diagnostic. Generic parser expectations, unsupported syntax and other missing globals remain unverified. The pinned switch scope test for `let` has a placeholder body, so the engine checks exercise the actual declaration separately. The full run writes `build/suite.tsv.negative.tsv` for separate review. Earlier pass totals excluded all matching negatives. Check individual cases before attributing changes to correctness. The original 1x4 timing series discarded the first round. The 3x5 series uses three sequential JVM forks with five warmup rounds and five measured rounds per workload in each fork. Run `./gradlew benchmarks` to repeat it. Notes include raw times and thread allocation bytes. Compare results only within a protocol.

The dynamic call API has fixed-arity paths for one or two inputs. Eligible numeric functions use primitive calls. A frequently called synchronous JS function with small, register-only locals can keep one cleared activation between calls. Reentrant calls get independent storage. The indexed access benchmarks compare a call without a read, individual indexed reads and a loop doing 64 array reads in JS. Each measurement includes one Java-to-JS call. The object workload measures literal creation, update and read.

Run `tools/history` for a chronological comparison. Each timing pair shows
Rocksteady/Rhino median nanoseconds per invocation. The loop adds the integers
0 through 9. The object workload creates a data property, updates it and reads
it back. Dashes indicate workloads introduced after a commit. The pricing
workload is present across the entire history. Compare counts only
within a single Test262 pin and review changes to the runner itself.

The Test262 runner allows 20 million steps per evaluation. The SpiderMonkey extension tests get a 32 MiB ArrayBuffer limit for their large DataView checks. Normal realms retain the 16 MiB limit. Exhaustive Unicode property scans using `regExpUtils.js`, URI decoding, built-in TypedArray tests and SpiderMonkey Array and Date stress tests get 100 million. SpiderMonkey TypedArray stress tests get 250 million for large sorts and conversion sweeps. The Test262 host also exposes `$262.gc()` to request garbage collection. The default budget for embedded code remains one million steps.

## Strict compatibility

The primary target is 100% **strict compatibility** for Test262 language scripts in strict mode and modules. The language score covers `language/`. The overall score also includes built-ins, staging and Intl. The archived metrics retain raw upstream scores for each commit.

- The upstream run uses untouched tests, fixtures and harness files. Its complete inventory in `build/suite.tsv` drives the release gate, including default and raw modes. Git metrics retain `strict_language` and `strict_overall` for the upstream subsets.
- The compatibility run reuses unaffected results. It reruns strict scripts and modules with [reviewed dependencies](strict-profile/fixtures.tsv) or a failed result involving a dynamic function, ShadowRealm evaluation or indirect eval. Both runs read the original upstream files. Only successful reruns that failed upstream count as **additional passes**.
- Fresh compatibility realms support a subset of non-strict semantics in dynamic functions, ShadowRealm code, indirect eval and direct eval from the pinned SpiderMonkey strictness helper. This includes simple parameter names, receiver conversion, selected binding syntax, object scopes for with statements and access to the immediate non-strict caller in the same call stack. An explicit strict directive restores strict checks. Non-strict eval can retain function and var declarations in the caller or global scope when no lexical declarations are present. ShadowRealm declaration persistence is limited to function-only and var-only bindings. Normal realms and the upstream run keep strict behavior.
- [Explicit exclusions](strict-profile/exclusions.tsv) remove individual variants from the compatibility denominator regardless of their outcome. Limits, unsupported features and unverified negatives remain unresolved. Metrics record these scores under `compatibility.language` and `compatibility.overall`.

Run `./gradlew suite` to generate both reports. Each row in `build/suite.tsv.profile.tsv` gives the path, mode, original status, rerun status or exclusion, and dependency paths or reason. The commit archive and preview include this evidence in `strict-profile.tsv.gz`. See [strict-only compatibility](COVERAGE.md#strict-only-compatibility) for review instructions.

Run `tools/history --jars` for compressed bytes per artifact and installation.
Each installation counts shared dependencies once. A dash indicates a missing
measurement. Run `tools/backfill-jars` to rebuild missing historical JAR sizes.
Rebuilds use the current packaging and Rhino dependency with each historical
source tree. Their sizes stay in the local metrics cache, separate from the
original Git notes.

For a differential check, run
`./gradlew verifyGeneric verifyEager verifyComponents` with the pinned Test262
checkout. The default tiered standalone run is compared byte for byte with
generic execution, eager specialization and the complete component classpath.
Checks include every variant status, strict compatibility decision and
verified negative. Use `-Drocksteady.generic=true` on the Java command line
to disable numeric specialization.

### Reduced installations

Run `./gradlew verifyReduced` to compare core, core with Intl and core with
Temporal against the tiered standalone engine. It writes `build/reduced.md`.
All four runs use the same tests and compatibility rules. Tests for absent
libraries stay in the totals. A difference is allowed only for a test under
`intl402/` without Intl or a test whose metadata lists `Temporal` without
Temporal. For example, a missing Date bridge is expected in core.
An incorrect `String.prototype.localeCompare` result fails the check.

Inspect `build/core.tsv`, `build/intl.tsv` or `build/temporal.tsv` for
individual results. Each has `.profile.tsv` and `.negative.tsv` evidence
and an `.optional.tsv` list of tests that depend on a missing library.
Run `tools/verify-reduced` to repeat just the comparison of these files.
Commit measurements keep the complete runtime as their baseline.

### Standard library performance checks

Run `tools/compare-library Math HEAD^ HEAD --forks 7` from the checkout root with JDK 25 and Python 3.12+. Run `tools/compare-library --help` for the available family probes. Omit the second revision to compare against local sources. The tool alternates independent JVMs and reports median time and thread allocation for realm creation, a new realm plus namespace access, and repeated guest calls. First access uses a warmed JVM. For tracked commits the tool also reads cold file startup, compressed JAR size, benchmark and compatibility results from local tracking records.

To compare packaged builds with a longer warm-up, run
`tools/compare-library Intl BEFORE.jar AFTER.jar --warmup 32 --forks 15`.
Use `--instances` with Date, collections, disposable stacks, Temporal or Intl
to measure construction with and without a first property write. See the
[paired measurements](LIBRARY_BENCHMARKS.md) for timings and allocations.
