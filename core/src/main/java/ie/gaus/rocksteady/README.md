# Finding your way around Rocksteady

Start with [Main](cli/Main.java) for the CLI or [Engine](Engine.java) for compilation.
A [Realm](Realm.java) delegates to [RuntimeRealm](internal/runtime/RuntimeRealm.java), which owns
globals, intrinsic objects, jobs and execution limits. The host's cold entry points live in three
collaborators: [ScriptRunner](internal/runtime/ScriptRunner.java) runs scripts, modules and files,
[HostBridge](internal/runtime/HostBridge.java) installs Java functions and native modules, and
[JobQueue](internal/runtime/JobQueue.java) runs checkpoints.
A [CompiledScript](CompiledScript.java) can run in more than one realm.

## How does a script run?

1. [Lexer](internal/compiler/Lexer.java) tracks tokens and source offsets. [ScriptCompiler](internal/compiler/ScriptCompiler.java)
   parses expressions and statements directly into [register instructions](internal/compiler/Instructions.java).
   [TypeScriptSyntax](internal/compiler/TypeScriptSyntax.java) consumes erasable types.
   [InstructionBuilder](internal/compiler/InstructionBuilder.java) collects the current function's instructions.
   [LocalLowering](internal/compiler/LocalLowering.java) replaces eligible bindings with frame registers.
2. [BaselineCompiler](internal/bytecode/BaselineCompiler.java) emits hidden JVM classes that invoke
   operations on the realm. [Frame](internal/runtime/Frame.java) records the registers, program counter
   and exception handlers needed to resume execution.
3. Hot functions go to [OptimizingCompiler](internal/bytecode/OptimizingCompiler.java), which
   specializes them on the types they have seen, with guards that hand over to baseline. Calls
   between them are plain JVM calls without frames, through a [FramelessSite](internal/bytecode/FramelessSite.java).
   When to compile, and how large code and caches may grow, is in [TierPolicy](internal/bytecode/TierPolicy.java).
   Safety limits are in [Limits](internal/runtime/Limits.java), and shape and name cache limits in
   [CachePolicy](internal/objects/CachePolicy.java).

To trace the `.price` in `order.price`, start with `Op.PROPERTY` in the compiler.
The baseline compiler can link the read to `ReadSite.read` in [PropertyCache](internal/objects/PropertyCache.java).
It falls back to `RuntimeRealm.opPROPERTY` when a read needs full JavaScript property semantics.

## What belongs to a realm?

A compiled program can be shared. Its bindings, callback targets, jobs and
interrupt state belong to one execution environment. Keep these boundaries
when adding features to [RuntimeRealm](internal/runtime/RuntimeRealm.java).

- **Execution and callback entry.** Only the outermost `begin` replenishes
  the budget. Reentrant calls share it. With a host interrupt predicate,
  `refill` grants at most 8,192 steps between polls. `beforeCallback` and
  `afterCallback` also poll around user callbacks. They preserve a stop
  from nested evaluation even if Java catches the exception. Synchronous
  cleanup may spend the remaining budget. `propagateAbort` retires the
  realm at the outer boundary. Keep the nesting counter, budget and pending
  abort together. Test changes with [AbortChecks](../../../../../../../src/test/java/ie/gaus/rocksteady/AbortChecks.java).
- **Jobs.** Only a host outside evaluation can start a `checkpoint` in
  [JobQueue](internal/runtime/JobQueue.java).
  It queues finalizers, drains jobs in order, polls waiters, releases kept
  targets and trims wrapper caches. It detaches the current rejection list
  before reporting it. A callback can create a new rejection for the next
  checkpoint. Promise operations can evolve separately in
  [PromiseBuiltins](internal/builtins/PromiseBuiltins.java). Preserve this
  ordering and the realm's queue in [JobChecks](../../../../../../../src/test/java/ie/gaus/rocksteady/JobChecks.java).
