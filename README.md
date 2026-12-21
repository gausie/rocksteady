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

| Workload | Rocksteady | Rhino | Nashorn |
| --- | ---: | ---: | ---: |
| Recursive calls (`fib(24)`) | 11.5 ms | 0.50 ms | 0.31 ms |
| Arithmetic loop | 127 ms | 22.4 ms | 22.5 ms |
| Object allocation | 12.4 ms | 4.05 ms | 0.55 ms |
| String building | 2.57 ms | 0.54 ms | 0.44 ms |
| JSON round trip | 1.12 ms | 0.55 ms | 0.64 ms |
| Array sort | 8.38 ms | 2.30 ms | 1.55 ms |
| Calls into Java | 9.30 ms | 0.93 ms | 230 ms |
| Cold start | 307 ms | 269 ms | 710 ms |

Median time per run of [each workload](src/test/compare/workloads.js) after warmup, against Rhino
1.9.3 (compiled mode) and Nashorn 15.7, over three fresh JVMs per engine on an Apple M5 Pro.
Lower is better. Rerun with `./gradlew compareEngines`.

Rhino and Nashorn are faster on general code today; Rocksteady has so far prioritised standards
coverage and host isolation over raw speed.

## License

[MIT](LICENSE)
