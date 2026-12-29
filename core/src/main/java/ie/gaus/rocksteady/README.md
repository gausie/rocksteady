# A guide to the Rocksteady source code

For the CLI, start with [Main](cli/Main.java). For compilation, start with [Engine](Engine.java).
A [Realm](Realm.java) sends its work to [RuntimeRealm](internal/runtime/RuntimeRealm.java).
RuntimeRealm owns the globals, the intrinsic objects, the jobs and the execution limits. Three
helper classes contain the entry points that the host uses less frequently:

- [ScriptRunner](internal/runtime/ScriptRunner.java) runs scripts, modules and files.
- [HostBridge](internal/runtime/HostBridge.java) installs Java functions and native modules.
- [JobQueue](internal/runtime/JobQueue.java) runs checkpoints.

One [CompiledScript](CompiledScript.java) can run in more than one realm.

## How a script runs

1. [Lexer](internal/compiler/Lexer.java) reads tokens and records source offsets.
   [ScriptCompiler](internal/compiler/ScriptCompiler.java) parses expressions and statements
   directly into [register instructions](internal/ir/Instructions.java). The `internal/ir`
   package holds the instructions and the data that they carry. The compiler makes them, and the
   bytecode tiers and the runtime read them.
   [TypeScriptSyntax](internal/compiler/TypeScriptSyntax.java) reads and discards erasable types.
   [ModuleSyntax](internal/compiler/ModuleSyntax.java),
   [ClassSyntax](internal/compiler/ClassSyntax.java),
   [PatternSyntax](internal/compiler/PatternSyntax.java) and
   [ResourceSyntax](internal/compiler/ResourceSyntax.java) parse imports and exports, classes,
   destructuring patterns and `using` declarations in the same pass.
   [InstructionBuilder](internal/compiler/InstructionBuilder.java) collects the instructions of the
   current function. [LocalLowering](internal/compiler/LocalLowering.java) replaces applicable
   bindings with frame registers.
2. [BaselineCompiler](internal/bytecode/BaselineCompiler.java) generates hidden JVM classes that
   call operations on the realm. [Frame](internal/runtime/Frame.java) records the registers, the
   program counter and the exception handlers that are necessary to continue execution.
3. When a function runs frequently, [OptimizingCompiler](internal/bytecode/OptimizingCompiler.java)
   compiles it again. It specializes the function for the types that it received, with guards
   that send execution back to baseline code. Calls between these functions are usual JVM calls
   without frames, through a [FramelessSite](internal/bytecode/FramelessSite.java).
   [TierPolicy](internal/bytecode/TierPolicy.java) sets when to compile and the maximum size of
   code and caches. [Limits](internal/runtime/Limits.java) contains the safety limits.
   [CachePolicy](internal/objects/CachePolicy.java) contains the limits for shape caches and name
   caches.

To follow the `.price` in `order.price`, start with `Op.PROPERTY` in the compiler. The baseline
compiler can link the read to `ReadSite.read` in [PropertySites](internal/objects/PropertySites.java).
If a read needs the full JavaScript property semantics, it uses `ObjectOps.opPROPERTY` instead.

## What belongs to a realm

Many realms can share a compiled program. But the bindings, callback targets, jobs and interrupt
state of the program belong to one execution environment. When you add features to
[RuntimeRealm](internal/runtime/RuntimeRealm.java), keep these boundaries.

### Execution and callback entry

Only the outermost `begin` fills the budget again. Reentrant calls share the budget. At the
`COARSE` level, a step is a call or a loop iteration, and built-ins charge for their work. At the
`EXACT` level, each instruction is a step. Use `callStep`, `jumpStep` and `instructionStep`, so
that each level charges the same in each mode. If the host sets an interrupt predicate, or at
the `COARSE` level, `refill` gives a maximum of 8,192 steps between polls. A `COARSE` realm with
no budget and no predicate counts no steps, and each step polls. `beforeCallback` and
`afterCallback` also poll before and after user callbacks. They keep a stop
from nested evaluation, also when Java catches the exception.

