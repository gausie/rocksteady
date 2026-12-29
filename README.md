<p align="center"><img src="docs/rocksteady.png" alt="Rocksteady" width="200"></p>

# Rocksteady

Rocksteady is a JavaScript and TypeScript engine for Java 25. It has no dependencies. It runs
ES2025 with `Intl` and `Temporal`. Scripts can get access only to the Java that you expose.

- Rocksteady runs erasable TypeScript directly. You do not need a build step.
- It loads ES modules, and CommonJS if you enable it, only through a resolver that you configure.
- You can expose Java functions and classes with a small builder API, or generate the bindings
  from annotations.
- Step budgets and interrupts stop scripts that run for too long.
- An optional [diagnostic mode][diagnostics] finds the code patterns that make your hot functions
  slow, for example property reads that see many object shapes.

[diagnostics]: https://gausie.github.io/rocksteady/ie/gaus/rocksteady/Diagnostics.html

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
| Recursive calls (`fib(24)`) | 0.76 ms | 1.27 ms | 0.51 ms |
| Recursive tree walk | 0.59 ms | 1.38 ms | 0.26 ms |
| Arithmetic loop | 8.01 ms | 11.8 ms | 13.2 ms |
| Small helper calls | 0.87 ms | 1.92 ms | 0.47 ms |
| Object allocation | 0.18 ms | 6.01 ms | 0.47 ms |
| String building | 0.67 ms | 1.38 ms | 1.03 ms |
| JSON round trip | 0.86 ms | 1.06 ms | 1.18 ms |
| Array sort | 2.62 ms | 3.00 ms | 2.11 ms |
| Calls into Java | 1.01 ms | 1.02 ms | 476 ms |
| `try`/`catch` in a loop | 5.89 ms | 12.7 ms | 1.80 ms |
| Generators | 7.10 ms | 12.9 ms | n/a |
| `async`/`await` chain | 2.37 ms | n/a | n/a |
| Cold start | 596 ms | 684 ms | 1,580 ms |

The table shows the median time for one run of each workload
([ES5](src/test/compare/workloads.js), [later syntax](src/test/compare/workloads-es2017.js)) after
warmup. The other engines are Rhino 1.9.3 and Nashorn 15.7. Each engine ran in three new JVMs on
the same VM as the large programs below. A lower time is better. "n/a" means that the engine
cannot run that workload. To run the comparison again, use `./gradlew compareEngines`.

### Large programs

| Program | Rocksteady | Rhino | Nashorn |
| --- | ---: | ---: | ---: |
| [Richards](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/richards.js) | 1.22 ms | 2.08 ms | 0.28 ms |
| [DeltaBlue](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/deltablue.js) | 2.48 ms | 3.17 ms | 0.48 ms |
| [RayTrace](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/raytrace.js) | 23 ms | 32 ms | 2.61 ms |
| [NavierStokes](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/navier-stokes.js) | 21 ms | 60 ms | 21 ms |
| [Crypto](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/crypto.js) | 24 ms | 44 ms | 18 ms |
| [Splay](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/splay.js) | 0.73 ms | 0.97 ms | 0.31 ms |
| [EarleyBoyer](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/earley-boyer.js) | 39 ms | 55 ms | 55 ms |
| [RegExp](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/regexp.js) | 130 ms | 209 ms | 48 ms |
| [Box2D](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/box2d.js) | 262 ms | 647 ms | 111 ms |
| [CodeLoad](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/code-load.js) | 6.81 ms | 9.14 ms | 86 ms |
| [Gameboy](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/gbemu-part1.js) | 337 ms | 522 ms | 123 ms |
| [PdfJS](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/pdfjs.js) | 185 ms | 602 ms | 255 ms |
| [Mandreel](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/mandreel.js) | 3,251 ms | n/a | 783 ms |
| [zlib](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/zlib.js) | 31,999 ms | n/a | 12,800 ms |
| [Typescript](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/typescript.js) | 2,774 ms | 6,798 ms | 2,036 ms |
| [Acorn](https://github.com/acornjs/acorn/tree/5.7.4) | 94 ms | 149 ms | 197 ms |
| [Esprima](https://github.com/jquery/esprima/tree/4.0.1) | 163 ms | 193 ms | 58 ms |
| [marked](https://github.com/markedjs/marked/tree/v0.8.2) | 103 ms | 189 ms | 373 ms |

The table shows the median time for one iteration of each program after warmup. The programs
are the [Octane](https://github.com/chromium/octane) benchmarks,
[Acorn](https://github.com/acornjs/acorn), [Esprima](https://github.com/jquery/esprima) and
[marked](https://github.com/markedjs/marked). Acorn and Esprima parse their own source, and marked
renders the [CommonMark spec](https://github.com/commonmark/commonmark-spec/blob/0.30/spec.txt).
Each link in the table goes to the version that the comparison uses. Each engine ran in three new
JVMs on a Compute Engine `c4-standard-8` VM with Linux (four Intel Xeon Platinum 8581C cores, one
thread for each core). A lower time is better.

"n/a" means that the engine cannot run that program.

To run the comparison again, use `./gradlew compareScripts`, or `tools/bench-gcp` to run it on a
new spot VM.

## License

[MIT](LICENSE)
