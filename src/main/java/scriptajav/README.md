# Finding your way around Scriptajav

Start with [Main](cli/Main.java) for the CLI or [Engine](Engine.java) for compilation.
A [Realm](Realm.java) delegates to [RuntimeRealm](internal/runtime/RuntimeRealm.java), which owns
globals, intrinsic objects, jobs and execution limits.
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
3. For eligible numeric functions, `RuntimeRealm.promote` asks [NumericCompiler](internal/bytecode/NumericCompiler.java)
   for specialized bytecode with guards on inputs and callees.

To trace the `.price` in `order.price`, start with `Op.PROPERTY` in the compiler.
The baseline compiler can link the read to `ReadSite.read` in [PropertyCache](internal/objects/PropertyCache.java).
It falls back to `RuntimeRealm.opPROPERTY` when a read needs full JavaScript property semantics.

## Changing generated calls

[BytecodeLinkage](internal/bytecode/BytecodeLinkage.java) defines the JVM targets shared by the emitters.
Use a class literal to describe a runtime type. The default opcode target is
`RuntimeRealm.opNAME(Frame)`. List any exceptions in `operation`. Add numeric calls as
`Numeric` targets so the [linkage checks](../../../test/java/scriptajav/internal/bytecode/BytecodeLinkageChecks.java)
resolve them during `./gradlew check`. The installation checks verify provider discovery
on both the classpath and module path.

Bump the ABI prefix in [DiskCodeCache](internal/bytecode/DiskCodeCache.java)
when existing cached code would reference a different class, method or calling
convention. The generated class labels Body and Leaf are also used by
[the compilation benchmark](../../../../tools/compilation/run) to count class unloading.

## Where should I look?

| Task | Start here |
| --- | --- |
| Export a Java function, module or class | [HostFunction](HostFunction.java), [NativeModule](nativeapi/NativeModule.java), [NativeType](nativeapi/NativeType.java) |
| Trace callback conversion and wrapper lifetime | [NativeArguments](nativeapi/NativeArguments.java), [NativeContext](nativeapi/NativeContext.java), [WrapperCache](nativeapi/WrapperCache.java) |
| Resolve imports and link modules | [ModuleResolver](ModuleResolver.java), [ModuleLoader](internal/modules/ModuleLoader.java), [ModuleGraph](internal/modules/ModuleGraph.java), [ModuleInstance](internal/modules/ModuleInstance.java), [ModuleNamespace](internal/modules/ModuleNamespace.java) |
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
| Work with dates, time and formatting | [JsDate](internal/builtins/JsDate.java), [Temporal](../../../temporal/java/scriptajav/internal/temporal/Temporal.java), [Intl](../../../intl/java/scriptajav/internal/intl/Intl.java) |
| Change optional library discovery | [OptionalLibraries](internal/runtime/OptionalLibraries.java), [Gradle build](../../../../build.gradle) |

## Package boundaries

The standalone module `org.scriptajav` exports the embedding and native APIs.
The component module `org.scriptajav.core` exports the same API and grants
the two optional providers access to specific internal packages through
[qualified exports](../module-info.java). The [standalone descriptor](../../../standalone/module-info.java)
combines their service declarations. Keep `META-INF/services` in each provider
in sync for classpath applications.

The bytecode emitters define hidden classes in `scriptajav.internal.bytecode`.
They invoke public operations inside the same module without reflective
access or JVM command-line overrides. Run `./gradlew verifyInstallations`
to check all five distributions and their encapsulation.

The [core sources](.) and [Unicode tables](../../resources/scriptajav/)
compile independently of all three component directories. The following
helpers and their data belong to the optional libraries.

* [CalendarSystem](../../../time/java/scriptajav/internal/time/CalendarSystem.java),
  [LunisolarCalendar](../../../time/java/scriptajav/internal/time/LunisolarCalendar.java),
  [TimeZoneId](../../../time/java/scriptajav/internal/time/TimeZoneId.java) and
  [DurationMath](../../../time/java/scriptajav/internal/time/DurationMath.java)
  support Temporal and Intl. [TemporalFields](../../../time/java/scriptajav/internal/time/TemporalFields.java)
  lets them exchange temporal fields without calling JS getters.
  [Calendar and zone data](../../../time/resources/scriptajav/internal/time/) live in the same component.
* [LocaleData](../../../intl/java/scriptajav/internal/locale/LocaleData.java)
  and [PluralRules](../../../intl/java/scriptajav/internal/locale/PluralRules.java) provide
  locale preferences and plural rules. [Locale data](../../../intl/resources/scriptajav/internal/locale/)
  belongs to Intl.

Keep resource packages distinct across components to avoid JPMS split packages.
The [installation checks](../../../test/java/scriptajav/InstallationChecks.java)
exercise each set of JARs in a separate JVM.
For regression tests, see [Checks](../../../test/java/scriptajav/Checks.java),
[LibraryChecks](../../../test/java/scriptajav/LibraryChecks.java)
and [NativeChecks](../../../test/java/scriptajav/NativeChecks.java).
[MyNativeDate](../../../test/java/embedding/MyNativeDate.java) shows a plain
Java class. [LinkedDate](../../../test/java/embedding/LinkedDate.java) adds
the optional weak link by extending [NativeObject](nativeapi/NativeObject.java). Both run in the
[native lifetime test](../../../test/java/embedding/NativeLifetime.java).
[Suite](../../../test/java/scriptajav/Suite.java) runs Test262.