Synchronous cleanup can use the remaining budget. `propagateAbort` retires the realm at the outer
boundary. Keep the nesting counter, the budget and the pending abort together. To test changes,
use [AbortChecks](../../../../../../../src/test/java/ie/gaus/rocksteady/AbortChecks.java).

### Jobs

Only a host outside evaluation can start a `checkpoint` in
[JobQueue](internal/runtime/JobQueue.java). The checkpoint does these steps:

1. It queues finalizers.
2. It runs the jobs in sequence until no jobs remain, and it polls waiters.
3. It releases kept targets.
4. It trims wrapper caches.
5. It reports the current list of rejections.

The checkpoint detaches the list of rejections before it reports it. Thus, a callback can make a
new rejection for the next checkpoint. Promise operations can change independently in
[PromiseBuiltins](internal/builtins/PromiseBuiltins.java). Do not change this sequence or the
queue of each realm. [JobChecks](../../../../../../../src/test/java/ie/gaus/rocksteady/JobChecks.java) tests them.

### Globals and native definitions

Many realms can share intrinsic implementations and module definitions. `defer` installs lazy
bindings for each realm. Prototypes, constructors, native context data and wrapper identity must
belong to the realm in which the host installed the definition. If you move setup code, use
[NativeChecks](../../../../../../../src/test/java/ie/gaus/rocksteady/NativeChecks.java) to test it.

### Compiled code

All realms that run the same body share the classes from
[OptimizingCompiler](internal/bytecode/OptimizingCompiler.java). Name caches stay on the closure.
Call sites check the realm of the callee on each call. A call without a frame stops before it has
an effect. Then the caller can make the call in the usual way. After a callee has run, use its
actual result one time only, because a second run of the function causes its effects again.

## Source locations and types

`ScriptCompiler.statement` owns control flow and declarations. `expression` and `primary` read the
same token stream. They return registers while they emit instructions. Lookahead can resolve an
arrow function or an ambiguous TS production before the parser commits to it. `declare` records
hoisted functions that have no `FUNCTION` instruction. Declarations and emitted instructions must
both handle possible captures of a loop binding.

`finish` runs [LocalLowering](internal/compiler/LocalLowering.java) after the full function is
available. LocalLowering can replace applicable lexical bindings with registers. It keeps the
instruction positions for jumps, budgets and diagnostics. Direct eval and captures that code can
observe need environments.

Keep optional TS hints next to the declaration that they describe in the compiled program. Keep
host signatures on their definitions. These hints and signatures do not change how the parser
resolves a name. They also do not change how JavaScript converts an unexpected value.

Keep offsets in UTF-16 units of the original source. When the parser skips a TS annotation, the
tokens after it keep their offsets. If the token that causes an operation comes before the
operands, use `emitAt`. [GuestStack](internal/runtime/GuestStack.java) reads the last instruction
that executed, and it corrects for the CommonJS wrapper. Only immutable [JsFrame](JsFrame.java)
locations leave a snapshot. A call without a frame records only its callee. Its position
comes from the line number table of its generated method on the JVM stack (see
[FramelessLines](internal/bytecode/FramelessLines.java)). The tests set
`rocksteady.checkStacks`, which compares these positions with the guest stack.

The mapping of these locations to a different source belongs in diagnostic formatting. Keep it out
of parsing, instruction dispatch and the mutable realm. Refer to
[GuestStackChecks](../../../../../../../src/test/java/ie/gaus/rocksteady/GuestStackChecks.java).

## Changes to generated calls

[BytecodeLinkage](internal/bytecode/BytecodeLinkage.java) defines the JVM targets that the emitters
share. To describe a runtime type, use a class literal. `operation` gives the target of each
opcode. This is a static `opNAME(RuntimeRealm, Frame)` method of
[ObjectOps](internal/runtime/ObjectOps.java), [IterationOps](internal/runtime/IterationOps.java),
[ControlOps](internal/runtime/ControlOps.java) or [ValueOps](internal/runtime/ValueOps.java). For
names, it is a method of [Scopes](internal/runtime/Scopes.java). Add calls from the
optimizing tier as `Optimized` targets, so that the
[linkage checks](../../../../../../../src/test/java/ie/gaus/rocksteady/internal/bytecode/BytecodeLinkageChecks.java)
resolve them during `./gradlew check`. The installation checks make sure that provider discovery
operates on the classpath and on the module path.