- **Globals and native definitions.** Intrinsic implementations and module
  definitions can be shared. `defer` installs lazy bindings per realm.
  Prototypes, constructors, native context data and wrapper identity must
  follow the realm where the definition was installed. Use
  [NativeChecks](../../../../../../../src/test/java/ie/gaus/rocksteady/NativeChecks.java) when moving setup.
- **Compiled code.** Classes from [OptimizingCompiler](internal/bytecode/OptimizingCompiler.java)
  are shared by every realm that runs the same body. Name caches stay on
  the closure, and call sites check the callee's realm on every call. A call
  without a frame declines before it has any effect, so the caller can make
  it the ordinary way. After a callee has run, consume its actual result
  once. Replaying the function would repeat effects.

## Where do source locations and types belong?

`ScriptCompiler.statement` owns control flow and declarations.
`expression` and `primary` read the same token stream, returning registers
as they emit instructions. Lookahead can resolve an arrow or an ambiguous
TS production before committing to it. `declare` records hoisted functions
that have no `FUNCTION` instruction. Both declaration and instruction
emission must account for possible captures of a loop binding.

`finish` runs [LocalLowering](internal/compiler/LocalLowering.java) after
the complete function is available. It can replace eligible lexical
bindings with registers, preserving instruction positions for jumps, budgets
and diagnostics. Direct eval or observable captures need environments.
Keep optional TS hints beside the declaration they describe in the compiled
program, and host signatures on their definitions. Neither changes how the
parser resolves a name or how JavaScript converts an unexpected value.

Keep offsets in UTF-16 units in the original source. Skipping a TS annotation
doesn't move subsequent tokens. Use `emitAt` when the token responsible
for an operation precedes its operands. [GuestStack](internal/runtime/GuestStack.java)
reads the last executed instruction and accounts for the CommonJS wrapper.
Only immutable [JsFrame](JsFrame.java) locations escape a snapshot.
Mapping those locations to another source belongs in diagnostic formatting,
outside parsing, instruction dispatch and the mutable realm. See
[GuestStackChecks](../../../../../../../src/test/java/ie/gaus/rocksteady/GuestStackChecks.java).

## Changing generated calls

[BytecodeLinkage](internal/bytecode/BytecodeLinkage.java) defines the JVM targets shared by the emitters.
Use a class literal to describe a runtime type. The default opcode target is
`RuntimeRealm.opNAME(Frame)`. List any exceptions in `operation`. Add calls from the
optimizing tier as `Optimized` targets so the [linkage checks](../../../../../../../src/test/java/ie/gaus/rocksteady/internal/bytecode/BytecodeLinkageChecks.java)
resolve them during `./gradlew check`. The installation checks verify provider discovery
on both the classpath and module path.

Bump the ABI prefix in [DiskCodeCache](internal/bytecode/DiskCodeCache.java)
when existing cached code would reference a different class, method or calling
convention. A threshold in [TierPolicy](internal/bytecode/TierPolicy.java) that
changes generated classes belongs in its `CODE_KEY`, which is part of the
optimized cache key.

## Where should I look?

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
| Parse or match a regular expression | [RegExpSyntax](internal/regexp/RegExpSyntax.java), [RegExpCompiler](internal/regexp/RegExpCompiler.java), [RegExp](internal/regexp/RegExp.java), [RegExpBacktracker](internal/regexp/RegExpBacktracker.java) |
| Handle Unicode properties and sets | [UnicodeProperties](internal/unicode/UnicodeProperties.java), [UnicodeSets](internal/regexp/UnicodeSets.java) |
| Work with collections and iteration | [KeyedCollection](internal/builtins/KeyedCollection.java), [IteratorHelper](internal/builtins/IteratorHelper.java), [IteratorBuiltins](internal/builtins/IteratorBuiltins.java), [ArrayFromAsync](internal/builtins/ArrayFromAsync.java) |
| Access binary data and shared memory | [BinaryData](internal/binary/BinaryData.java), [ArrayBuffer](internal/binary/ArrayBuffer.java), [TypedArray](internal/binary/TypedArray.java), [DataView](internal/binary/DataView.java), [Atomics](internal/binary/Atomics.java) |
| Handle Proxy and Reflect | [JsProxy](internal/builtins/JsProxy.java), [Reflect](internal/builtins/Reflect.java) |
| Dispose of resources or run finalizers | [DisposableStack](internal/builtins/DisposableStack.java), [FinalizationRegistry](internal/builtins/FinalizationRegistry.java) |
| Work with dates, time and formatting | [JsDate](internal/builtins/JsDate.java), [Temporal](../../../../../../../temporal/src/main/java/ie/gaus/rocksteady/internal/temporal/Temporal.java), [Intl](../../../../../../../intl/src/main/java/ie/gaus/rocksteady/internal/intl/Intl.java) |
| Change optional library discovery | [OptionalLibraries](internal/runtime/OptionalLibraries.java), [Gradle build](../../../../../../../build.gradle) |

