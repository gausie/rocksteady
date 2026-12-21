<p align="center"><img src="docs/rocksteady.png" alt="Rocksteady" width="200"></p>

# Rocksteady

Rocksteady is a JavaScript and TypeScript engine for Java 25. It has no dependencies, runs
strict-mode ES2025 with `Intl` and `Temporal`, and scripts can only reach the Java you choose to
expose.

- Runs erasable TypeScript directly, with no build step.
- ES modules, plus optional CommonJS, loaded only through a resolver you configure.
- Expose Java functions and classes with a small builder API, or generate the bindings from
  annotations.
- Step budgets and interrupts for scripts that run too long.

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

The [API reference](https://gausie.github.io/rocksteady/) covers realms, modules, limits and
the native API in full.

## Compliance

Rocksteady is tested against [Test262](https://github.com/tc39/test262), the official ECMAScript
conformance suite. A test counts as passing only if it passes in every mode it runs in.

| Edition | All tests | Strict-mode tests |
| --- | ---: | ---: |
| ES5–ES2015 | 95.9% | 99.6% |
| ES2016 | 100% | 100% |
| ES2017 | 98.6% | 100% |
| ES2018 | 99.0% | 100% |
| ES2019 | 100% | 100% |
| ES2020 | 92.6% | 98.7% |
| ES2021 | 100% | 100% |
| ES2022 | 99.9% | 100% |
| ES2023 | 97.5% | 100% |
| ES2024 | 100% | 100% |
| ES2025 | 99.5% | 100% |
| Annex B | 39.7% | 100% |
| `Intl` (ECMA-402) | 100% | 100% |
| `Temporal` | 100% | 100% |

Code always runs in strict mode, so sloppy-mode features are deliberately unsupported. The
strict-mode column counts only tests that run in strict mode or as modules.

## Performance

| Workload | Rocksteady | Rhino | Rhino (interpreted) | Nashorn |
| --- | ---: | ---: | ---: | ---: |
| Recursive calls (`fib(24)`) | 1.19 ms | 0.50 ms | 19.1 ms | 0.31 ms |
| Recursive tree walk | 0.74 ms | 0.56 ms | 4.83 ms | 0.14 ms |
| Arithmetic loop | 22.0 ms | 21.9 ms | 66.6 ms | 22.2 ms |
| Object allocation | 0.39 ms | 3.85 ms | 11.9 ms | 0.54 ms |
| String building | 0.77 ms | 0.58 ms | 1.28 ms | 0.46 ms |
| JSON round trip | 0.65 ms | 0.55 ms | 0.74 ms | 0.66 ms |
| Array sort | 1.98 ms | 2.10 ms | 8.29 ms | 1.54 ms |
| Calls into Java | 1.92 ms | 1.21 ms | 7.87 ms | 238 ms |
| `try`/`catch` in a loop | 7.45 ms | 14.8 ms | 51.6 ms | 2.93 ms |
| Generators | 5.95 ms | 10.1 ms | 21.7 ms | n/a |
| `async`/`await` chain | 1.82 ms | n/a | n/a | n/a |
| Cold start | 278 ms | 343 ms | 389 ms | 716 ms |

Median time per run of each workload ([ES5](src/test/compare/workloads.js),
[later syntax](src/test/compare/workloads-es2017.js)) after warmup, against Rhino 1.9.3 and
Nashorn 15.7, over three fresh JVMs per engine on an Apple M5 Pro. Lower is better; n/a means the
engine can't run that workload. Rerun with `./gradlew compareEngines`.

Every function is compiled to JVM bytecode on its first call, so Rocksteady is in the same range as
Rhino's compiled mode on most code. Tight recursion is still about twice as slow, because every
call is charged against the step budget exactly.

## License

[MIT](LICENSE)