If existing cached code refers to a class, method or calling convention that has changed,
increase the ABI prefix in [DiskCodeCache](internal/bytecode/DiskCodeCache.java). If a threshold
in [TierPolicy](internal/bytecode/TierPolicy.java) changes the generated classes, add it to
`CODE_KEY`. `CODE_KEY` is part of the optimized cache key.

## Where to start for a task

| Task | Start here |
| --- | --- |
| Export a Java function, module or class | [Realm](Realm.java), [NativeModule](nativeapi/NativeModule.java), [NativeType](nativeapi/NativeType.java) |
| Trace callback conversion and wrapper lifetime | [NativeArguments](nativeapi/NativeArguments.java), [NativeContext](nativeapi/NativeContext.java), [WrapperCache](nativeapi/WrapperCache.java) |
| Resolve imports and link modules | [ModuleResolver](ModuleResolver.java), [ModuleLoader](internal/modules/ModuleLoader.java), [ModuleGraph](internal/modules/ModuleGraph.java), [ModuleInstance](internal/modules/ModuleInstance.java), [ModuleNamespace](internal/modules/ModuleNamespace.java) |
| Report positions in the original source | [SourceMaps](SourceMaps.java), [SourceMap](internal/diagnostics/SourceMap.java), [GuestStack](internal/runtime/GuestStack.java) |
| Trace variable access or closures | [Environment](internal/runtime/Environment.java), [BindingCell](internal/runtime/BindingCell.java), [Functions](internal/runtime/Functions.java) |
| Follow property lookup and definition | [JsObject](internal/objects/JsObject.java), [PropertyDescriptors](internal/objects/PropertyDescriptors.java), [ObjectBuiltins](internal/builtins/ObjectBuiltins.java) |
| Change arrays, promises or generators | [ArrayBuiltins](internal/builtins/ArrayBuiltins.java), [PromiseBuiltins](internal/builtins/PromiseBuiltins.java), [GeneratorBuiltins](internal/builtins/GeneratorBuiltins.java) |
| Register a lazy global | `RuntimeRealm.defer`, [Intrinsics](internal/builtins/Intrinsics.java), [JsMath](internal/builtins/JsMath.java), [JSON](internal/builtins/JSON.java) |
| Change conversions, numbers, strings or URIs | [Values](internal/runtime/Values.java), [BigInt](internal/builtins/BigInt.java), [NumberFormatting](internal/builtins/NumberFormatting.java), [JsString](internal/builtins/JsString.java), [UriCodec](internal/builtins/UriCodec.java) |
| Parse or match a regular expression | [RegExpSyntax](internal/regexp/RegExpSyntax.java), [RegExpCompiler](internal/regexp/RegExpCompiler.java), [RegExp](internal/regexp/RegExp.java), [RegExpBacktracker](internal/regexp/RegExpBacktracker.java), [CharClass](internal/regexp/CharClass.java), [RegExpState](internal/regexp/RegExpState.java) |
| Handle Unicode properties and sets | [UnicodeProperties](internal/unicode/UnicodeProperties.java), [UnicodeSets](internal/regexp/UnicodeSets.java) |
| Work with collections and iteration | [KeyedCollection](internal/builtins/KeyedCollection.java), [IteratorHelper](internal/builtins/IteratorHelper.java), [IteratorBuiltins](internal/builtins/IteratorBuiltins.java), [ArrayFromAsync](internal/builtins/ArrayFromAsync.java) |
| Access binary data and shared memory | [BinaryData](internal/binary/BinaryData.java), [ArrayBuffer](internal/binary/ArrayBuffer.java), [TypedArray](internal/binary/TypedArray.java), [DataView](internal/binary/DataView.java), [Atomics](internal/binary/Atomics.java) |
| Handle Proxy and Reflect | [JsProxy](internal/builtins/JsProxy.java), [Reflect](internal/builtins/Reflect.java) |
| Dispose of resources or run finalizers | [DisposableStack](internal/builtins/DisposableStack.java), [FinalizationRegistry](internal/builtins/FinalizationRegistry.java) |
| Work with dates, time and formatting | [JsDate](internal/builtins/JsDate.java), [Temporal](../../../../../../../temporal/src/main/java/ie/gaus/rocksteady/internal/temporal/Temporal.java), [Intl](../../../../../../../intl/src/main/java/ie/gaus/rocksteady/internal/intl/Intl.java) |
| Change optional library discovery | [OptionalLibraries](internal/runtime/OptionalLibraries.java), [Gradle build](../../../../../../../build.gradle) |