## Package boundaries

The standalone module `ie.gaus.rocksteady` exports the embedding and native APIs.
The component module `ie.gaus.rocksteady.core` exports the same API and grants
the two optional providers access to specific internal packages through
[qualified exports](../../../module-info.java). The [standalone descriptor](../../../../../../../src/main/java/module-info.java)
combines their service declarations. Keep `META-INF/services` in each provider
in sync for classpath applications.

The bytecode emitters define hidden classes in `ie.gaus.rocksteady.internal.bytecode`.
They invoke public operations inside the same module without reflective
access or JVM command-line overrides. Run `./gradlew verifyInstallations`
to check all five distributions and their encapsulation.

The [core sources](.) and [Unicode tables](../../../../resources/ie/gaus/rocksteady/)
compile independently of all three component directories. The following
helpers and their data belong to the optional libraries.

* [CalendarSystem](../../../../../../../time/src/main/java/ie/gaus/rocksteady/internal/time/CalendarSystem.java),
  [LunisolarCalendar](../../../../../../../time/src/main/java/ie/gaus/rocksteady/internal/time/LunisolarCalendar.java),
  [TimeZoneId](../../../../../../../time/src/main/java/ie/gaus/rocksteady/internal/time/TimeZoneId.java) and
  [DurationMath](../../../../../../../time/src/main/java/ie/gaus/rocksteady/internal/time/DurationMath.java)
  support Temporal and Intl. [TemporalFields](../../../../../../../time/src/main/java/ie/gaus/rocksteady/internal/time/TemporalFields.java)
  lets them exchange temporal fields without calling JS getters.
  [Calendar and zone data](../../../../../../../time/src/main/resources/ie/gaus/rocksteady/internal/time/) live in the same component.
* [LocaleData](../../../../../../../intl/src/main/java/ie/gaus/rocksteady/internal/locale/LocaleData.java)
  and [PluralRules](../../../../../../../intl/src/main/java/ie/gaus/rocksteady/internal/locale/PluralRules.java) provide
  locale preferences and plural rules. [Locale data](../../../../../../../intl/src/main/resources/ie/gaus/rocksteady/internal/locale/)
  belongs to Intl.

Keep resource packages distinct across components to avoid JPMS split packages.
The [installation checks](../../../../../../../src/test/java/ie/gaus/rocksteady/InstallationChecks.java)
exercise each set of JARs in a separate JVM.
For regression tests, see [Checks](../../../../../../../src/test/java/ie/gaus/rocksteady/Checks.java),
[LibraryChecks](../../../../../../../src/test/java/ie/gaus/rocksteady/LibraryChecks.java)
and [NativeChecks](../../../../../../../src/test/java/ie/gaus/rocksteady/NativeChecks.java).
[MyNativeDate](../../../../../../../src/test/java/embedding/MyNativeDate.java) shows a plain
Java class. [LinkedDate](../../../../../../../src/test/java/embedding/LinkedDate.java) adds
the optional weak link by extending [NativeObject](nativeapi/NativeObject.java). Both run in the
[native lifetime test](../../../../../../../src/test/java/embedding/NativeLifetime.java).
[Suite](../../../../../../../src/test/java/ie/gaus/rocksteady/Suite.java) runs Test262.
