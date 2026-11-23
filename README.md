# Scriptajav

An experimental JavaScript engine targeting JVM bytecode written in Java 25. The runtime has no third-party dependencies. [PLAN.md](PLAN.md) covers the longer-term ECMAScript 2026 target.

## Run

With JDK 25 installed, run the following from the project root.

```sh
./gradlew check installDist
build/install/scriptajav/bin/scriptajav examples/counter.js
echo '6 * 7;' | build/install/scriptajav/bin/scriptajav
```

The counter prints 41, 42 and 43. The CLI prints the final script value unless it is undefined.

## Embed

```java
import scriptajav.Engine;

var compiled = Engine.compile("""
    function counter(n) {
        return function () { n = n + 1; return n; };
    }
    const next = counter(40);
    record(next());
    record(next());
    next;
    """);
var realm = new Engine.Realm();
realm.export("record", args -> {
    System.out.println(Engine.display(args[0]));
    return Engine.UNDEFINED;
});
Object next = realm.run(compiled);
Object result = realm.call(next); // Double 43.0
```

Reuse compiled scripts across realms. A realm retains global bindings between runs and belongs to its creating thread. Invoke returned JS functions in the originating realm. Java callbacks receive boxed values. Numeric inputs become doubles. Java null and Engine.UNDEFINED are distinct. Engine.Error exposes the error kind.

Each outer run or call defaults to one million instruction steps. Pass a positive limit to the Realm constructor to change it. Nested callbacks share the remaining budget. Exhaustion, excessive call depth or thread interruption retires the realm. Use a fresh realm after cancellation. Only run trusted scripts. These limits do not bound memory, compilation or blocking Java code.

## Preview scope

The compiler emits register instructions as an intermediate representation for var, let, const, function declarations, anonymous functions, calls, assignment, lexical blocks, if/else, while, return, throw, try/catch/finally, basic arithmetic, comparisons and strict equality. Functions capture mutable environments. Object literals support data properties, shorthand methods, accessors, dot and bracket access, assignment, method receivers and literal __proto__ inheritance. Sparse array literals support indexed writes and length changes. Symbol keys preserve identity. String primitives support indexing and padStart/padEnd.

The preview supports optional chaining, nullish coalescing, logical assignment, abstract equality, exponentiation and BigInt arithmetic. Java BigInteger values cross the host boundary as BigInt. The engine limits BigInt results to roughly one million bits.

The preview also supports simple arrows, async functions, generator suspension, static named imports, selected array and string methods, and numeric intrinsics. See [COVERAGE.md](COVERAGE.md) for missing semantics. Unsupported programs may fail or produce incorrect results.

Run [examples/Embed.java](examples/Embed.java) with the distribution JAR on the classpath to exercise host-supplied modules. Each runModule call links a new graph and returns a snapshot of the entry exports. Imports within that graph read live bindings. Module identifiers default to exact host map keys. Call realm.drainJobs() after evaluation to process queued promise reactions. The CLI does this automatically.

## Local preview and release gate

After measuring HEAD, run `tools/qualify --preview` to build a local ZIP containing the CLI, library, examples, coverage checklist, and measurements. The tool smoke-tests the packaged CLI and Java embedding example. Run `tools/qualify` for a strict check. It writes a report under build/qualification and exits unsuccessfully while variants or review items remain unresolved.

## Verification

`./gradlew check` runs the engine checks including isolation, recursive calls, lexical errors, host reentry, cancellation and the order evaluator. To run seven upstream block-local let and const initialization cases, fetch the pinned Test262 checkout once.

```sh
git init test262
git -C test262 fetch --depth 1 https://github.com/tc39/test262.git "$(cat test262.rev)"
git -C test262 checkout --detach FETCH_HEAD
./gradlew conformance
```

The smoke tests run upstream assert.js and sta.js. They also verify that failed assertions and wrong exception constructors fail the run.

## Preliminary performance

`./gradlew benchmark` runs examples/order.js on both engines with a Java price callback. Each round checks an aggregate of 50,000 orders. The first local run on an Apple M5 Pro, OpenJDK 25.0.5.1, produced these raw times in nanoseconds per order.

| Engine | Round 1 | 2 | 3 | 4 | 5 |
| --- | ---: | ---: | ---: | ---: | ---: |
| Scriptajav | 873 | 251 | 261 | 249 | 245 |
| Rhino 1.9.3 | 318 | 38 | 41 | 36 | 31 |

Rhino was faster in this sample. Both ran sequentially in one JVM with compilation excluded. Use these numbers for initial diagnosis only. Current measurements use multiple forks and include allocations. Startup and retained memory remain unmeasured.

## Commit measurements

After checking out Test262 as above, enable the local hook with
`git config --local core.hooksPath .githooks`. Requires Python 3, Git, tar and JDK 25.
Each commit runs checks, the full suite inventory and the pricing benchmark on a clean archive of HEAD. Run `tools/track` to retry or replace the current measurement.
Read summaries with `git log --show-notes=metrics` and inspect per-variant results with
`gzip -dc "$(git rev-parse --git-dir)/metrics/$(git rev-parse HEAD)/suite.tsv.gz"`.
Notes and compressed files stay local. A failed post-commit run warns without undoing the commit.

ES2027 is a moving draft. We pin the complete Test262 tree including staging, Annex B and Intl, excluding fixture files. Those groups are reported separately. This is a progress indicator only. The upstream runner evaluates unmodified assert.js, sta.js and requested includes in fresh realms, except for raw cases. A harness-pass records successful execution. Strict semantics, module support and host hooks remain incomplete. Async tests require one success signal through doneprintHandle.js. Earlier proxy runs used a Java assertion substitute. Deltas reset when the runner changes. Expected negative errors are unverified because unsupported constructs can produce the same error. Check individual cases before attributing changes to correctness. The original 1x4 timing series discarded the first round. The 3x5 series uses three sequential JVM forks with five warmup rounds and five measured rounds per workload in each fork. Run `./gradlew benchmarks` to repeat it. Notes include raw times and thread allocation bytes. Compare results only within a protocol.

Run `tools/history` for a chronological comparison. Each timing pair shows
Scriptajav/Rhino median nanoseconds per invocation. The loop adds the integers
0 through 9. The object workload creates a data property, updates it and reads
it back. Dashes indicate workloads introduced after a commit. The pricing
workload is present across the entire history. Compare counts only
within a single Test262 pin and review changes to the runner itself.

## Live local dashboard

Open [dashboard/index.html](dashboard/index.html) directly in a browser. With the hook enabled it polls the local feed every three seconds. The charts default to Test262 and pricing. Choose loops or object access, switch between time and allocation, or hover to inspect a commit. Dashed lines separate harness or benchmark changes. Missing data is shown as a dash. Run `tools/dashboard` to regenerate the feed from local Git notes.

For a differential check, run `./gradlew verifyGeneric` with the pinned Test262 checkout. It compares every variant status from the default JVM backend with the generic arithmetic and environment lookup paths. Use `-Dscriptajav.generic=true` on the Java command line to disable numeric specialization.