## Package boundaries

The standalone module `ie.gaus.rocksteady` exports the embedding API and the native API. The
component module `ie.gaus.rocksteady.core` exports the same API. It also gives the two optional
providers access to specific internal packages through [qualified exports](../../../module-info.java).
The [standalone descriptor](../../../../../../../src/main/java/module-info.java) combines the service
declarations of the providers. For classpath applications, make sure that `META-INF/services` in
each provider agrees with these declarations.

The bytecode emitters define hidden classes in `ie.gaus.rocksteady.internal.bytecode`. These
classes call public operations in the same module. They do not use reflective access or JVM
command-line overrides. To check all five distributions and their encapsulation, run
`./gradlew verifyInstallations`.

The [core sources](.) and [Unicode tables](../../../../resources/ie/gaus/rocksteady/) compile
independently of the three component directories. These helpers and their data belong to the
optional libraries:

* [CalendarSystem](../../../../../../../time/src/main/java/ie/gaus/rocksteady/internal/time/CalendarSystem.java),
  [LunisolarCalendar](../../../../../../../time/src/main/java/ie/gaus/rocksteady/internal/time/LunisolarCalendar.java),
  [TimeZoneId](../../../../../../../time/src/main/java/ie/gaus/rocksteady/internal/time/TimeZoneId.java) and
  [DurationMath](../../../../../../../time/src/main/java/ie/gaus/rocksteady/internal/time/DurationMath.java)
  support Temporal and Intl. [TemporalFields](../../../../../../../time/src/main/java/ie/gaus/rocksteady/internal/time/TemporalFields.java)
  permits them to exchange temporal fields without calls to JS getters.
  [Calendar and zone data](../../../../../../../time/src/main/resources/ie/gaus/rocksteady/internal/time/) are in the same component.
* [LocaleData](../../../../../../../intl/src/main/java/ie/gaus/rocksteady/internal/locale/LocaleData.java)
  and [PluralRules](../../../../../../../intl/src/main/java/ie/gaus/rocksteady/internal/locale/PluralRules.java) supply
  locale preferences and plural rules. [Locale data](../../../../../../../intl/src/main/resources/ie/gaus/rocksteady/internal/locale/)
  belongs to Intl.

To prevent JPMS split packages, use a different resource package in each component. The
[installation checks](../../../../../../../src/test/java/ie/gaus/rocksteady/InstallationChecks.java) test each set
of JARs in a separate JVM. [Suite](../../../../../../../src/test/java/ie/gaus/rocksteady/Suite.java) runs Test262.

For regression tests, refer to [Checks](../../../../../../../src/test/java/ie/gaus/rocksteady/Checks.java),
[LibraryChecks](../../../../../../../src/test/java/ie/gaus/rocksteady/LibraryChecks.java)
and [NativeChecks](../../../../../../../src/test/java/ie/gaus/rocksteady/NativeChecks.java).
[MyNativeDate](../../../../../../../src/test/java/embedding/MyNativeDate.java) shows a plain Java class.
[LinkedDate](../../../../../../../src/test/java/embedding/LinkedDate.java) extends
[NativeObject](nativeapi/NativeObject.java) to add the optional weak link. The
[native lifetime test](../../../../../../../src/test/java/embedding/NativeLifetime.java) runs the two classes.
