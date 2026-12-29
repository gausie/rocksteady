# Agent instructions for Rocksteady

Rocksteady is a JavaScript and TypeScript engine for Java 25. It compiles each function to JVM
bytecode. Read this file before you change the code.

## Layout

- `core/` is the engine. Public API is in `ie.gaus.rocksteady` and `ie.gaus.rocksteady.nativeapi`.
  All other code is in `ie.gaus.rocksteady.internal.*`.
- `time/`, `intl/` and `temporal/` are optional modules. `bindings/` makes host bindings.
- The root project makes the standalone JAR and holds the integration tests in `src/test/`.
- `tools/` holds the Test262 runner (`test262.py`), the distribution checks and the data
  generators.
- `test262/` is the Test262 checkout. `test262.rev` gives its revision.

## Engine structure

- `internal/compiler/` parses source and makes instructions in one pass (`ScriptCompiler`,
  `InstructionBuilder`). `LocalLowering` moves variables to registers.
- `internal/ir/` holds the instructions (`Instructions`, `Code`) and the data that they carry. The
  bytecode tiers read these types and do not depend on the compiler.
- `internal/bytecode/BaselineCompiler` makes one helper call for each instruction.
- `internal/bytecode/OptimizingCompiler` makes speculative code with hidden classes. Each body has
  a framed `run`, a frameless `call` and a typed `callTyped` entry. `FramelessSite` links calls
  with `invokedynamic`. The passes are `TypeFlow`, `Virtualization`, `FramelessPlan` and
  `StoragePlan`. `FramedEmitter` and `FramelessEmitter` write the methods and share `OpEmitter`.
- `internal/runtime/RuntimeRealm` holds realm state. The instruction helpers are static methods
  that take the realm first, in `ObjectOps`, `IterationOps`, `ControlOps`, `ValueOps` and `Scopes`.
- Put tier and size numbers in `bytecode/TierPolicy` and runtime limits in `runtime/Limits`. Give
  each number a doc comment that tells why it has that value. Do not put numbers in other places.
- Do not add an older or simpler second compiler for one case. Make the main tiers handle it.

## Guarantees

Each change must keep these properties:

- The step budget charges the same number of steps in the `BASELINE`, `TIERED` and `EAGER`
  modes, at each `StepCounting` level. `COARSE` is the default. Its generated code must not
  charge for each instruction or block.
- Stack traces and `Error.stack` are the same in all modes. Only a realm with `captureStack`
  records frames. In other realms, `Error.stack` has only the name and the message.
- The interrupt bound in the documentation stays true: within 8,192 steps at `COARSE`, and at the
  next call or loop iteration at `EXACT`.
- Deep recursion gives a `RangeError` that the script can catch. It must not crash the JVM.
  Recursion through callbacks of built-ins can stop at a different depth in each mode and stack
  size, but always with a catchable `RangeError`.
- Generated classes do not hold realm state, so all realms can share them and the disk cache can
  keep them. A site in a shared class can keep cache state that is the same for all realms:
  shapes, property names and references to `Code`. The site can change this state when it links
  again. A site must not keep objects or other realm data.

If you change generated code, increase the cache key version in `DiskCodeCache` (`rocksteady/N`)
and in `OptimizingCompiler` (`optimized/N`).

## Language mode

Scripts run in sloppy mode, unless they start with `"use strict"`. CommonJS code is sloppy.
Modules and TypeScript are strict. `Engine.compileStrict` and `Realm.Builder.forceStrict` keep all
code strict. Read strictness only on the paths that throw. Sloppy features must not make strict
code, or code without `with`, slower.

## Build and test

The tests use JUnit 5 and AssertJ. Each check class in `src/test/java`, for example `Checks`,
`OptimizedChecks`, `SloppyChecks` and `SpecializationChecks`, is a JUnit test class. Before you
fix a bug, write a test that fails.

- Write assertions with AssertJ, for example `assertThat(actual).isEqualTo(expected)`. If a script
  must throw a JavaScript error, use `Checks.fails(kind, action)`. For other exceptions, use
  `assertThatThrownBy`.
- If a test must run in each execution mode, make it a `@ParameterizedTest` with
  `@EnumSource(ExecutionMode.class)`.
- `./gradlew test` runs all JUnit tests, and `check` runs them too. The report is in
  `build/reports/tests/test/index.html`.
