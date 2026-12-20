# Compilation and class lifetime benchmarks

Run from the repository root with HotSpot JDK 25, Python 3.12+ and the Rhino
1.9.3 runtime JAR. The runner finds Rhino in the Gradle cache or accepts
`--rhino /path/to/rhino-1.9.3.jar`.

```sh
tools/compilation/run --quick
tools/compilation/run
tools/compilation/run --revision HEAD~1 --only cold replay file --forks 7
tools/compilation/run --only programs
tools/compilation/run --only same unique realms closures specialized
```

The runner compiles the complete engine from a committed snapshot in a temporary directory.
The default revision is HEAD. It uses the current benchmark code for both new
and older revisions. It leaves Gradle, Git notes and the user's
class cache alone. Run on an idle machine for timing comparisons. Each run
writes its measurements to a new JSON file under `build/compilation/` or the
path supplied with `--output`. The console shows medians for timing tests and
the final snapshot for each stress test. All workloads check computed results.

## Time to first result

Both engines evaluate the same strict arithmetic script at 1 KiB and 1 MiB.
Each statement adds a different integer to a running total. This tests a large
straight-line script with repeated instruction patterns. A program containing
many different functions can behave differently.

- **cold** starts fresh JVMs in alternating order, five per engine and size.
  Rhino uses its interpreter. `wall` includes process launch, reporting and
  shutdown. `total` measures file read through first result inside the JVM.
  Compare `compile_and_run` for hosts that already have a realm or Rhino scope.
  Rocksteady emits baseline JVM bytecode during first execution, so the
  `compile` column alone misses part of the cost.
- **replay** runs the compiled script ten more times in the same realm or
  scope. The report gives the mean per repeat for each fork. This measures
  early reuse, including JVM warmup.
- **file** calls Rocksteady's `Realm.run(Path)` once per process. Each fork
  tests a disabled cache, an empty private cache and reuse of that cache
  from a new JVM. Check the recorded hits and misses. Parsing still runs on
  cache hits. These timings include file I/O with the OS file cache in play.

## Generated JS and TS programs

The programs group rotates Rocksteady JS, Rocksteady TS and interpreted
Rhino JS through five fresh JVMs each. Every process checks the first
result and ten replays. Compare in-process timings here. A separate JS
process counts hidden class loads across the same eleven executions.

- **Invoices** generates 1,024 pairs of uniquely named functions from
  `examples/invoice.js` and its TypeScript equivalent. Every execution
  redefines all functions and invokes each rule once. The sum is 110,592.
  This stresses short-lived functions and specialisation decisions.
- **Lines** builds 4,096 objects and totals their varying prices, quantities
  and discounts in a loop. The generator independently calculates the answer.
  This exercises literal parsing, allocation, property access and loop scopes.

The ordinary benchmark forks also track steady-state costs. Compare
`callOnly` with `arrayRead` to isolate the cost of reading an array element
in a two-argument function called from Java. The `loopRead` workload measures
one call that loops, reads 64 alternating indices and sums the results.

## When a number becomes a string

Run `tools/compilation/run --only type-changes --forks 8` on demand.
It runs equivalent JS and TS functions in baseline, tiered and eager mode.
One workload calls `x + y` through `realm.call`, passing either 7 or
`"7"` with 2. The other calls `price(x) * y` through the same Java
`DoubleBinaryOperator` throughout. The host callback returns 7 or `"5"`.
Every result is checked, including string concatenation. Each evaluation
of the second function must call the host exactly once.

Each JVM warms both input types on a separate function. It rotates four
patterns through fresh realms. Each measured function sees only numbers
through warmup and the first 262,144 calls. It then sees another numeric
batch, one mismatch, one mismatch per 1,024 calls or alternating types.
Every mixed batch ends with a mismatch. The runner checks the very next
numeric call separately, then measures another 262,144 numeric calls.
The JSON records elapsed nanoseconds, thread allocation, host calls,
mismatches and `compiledCalls()` for each phase. Separate class logs
count generated numeric classes without affecting the timings.

On `8a9f7bd` with HotSpot 25.0.5.1 on an M5 Pro, the tiered medians
over eight forks per language were as follows. Each cell gives nanoseconds
and allocated bytes per call. The last column measures the numeric batch
after alternating types.

| Change | Numeric | 1 in 1,024 | Alternating | After |
| --- | ---: | ---: | ---: | ---: |
| Argument | 5.40 / 0 | 5.71 / 0.05 | 23.56 / 24 | 5.38 / 0 |
| Callback result | 6.47 / 0 | 7.24 / 0.16 | 27.29 / 84 | 6.55 / 0 |

The single mismatch took 27.4 µs and 216 bytes for the argument and
4.6 µs and 168 bytes for the result. Single calls include timer and JVM
transition costs. In all tiered and eager runs a string argument used
the general call path, while multiplication converted a string result
within the specialised call. The first numeric call after every pattern
used specialised code again. Each class log showed one numeric class in
tiered and eager mode and none in baseline. We found no sustained slowdown
after returning to numbers. See
[SpecializationChecks](../../src/test/java/ie/gaus/rocksteady/SpecializationChecks.java)
for the checks on null assertions, reassignment, exceptions and return types.

## What stays alive?

Each stress case runs once in a separate JVM with a 256 MiB heap limit,
a 128 MiB Metaspace limit and Serial GC. The runner requests a collection
before work and after each tenth of the workload. The JSON samples include
heap usage, used and committed Metaspace, JVM class counts and weak references
to a sample of discarded objects. The `generated` totals come from HotSpot
class loading and unloading logs for Rocksteady's hidden classes.

| Case | Full run | What it isolates |
| --- | ---: | --- |
| same | 100,000 scripts | Changing literals while reusing one baseline instruction sequence |
| unique | 100,000 scripts | Varying 17 additions and subtractions of zero to exceed the 2,048-entry baseline cache |
| realms | 10,000 realms | Running a shared script and discarding each realm |
| closures | 2,000,000 functions | Creating a fresh function and calling it once in a long-lived realm |
| specialized | 10,000 functions | Forcing numeric specialization with `bindUnary`, checking compiled calls and discarding each binding |
| constants | 10,000 functions | Changing a literal in each specialized method to exercise eviction from the 256-entry method cache |

Look for a plateau after the cache fills. Subtract unloaded classes from
loaded classes for each of `Body` (baseline) and `Leaf` (numeric). Compare
the last several samples of used Metaspace and heap. The JVM may retain
committed pages. Collection timing varies, and zero surviving samples alone
cannot establish leak freedom. Stress timings include class logging and
automatic collections. They exclude explicit collection checkpoints.

## Recorded results

The post-commit hook runs the full compilation suite after the standard
benchmarks. `tools/track` stores raw samples in
`.git/metrics/<commit>/compilation.json` and adds a compact summary to
the commit's metrics note.

Run `tools/compilation/run --revision <commit>` for an independent
comparison. A full run with the standard five forks also writes
`build/compilation/<commit>.summary.json`. Quick runs, partial runs
and nonstandard fork counts leave that summary untouched.
