<p align="center"><img src="docs/rocksteady.png" alt="Rocksteady" width="200"></p>

# Rocksteady

Rocksteady is a JavaScript and TypeScript engine for Java 25. It has no dependencies. It runs
ES2025 with `Intl` and `Temporal`. Scripts can get access only to the Java that you expose.

- Rocksteady runs erasable TypeScript directly. You do not need a build step.
- It loads ES modules, and CommonJS if you enable it, only through a resolver that you configure.
- You can expose Java functions and classes with a small builder API, or generate the bindings
  from annotations.
- Step budgets and interrupts stop scripts that run for too long.

## Usage

```groovy
dependencies {
    implementation 'ie.gaus:rocksteady:0.1.0'
}
```

```java
import ie.gaus.rocksteady.*;
import ie.gaus.rocksteady.nativeapi.*;

var api = NativeModule.builder()
    .function("price", 1, (ctx, args) -> switch (args.getString(0)) {
        case "tea" -> 4.0;
        default -> 2.5;
    })
    .build();

var modules = ModuleResolver.builder()
    .nativeModule("shop", api)
    .resolver(id -> """
        import {price} from 'shop';
        const basket: string[] = ['tea', 'tea', 'scone'];
        export const total = basket.map(item => price(item)).reduce((a, b) => a + b, 0);
        """)
    .build();

var exports = new Realm().runModule("main.ts", modules);

exports.get("total"); // 10.5
```

