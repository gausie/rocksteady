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
| Recursive calls (`fib(24)`) | 0.82 ms | 0.50 ms | 18.9 ms | 0.31 ms |
| Recursive tree walk | 0.65 ms | 0.57 ms | 4.80 ms | 0.14 ms |
| Arithmetic loop | 21.9 ms | 21.9 ms | 66.6 ms | 21.7 ms |
| Object allocation | 0.38 ms | 3.90 ms | 12.1 ms | 0.49 ms |
| String building | 0.78 ms | 0.59 ms | 1.26 ms | 0.46 ms |
| JSON round trip | 0.71 ms | 0.56 ms | 0.74 ms | 0.67 ms |
| Array sort | 1.99 ms | 2.01 ms | 8.28 ms | 1.56 ms |
| Calls into Java | 1.89 ms | 1.17 ms | 7.81 ms | 235 ms |
| `try`/`catch` in a loop | 6.48 ms | 14.3 ms | 51.7 ms | 2.92 ms |
| Generators | 6.35 ms | 10.4 ms | 22.6 ms | n/a |
| `async`/`await` chain | 1.86 ms | n/a | n/a | n/a |
| Cold start | 287 ms | 342 ms | 391 ms | 706 ms |

Median time per run of each workload ([ES5](src/test/compare/workloads.js),
[later syntax](src/test/compare/workloads-es2017.js)) after warmup, against Rhino 1.9.3 and
Nashorn 15.7, over three fresh JVMs per engine on an Apple M5 Pro. Lower is better; n/a means the
engine can't run that workload. Rerun with `./gradlew compareEngines`.

Every function is compiled to JVM bytecode on its first call, so Rocksteady is in the same range as
Rhino's compiled mode on most code. Tight recursion is still about 1.6 times slower: each call checks
its callee and keeps enough of a record for exact budgets and stack traces.

## License

[MIT](LICENSE)
