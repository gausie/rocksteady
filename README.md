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
| Recursive calls (`fib(24)`) | 0.78 ms | 1.58 ms | 0.56 ms |
| Recursive tree walk | 0.77 ms | 1.60 ms | 0.28 ms |
| Arithmetic loop | 13.1 ms | 11.8 ms | 13.2 ms |
| Small helper calls | 1.63 ms | 1.81 ms | 0.48 ms |
| Object allocation | 0.23 ms | 6.17 ms | 0.50 ms |
| String building | 0.70 ms | 1.33 ms | 1.06 ms |
| JSON round trip | 0.86 ms | 1.11 ms | 1.21 ms |
| Array sort | 2.56 ms | 2.97 ms | 2.09 ms |
| Calls into Java | 0.93 ms | 1.08 ms | 469 ms |
| `try`/`catch` in a loop | 5.18 ms | 12.4 ms | 1.81 ms |
| Generators | 7.05 ms | 13.3 ms | n/a |
| `async`/`await` chain | 2.42 ms | n/a | n/a |
| Cold start | 607 ms | 688 ms | 1,587 ms |

The table shows the median time for one run of each workload
([ES5](src/test/compare/workloads.js), [later syntax](src/test/compare/workloads-es2017.js)) after
warmup. The other engines are Rhino 1.9.3 and Nashorn 15.7. Each engine ran in three new JVMs on
the same VM as the large programs below. A lower time is better. "n/a" means that the engine
cannot run that workload. To run the comparison again, use `./gradlew compareEngines`.

Rocksteady compiles each function to JVM bytecode. On the small workloads in the table, it is
faster than Rhino in compiled mode, except on the arithmetic loop.

### Large programs

| Program | Rocksteady | Rhino | Nashorn |
| --- | ---: | ---: | ---: |
| [Richards](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/richards.js) | 1.21 ms | 1.80 ms | 0.37 ms |
| [DeltaBlue](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/deltablue.js) | 2.09 ms | 3.12 ms | 0.42 ms |
| [RayTrace](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/raytrace.js) | 21 ms | 28 ms | 2.43 ms |
| [NavierStokes](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/navier-stokes.js) | 29 ms | 60 ms | 22 ms |
| [Crypto](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/crypto.js) | 26 ms | 63 ms | 17 ms |
| [Splay](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/splay.js) | 0.74 ms | 0.94 ms | 0.31 ms |
| [EarleyBoyer](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/earley-boyer.js) | 39 ms | 52 ms | 19 ms |
| [RegExp](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/regexp.js) | 124 ms | 187 ms | 44 ms |
| [Box2D](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/box2d.js) | 238 ms | 596 ms | 96 ms |
| [CodeLoad](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/code-load.js) | 8.06 ms | 8.72 ms | 77 ms |
| [Gameboy](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/gbemu-part1.js) | 376 ms | 450 ms | 117 ms |
| [PdfJS](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/pdfjs.js) | 270 ms | 557 ms | 230 ms |
| [Mandreel](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/mandreel.js) | 3,585 ms | n/a | 749 ms |
| [zlib](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/zlib.js) | 33,817 ms | n/a | 11,336 ms |
| [Typescript](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/typescript.js) | 2,725 ms | 6,159 ms | 1,833 ms |
| [Acorn](https://github.com/acornjs/acorn/tree/5.7.4) | 95 ms | 130 ms | 211 ms |
| [Esprima](https://github.com/jquery/esprima/tree/4.0.1) | 160 ms | 172 ms | 41 ms |
| [marked](https://github.com/markedjs/marked/tree/v0.8.2) | 101 ms | 180 ms | 383 ms |

The table shows the median time for one iteration of each program after warmup. The programs
are the [Octane](https://github.com/chromium/octane) benchmarks,
[Acorn](https://github.com/acornjs/acorn) and [Esprima](https://github.com/jquery/esprima) when
they parse their own source, and [marked](https://github.com/markedjs/marked) when it renders the
[CommonMark spec](https://github.com/commonmark/commonmark-spec/blob/0.30/spec.txt). Each link in
the table goes to the version that the comparison uses. Each engine ran in three new JVMs on a
Compute Engine `c4-standard-8` VM with Linux (four Intel Xeon Platinum 8581C cores, one thread for
each core). A lower time is better.

Rhino cannot compile the sources of PdfJS, Mandreel and Typescript to JVM classes, so it runs them
in interpreted mode. "n/a" means that the engine cannot run that program: Rhino gives a wrong
checksum for Mandreel, and zlib needs a little-endian typed array, which Rhino does not supply.

To run the comparison again, use `./gradlew compareScripts`, or `tools/bench-gcp` to run it on a
new spot VM.

## License

[MIT](LICENSE)
