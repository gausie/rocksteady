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
| Recursive calls (`fib(24)`) | 0.67 ms | 1.57 ms | 0.44 ms |
| Recursive tree walk | 0.65 ms | 1.14 ms | 0.24 ms |
| Arithmetic loop | 10.8 ms | 9.73 ms | 10.9 ms |
| Small helper calls | 2.16 ms | 1.47 ms | 0.37 ms |
| Object allocation | 0.19 ms | 4.66 ms | 0.44 ms |
| String building | 0.67 ms | 1.01 ms | 0.93 ms |
| JSON round trip | 0.72 ms | 0.94 ms | 0.97 ms |
| Array sort | 2.17 ms | 2.53 ms | 1.81 ms |
| Calls into Java | 1.11 ms | 1.13 ms | 379 ms |
| `try`/`catch` in a loop | 4.81 ms | 12.8 ms | 1.28 ms |
| Generators | 6.09 ms | 10.9 ms | n/a |
| `async`/`await` chain | 2.12 ms | n/a | n/a |
| Cold start | 498 ms | 574 ms | 1,305 ms |

The table shows the median time for one run of each workload
([ES5](src/test/compare/workloads.js), [later syntax](src/test/compare/workloads-es2017.js)) after
warmup. The other engines are Rhino 1.9.3 and Nashorn 15.7. Each engine ran in three new JVMs on
the same VM as the large programs below. A lower time is better. "n/a" means that the engine
cannot run that workload. To run the comparison again, use `./gradlew compareEngines`.

### Large programs

| Program | Rocksteady | Rhino | Nashorn |
| --- | ---: | ---: | ---: |
| [Richards](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/richards.js) | 0.99 ms | 1.74 ms | 0.23 ms |
| [DeltaBlue](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/deltablue.js) | 1.99 ms | 2.48 ms | 0.41 ms |
| [RayTrace](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/raytrace.js) | 18 ms | 26 ms | 2.57 ms |
| [NavierStokes](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/navier-stokes.js) | 22 ms | 59 ms | 21 ms |
| [Crypto](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/crypto.js) | 20 ms | 42 ms | 16 ms |
| [Splay](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/splay.js) | 0.71 ms | 0.89 ms | 0.34 ms |
| [EarleyBoyer](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/earley-boyer.js) | 34 ms | 46 ms | 19 ms |
| [RegExp](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/regexp.js) | 112 ms | 174 ms | 45 ms |
| [Box2D](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/box2d.js) | 212 ms | 504 ms | 88 ms |
| [CodeLoad](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/code-load.js) | 5.32 ms | 7.44 ms | 75 ms |
| [Gameboy](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/gbemu-part1.js) | 301 ms | 442 ms | 104 ms |
| [PdfJS](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/pdfjs.js) | 156 ms | 504 ms | 200 ms |
| [Mandreel](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/mandreel.js) | 2,972 ms | n/a | 866 ms |
| [zlib](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/zlib.js) | 28,641 ms | n/a | 10,063 ms |
| [Typescript](https://github.com/chromium/octane/blob/570ad1ccfe86e3eecba0636c8f932ac08edec517/typescript.js) | 2,673 ms | 5,535 ms | 1,839 ms |
| [Acorn](https://github.com/acornjs/acorn/tree/5.7.4) | 82 ms | 122 ms | 199 ms |
| [Esprima](https://github.com/jquery/esprima/tree/4.0.1) | 143 ms | 158 ms | 38 ms |
| [marked](https://github.com/markedjs/marked/tree/v0.8.2) | 92 ms | 172 ms | 322 ms |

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