The [API reference](https://gausie.github.io/rocksteady/) gives full information about realms,
modules, limits and the native API.

### Diagnostic mode

The diagnostic mode tells which functions use the most time, and why the engine runs them more
slowly than it can. For example, it finds failed speculations, property reads that see many
shapes and functions that stay in baseline code.

```java
var realm = Realm.builder().diagnostics(Diagnostics.defaults()).build();
realm.run(script);
System.out.println(realm.stopDiagnostics().summary());
```

The report gives a block for each function, with its samples, its hot lines and its findings. Each
finding has a position in the source and a reason. With `Diagnostics.jfrEvents(true)`, the realm
also writes the findings as JFR events.

A realm without the diagnostic mode does not pay for it. The generated code is the same with and
without the diagnostic mode, and the checks for the mode are only on slow paths.

The realm uses JFR to sample its thread. If your application uses the module path, add
`--add-modules jdk.jfr`. Without the module, the report has findings but no samples, and it tells
why.

### Known JVM problem

On JDK 23 to 26, the C2 compiler can crash the JVM during escape analysis. The symptom is a
SIGSEGV in `ConnectionGraph::specialize_castpp` on a C2 compiler thread. This is bug
[JDK-8383767](https://bugs.openjdk.org/browse/JDK-8383767), and JDK 27 has the fix. Rocksteady
avoids the code shape that we know causes the crash, but it cannot prevent all cases. If the
crash occurs, start the JVM with these options:

```
-XX:+UnlockDiagnosticVMOptions -XX:-ReduceAllocationMerges
```

## Compliance

We test Rocksteady with [Test262](https://github.com/tc39/test262), the official ECMAScript
conformance suite. A test counts as a pass only if it passes in all the modes that it runs in.

| Edition | Tests passed |
| --- | ---: |
| ES5–ES2015 | 100% |
| ES2016 | 100% |
| ES2017 | 100% |
| ES2018 | 100% |
| ES2019 | 100% |
| ES2020 | 100% |
| ES2021 | 100% |
| ES2022 | 100% |
| ES2023 | 100% |
| ES2024 | 100% |
| ES2025 | 100% |
| Annex B | 100% |
| `Intl` (ECMA-402) | 100% |
| `Temporal` | 100% |

## Performance

| Workload | Rocksteady | Rhino | Nashorn |
| --- | ---: | ---: | ---: |
| Recursive calls (`fib(24)`) | 0.70 ms | 1.30 ms | 0.48 ms |
| Recursive tree walk | 0.75 ms | 1.43 ms | 0.25 ms |
| Arithmetic loop | 7.22 ms | 10.9 ms | 12.3 ms |
| Small helper calls | 1.34 ms | 1.81 ms | 0.45 ms |
| Object allocation | 0.18 ms | 5.98 ms | 0.45 ms |
| String building | 0.60 ms | 1.45 ms | 1.02 ms |
| JSON round trip | 0.76 ms | 1.06 ms | 1.10 ms |
| Array sort | 2.22 ms | 3.26 ms | 1.99 ms |
| Calls into Java | 0.87 ms | 0.96 ms | 440 ms |
| `try`/`catch` in a loop | 5.36 ms | 12.4 ms | 1.77 ms |
| Generators | 6.83 ms | 12.7 ms | n/a |
| `async`/`await` chain | 2.40 ms | n/a | n/a |
| Cold start | 560 ms | 647 ms | 1,421 ms |

The table shows the median time for one run of each workload
([ES5](src/test/compare/workloads.js), [later syntax](src/test/compare/workloads-es2017.js)) after
warmup. The other engines are Rhino 1.9.3 and Nashorn 15.7. Each engine ran in three new JVMs on
the same VM as the large programs below. A lower time is better. "n/a" means that the engine
cannot run that workload. To run the comparison again, use `./gradlew compareEngines`.

### Large programs

| Program | Rocksteady | Rhino | Nashorn |
| --- | ---: | ---: | ---: |
| [Richards](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/richards.js) | 1.05 ms | 1.74 ms | 0.28 ms |
| [DeltaBlue](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/deltablue.js) | 2.37 ms | 2.91 ms | 0.45 ms |
| [RayTrace](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/raytrace.js) | 22 ms | 30 ms | 3 ms |
| [NavierStokes](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/navier-stokes.js) | 23 ms | 61 ms | 22 ms |
| [Crypto](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/crypto.js) | 24 ms | 43 ms | 17 ms |
| [Splay](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/splay.js) | 0.80 ms | 0.94 ms | 0.32 ms |
| [EarleyBoyer](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/earley-boyer.js) | 40 ms | 55 ms | 20 ms |
| [RegExp](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/regexp.js) | 130 ms | 191 ms | 48 ms |
| [Box2D](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/box2d.js) | 256 ms | 574 ms | 113 ms |
| [CodeLoad](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/code-load.js) | 6.62 ms | 8.73 ms | 86 ms |
| [Gameboy](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/gbemu-part1.js) | 372 ms | 519 ms | 120 ms |
| [PdfJS](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/pdfjs.js) | 179 ms | 602 ms | 259 ms |
| [Mandreel](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/mandreel.js) | 3,784 ms | n/a | 705 ms |
| [zlib](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/zlib.js) | 32,361 ms | n/a | 12,713 ms |
| [Typescript](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/typescript.js) | 2,882 ms | 6,130 ms | 2,059 ms |
| [Acorn](https://github.com/acornjs/acorn/tree/5.7.4) | 89 ms | 124 ms | 168 ms |
| [Esprima](https://github.com/jquery/esprima/tree/4.0.1) | 174 ms | 179 ms | 45 ms |
| [marked](https://github.com/markedjs/marked/tree/v0.8.2) | 103 ms | 183 ms | 433 ms |

The table shows the median time for one iteration of each program after warmup. The programs
are the [Octane](https://github.com/chromium/octane) benchmarks,
[Acorn](https://github.com/acornjs/acorn) and [Esprima](https://github.com/jquery/esprima) when
they parse their own source, and [marked](https://github.com/markedjs/marked) when it renders the
[CommonMark spec](https://github.com/commonmark/commonmark-spec/blob/0.30/spec.txt). Each link in
the table goes to the version that the comparison uses. Each engine ran in three new JVMs on a
Compute Engine `c4-standard-8` VM with Linux (four Intel Xeon Platinum 8581C cores, one thread for
each core). A lower time is better.

"n/a" means that the engine cannot run that program.

To run the comparison again, use `./gradlew compareScripts`, or `tools/bench-gcp` to run it on a
new spot VM.

## License

[MIT](LICENSE)
