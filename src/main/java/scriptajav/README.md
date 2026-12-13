# Finding your way around Scriptajav

Start with [Main](Main.java) for the CLI or [Engine](Engine.java) for compilation.
A [Realm](Realm.java) owns globals, intrinsic objects, jobs and execution limits.
A [CompiledScript](CompiledScript.java) can run in more than one realm.

## How does a script run?

1. [Lexer](Lexer.java) tracks tokens and source offsets. [ScriptCompiler](ScriptCompiler.java)
   parses expressions and statements directly into [register instructions](Instructions.java).
   [TypeScriptSyntax](TypeScriptSyntax.java) consumes erasable types.
   [InstructionBuilder](InstructionBuilder.java) collects the current function's instructions.
   [LocalLowering](LocalLowering.java) replaces eligible bindings with frame registers.
2. [BaselineCompiler](BaselineCompiler.java) emits hidden JVM classes that invoke
   operations on the realm. [Frame](Frame.java) records the registers, program counter
   and exception handlers needed to resume execution.
3. For eligible numeric functions, `Realm.promote` asks [NumericCompiler](NumericCompiler.java)
   for specialized bytecode with guards on inputs and callees.

To trace the `.price` in `order.price`, start with `Op.PROPERTY` in the compiler.
The baseline compiler can link the read to `ReadSite.read` in [PropertyCache](PropertyCache.java).
It falls back to `Realm.opPROPERTY` when a read needs full JavaScript property semantics.

## Changing generated calls

[BytecodeLinkage](BytecodeLinkage.java) defines the JVM targets shared by the emitters.
Use a class literal to describe a runtime type. The default opcode target is
`Realm.opNAME(Frame)`. List any exceptions in `operation`. Add numeric calls as
`Numeric` targets so the [linkage checks](../../../test/java/scriptajav/BytecodeLinkageChecks.java)
resolve them during `./gradlew check`. These checks also compare optional library
names with the implementation classes in a full installation.

Bump the ABI prefix in [DiskCodeCache](internal/bytecode/DiskCodeCache.java)
when existing cached code would reference a different class, method or calling
convention. The generated class labels Body and Leaf are also used by
[the compilation benchmark](../../../../tools/compilation/run) to count class unloading.

## Where should I look?

| Task | Start here |
| --- | --- |
| Export a Java function, module or class | [HostFunction](HostFunction.java), [NativeModule](NativeModule.java), [NativeType](NativeType.java) |
| Trace callback conversion and wrapper lifetime | [NativeArguments](NativeArguments.java), [NativeContext](NativeContext.java), [WrapperCache](WrapperCache.java) |
| Resolve imports and link modules | [ModuleResolver](ModuleResolver.java), [ModuleLoader](ModuleLoader.java), [ModuleGraph](ModuleGraph.java), [ModuleInstance](ModuleInstance.java), [ModuleNamespace](ModuleNamespace.java) |
| Trace variable access or closures | [Environment](Environment.java), [BindingCell](BindingCell.java), [Functions](Functions.java) |
| Follow property lookup and definition | [JsObject](JsObject.java), [PropertyDescriptors](PropertyDescriptors.java), [ObjectBuiltins](ObjectBuiltins.java) |
| Change arrays, promises or generators | [ArrayBuiltins](ArrayBuiltins.java), [PromiseBuiltins](PromiseBuiltins.java), [GeneratorBuiltins](GeneratorBuiltins.java) |
| Register a lazy global | `Realm.defer`, [Intrinsics](Intrinsics.java), [JsMath](JsMath.java), [JSON](JSON.java) |
| Change conversions, numbers, strings or URIs | [Values](Values.java), [BigInt](BigInt.java), [NumberFormatting](NumberFormatting.java), [JsString](JsString.java), [UriCodec](UriCodec.java) |
| Parse or match a regular expression | [RegExpSyntax](RegExpSyntax.java), [RegExpCompiler](RegExpCompiler.java), [RegExp](RegExp.java), [RegExpBacktracker](RegExpBacktracker.java) |
| Handle Unicode properties and sets | [UnicodeProperties](internal/unicode/UnicodeProperties.java), [UnicodeSets](UnicodeSets.java) |
| Work with collections and iteration | [KeyedCollection](KeyedCollection.java), [IteratorHelper](IteratorHelper.java), [IteratorBuiltins](IteratorBuiltins.java), [ArrayFromAsync](ArrayFromAsync.java) |
| Access binary data and shared memory | [BinaryData](BinaryData.java), [ArrayBuffer](ArrayBuffer.java), [TypedArray](TypedArray.java), [DataView](DataView.java), [Atomics](Atomics.java) |
| Handle Proxy and Reflect | [JsProxy](JsProxy.java), [Reflect](Reflect.java) |
| Dispose of resources or run finalizers | [DisposableStack](DisposableStack.java), [FinalizationRegistry](FinalizationRegistry.java) |
| Work with dates, time and formatting | [JsDate](JsDate.java), [Temporal](../../../temporal/java/scriptajav/Temporal.java), [Intl](../../../intl/java/scriptajav/Intl.java) |
| Change optional library discovery | [OptionalLibraries](OptionalLibraries.java), [Gradle build](../../../../build.gradle) |

## Package boundaries

The compiler, generated JVM classes and built-ins share package-private runtime
types in `scriptajav`. Each realm creates its own built-in objects on first
access. The public binding API handles Java objects, host modules and globals.
Helpers under `internal` work with ordinary Java values
and can be used without a realm. Treat these helpers as implementation details
even where Java requires `public` for calls across packages.

The [core sources](.) and [Unicode tables](../../resources/scriptajav/)
compile independently of all three component directories. The following
helpers and their data belong to the optional libraries.

* [CalendarSystem](../../../time/java/scriptajav/internal/time/CalendarSystem.java),
  [LunisolarCalendar](../../../time/java/scriptajav/internal/time/LunisolarCalendar.java),
  [TimeZoneId](../../../time/java/scriptajav/internal/time/TimeZoneId.java) and
  [DurationMath](../../../time/java/scriptajav/internal/time/DurationMath.java)
  support Temporal and Intl. [TemporalFields](../../../time/java/scriptajav/TemporalFields.java)
  lets them exchange temporal fields without calling JS getters.
  [Calendar and zone data](../../../time/resources/scriptajav/) live in the same component.
* [LocaleData](../../../intl/java/scriptajav/internal/locale/LocaleData.java)
  and [PluralRules](../../../intl/java/scriptajav/internal/locale/PluralRules.java) provide
  locale preferences and plural rules. [Locale data](../../../intl/resources/scriptajav/)
  belongs to Intl.

All three sets of resources live at `/scriptajav/` in the standalone JAR.
The [installation checks](../../../test/java/scriptajav/InstallationChecks.java)
exercise each set of JARs in a separate JVM.
For regression tests, see [Checks](../../../test/java/scriptajav/Checks.java),
[LibraryChecks](../../../test/java/scriptajav/LibraryChecks.java)
and [NativeChecks](../../../test/java/scriptajav/NativeChecks.java).
[MyNativeDate](../../../test/java/embedding/MyNativeDate.java) shows a plain
Java class. [LinkedDate](../../../test/java/embedding/LinkedDate.java) adds
the optional weak link by extending [NativeObject](NativeObject.java). Both run in the
[native lifetime test](../../../test/java/embedding/NativeLifetime.java).
[Suite](../../../test/java/scriptajav/Suite.java) runs Test262.