- To run one test class or one test method, use `--tests`:

  ```
  ./gradlew test --tests ie.gaus.rocksteady.SloppyChecks
  ./gradlew test --tests 'ie.gaus.rocksteady.OptimizedChecks.tailCalls'
  ```

- Some checks need a different JVM configuration, so they are separate Gradle tasks that `check`
  runs: the installation and module path checks, `verifyBindings` and `verifyNativeLifetime`.
  The disk cache test starts its own JVMs.
- `./gradlew stressC2 -Pruns=N` runs `NativeLifetime` N times with C2 stress flags. It finds the
  C2 crash of JDK-8383767 that no test can show each time. `check` does not run it.
- The Test262 runner `Suite`, `conformance` and the benchmarks are `main()` programs.

Run all of these before you say that a change is complete:

```
./gradlew spotlessApply
./gradlew spotlessCheck clean check conformance localPreviewRepository jarSizes installDist
tools/verify-distributions
./gradlew verifyTest262 verifyReduced verifyEager verifyGeneric verifyExact
```

- Test262 must pass 103,958 of 103,958 upstream tests, with 0 lost. The baseline is in
  `src/test/test262-baseline/`. `unresolved.tsv` must stay empty.
- `verifyExact` runs Test262 at the `EXACT` step counting level. The other tasks use the default
  `COARSE` level.
- When you move or split code, do not remove or weaken a test case. Each check must still run
  and assert the same thing. The number of tests can increase, for example when you split a
  large test into smaller tests, but it must not decrease.
- CI runs on Linux. There the default thread stack is 1 MB, and on macOS it is 2 MB. Deep
  recursion can pass on macOS and fail in CI. Test deep cases on a thread with a small stack.
- `:rocksteady-bindings:javadoc` alone gives "reference not found" errors. This is a known
  problem. Use `apiDocs` for the documentation.

## Performance

The goal is to be the fastest JavaScript engine in its class: engines that run on a standard JVM
as a library, such as Rhino and Nashorn. At this time, the target is to be faster than each of
these engines on each Octane program, Acorn, Esprima and marked.

- Small workloads: `./gradlew microBench -Pforks=3` and `./gradlew compareEngines -Pforks=3`.
- Large programs: `./gradlew compareScripts -Pforks=3 -Pengines=Rocksteady,Rhino`.
- Measure each change against a worktree of the base commit. Run the base and the new build in
  turn, not one after the other, because the speed of the machine changes. Do the runs again if
  the numbers have a large spread.
- For numbers that do not depend on the load of your machine, use `tools/bench-gcp`. It runs
  `compareScripts` on a new Compute Engine spot VM and deletes the VM after the run. Give it one
  commit for all engines, or two commits or more to compare builds in turn.
- Keep a structural change only if it does not make the benchmarks slower.
- Do not stop processes that you did not start. Other agents possibly run benchmarks at the same
  time.

## Writing

- Write all documentation, code comments and Javadoc in ASD-STE100 Simplified Technical English:
  - Use sentences of 25 words or fewer, the active voice and simple tenses.
  - Do not use contractions, phrasal verbs or words that end in "-ing" as nouns.
  - Use one word for one meaning, for example "step budget".
- Comments tell why the code does something. Do not repeat what the code says.
- Javadoc uses Markdown `///` comments. `apiDocs` runs doclint with `-Werror`, so each public
  element needs its doc comment and all its `@param`, `@return` and `@throws` tags.
- Keep lines at 100 characters or fewer. Spotless applies google-java-format.

## Repository rules

- Commit only `README.md` and this file as Markdown. Keep working notes in the untracked `NOTES.md`.
  Do not add notes files to `.gitignore`. Do not link to `NOTES.md` from published documentation.
- Do not commit `.claude/` or other harness-specific directories and files.
- Commit messages are plain sentences. Do not use prefixes such as `feat:` or `fix:`. Do not add
  `Co-Authored-By` lines or any AI attribution.
- Do not use `git stash` and `git stash pop` without a name. Worktrees share the stash. Use
  `git stash push -m <name>` and drop the stash by its name.
- Do not rewrite or force-push `main` without the approval of the owner.
- Do not publish to Maven Central, to staging or to a different remote registry without the
  approval of the owner for that release. Build and verify locally only.
- Code that is specific to one host application must not go in this repository.
