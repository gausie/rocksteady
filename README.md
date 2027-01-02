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
| Recursive calls (`fib(24)`) | 0.60 ms | 1.35 ms | 0.47 ms |
| Recursive tree walk | 0.41 ms | 1.48 ms | 0.25 ms |
| Arithmetic loop | 6.82 ms | 10.4 ms | 11.4 ms |
| Small helper calls | 0.73 ms | 1.56 ms | 0.38 ms |
| Object allocation | 0.15 ms | 5.71 ms | 0.44 ms |
| String building | 0.55 ms | 1.16 ms | 0.93 ms |
| JSON round trip | 0.70 ms | 0.93 ms | 1.01 ms |
| Array sort | 2.10 ms | 2.56 ms | 1.79 ms |
| Calls into Java | 0.92 ms | 0.90 ms | 417 ms |
| `try`/`catch` in a loop | 4.70 ms | 11.1 ms | 1.55 ms |
| Generators | 5.69 ms | 11.8 ms | n/a |
| `async`/`await` chain | 2.05 ms | n/a | n/a |
| Cold start | 532 ms | 608 ms | 1,351 ms |

The table shows the median time for one run of each workload
([ES5](src/test/compare/workloads.js), [later syntax](src/test/compare/workloads-es2017.js)) after
warmup. The other engines are Rhino 1.9.3 and Nashorn 15.7. Each engine ran in three new JVMs on
each of the three VMs of the large programs below, and the table shows the median of the VMs. A
lower time is better. "n/a" means that the engine cannot run that workload. To run the comparison
again, use `./gradlew compareEngines`.

### Large programs

| Program | Rocksteady | Rhino | Nashorn |
| --- | ---: | ---: | ---: |
| [Richards](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/richards.js) | 0.82 ms | 1.76 ms | 0.28 ms |
| [DeltaBlue](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/deltablue.js) | 1.68 ms | 3.15 ms | 0.42 ms |
| [RayTrace](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/raytrace.js) | 11 ms | 29 ms | 2.31 ms |
| [NavierStokes](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/navier-stokes.js) | 19 ms | 58 ms | 20 ms |
| [Crypto](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/crypto.js) | 21 ms | 59 ms | 15 ms |
| [Splay](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/splay.js) | 0.67 ms | 0.87 ms | 0.39 ms |
| [EarleyBoyer](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/earley-boyer.js) | 30 ms | 49 ms | 24 ms |
| [RegExp](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/regexp.js) | 115 ms | 180 ms | 44 ms |
| [Box2D](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/box2d.js) | 143 ms | 560 ms | 99 ms |
| [CodeLoad](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/code-load.js) | 5.99 ms | 8.10 ms | 79 ms |
| [Gameboy](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/gbemu-part1.js) | 312 ms | 510 ms | 99 ms |
| [PdfJS](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/pdfjs.js) | 124 ms | 527 ms | 195 ms |
| [Mandreel](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/mandreel.js) | 1,076 ms | n/a | 814 ms |
| [zlib](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/zlib.js) | 28,695 ms | n/a | 10,836 ms |
| [Typescript](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/typescript.js) | 1,706 ms | 5,859 ms | 2,030 ms |
| [Acorn](https://github.com/acornjs/acorn/tree/5.7.4) | 62 ms | 131 ms | 132 ms |
| [Esprima](https://github.com/jquery/esprima/tree/4.0.1) | 104 ms | 175 ms | 57 ms |
| [marked](https://github.com/markedjs/marked/tree/v0.8.2) | 94 ms | 169 ms | 345 ms |

The table shows the median time for one iteration of each program after warmup. The programs
are the [Octane](https://github.com/chromium/octane) benchmarks,
[Acorn](https://github.com/acornjs/acorn), [Esprima](https://github.com/jquery/esprima) and
[marked](https://github.com/markedjs/marked). Acorn and Esprima parse their own source, and marked
renders the [CommonMark spec](https://github.com/commonmark/commonmark-spec/blob/0.30/spec.txt).
Each link in the table goes to the version that the comparison uses. Each engine ran in three new
JVMs on each of three Compute Engine `c4-standard-8` VMs with Linux (four Intel Xeon Platinum 8581C
cores, one thread for each core). The speed of these VMs changes, so the table shows the median of
the three VMs. A lower time is better.

"n/a" means that the engine cannot run that program.

To run the comparison again, use `./gradlew compareScripts`, or `tools/bench-gcp` to run it on a
new spot VM.

## License

[MIT](LICENSE)
