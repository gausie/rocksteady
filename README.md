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
| Recursive calls (`fib(24)`) | 0.77 ms | 0.53 ms | 0.31 ms |
| Recursive tree walk | 0.55 ms | 0.55 ms | 0.14 ms |
| Arithmetic loop | 21.9 ms | 21.8 ms | 21.9 ms |
| Small helper calls | 1.87 ms | 1.23 ms | 0.41 ms |
| Object allocation | 0.37 ms | 3.89 ms | 0.49 ms |
| String building | 0.70 ms | 0.58 ms | 0.46 ms |
| JSON round trip | 0.64 ms | 0.56 ms | 0.65 ms |
| Array sort | 2.08 ms | 1.99 ms | 1.51 ms |
| Calls into Java | 1.46 ms | 1.19 ms | 240 ms |
| `try`/`catch` in a loop | 6.40 ms | 14.2 ms | 2.88 ms |
| Generators | 5.46 ms | 10.5 ms | n/a |
| `async`/`await` chain | 1.71 ms | n/a | n/a |
| Cold start | 308 ms | 360 ms | 732 ms |

The table shows the median time for one run of each workload
([ES5](src/test/compare/workloads.js), [later syntax](src/test/compare/workloads-es2017.js)) after
warmup. The other engines are Rhino 1.9.3 and Nashorn 15.7. Each engine ran in three new JVMs on
an Apple M5 Pro. A lower time is better. "n/a" means that the engine cannot run that workload. To
run the comparison again, use `./gradlew compareEngines`.

Rocksteady compiles each function to JVM bytecode on its first call. On the small workloads in
the table, its speed is near the speed of Rhino in compiled mode.

### Large programs

| Program | Rocksteady | Rhino | Nashorn |
| --- | ---: | ---: | ---: |
| [Richards](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/richards.js) | 1.38 ms | 1.72 ms | 0.28 ms |
| [DeltaBlue](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/deltablue.js) | 2.60 ms | 3.02 ms | 0.48 ms |
| [RayTrace](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/raytrace.js) | 23 ms | 26 ms | 2.28 ms |
| [NavierStokes](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/navier-stokes.js) | 29 ms | 59 ms | 21 ms |
| [Crypto](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/crypto.js) | 25 ms | 38 ms | 13 ms |
| [Splay](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/splay.js) | 0.70 ms | 0.96 ms | 0.30 ms |
| [EarleyBoyer](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/earley-boyer.js) | 58 ms | 49 ms | 101 ms |
| [RegExp](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/regexp.js) | 120 ms | 170 ms | 45 ms |
| [Box2D](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/box2d.js) | 221 ms | 568 ms | 86 ms |
| [CodeLoad](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/code-load.js) | 7.31 ms | 7.44 ms | 73 ms |
| [Gameboy](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/gbemu-part1.js) | 291 ms | 480 ms | 98 ms |
| [PdfJS](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/pdfjs.js) | 252 ms | 522 ms | 203 ms |
| [Mandreel](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/mandreel.js) | 3,082 ms | n/a | 853 ms |
| [zlib](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/zlib.js) | 29,186 ms | n/a | 10,615 ms |
| [Typescript](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/typescript.js) | 2,768 ms | 5,716 ms | 1,977 ms |
| [Acorn](https://github.com/acornjs/acorn/tree/5.7.4) | 127 ms | 130 ms | 60 ms |
| [Esprima](https://github.com/jquery/esprima/tree/4.0.1) | 225 ms | 157 ms | 40 ms |
| [marked](https://github.com/markedjs/marked/tree/v0.8.2) | 97 ms | 158 ms | 362 ms |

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
