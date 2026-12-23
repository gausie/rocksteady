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
| ES5–ES2015 | 99.4% |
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
| Annex B | 63.4% |
| `Intl` (ECMA-402) | 100% |
| `Temporal` | 100% |

Scripts run in sloppy mode, unless they start with `"use strict"`. Modules and TypeScript always
run in strict mode. Some sloppy-mode features are not complete at this time: the `with` statement,
`arguments` objects that follow changes to parameters, and the Annex B rules for functions in
blocks. To run all code in strict mode, use `Engine.compileStrict` and `Realm.Builder.forceStrict`.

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
the table, its speed is near the speed of Rhino in compiled mode. On large programs, such as the
Octane benchmarks, Rocksteady is at this time between 1.1 and 5 times slower than Rhino. To
compare large programs, use `./gradlew compareScripts`.

## License

[MIT](LICENSE)
