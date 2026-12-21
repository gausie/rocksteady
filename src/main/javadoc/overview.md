# Rocksteady

Rocksteady runs JavaScript and TypeScript on the JVM. It compiles guest code to JVM bytecode, has
no dependencies beyond Java 25, and gives the host explicit control over what scripts can reach.

```java
var realm = new Realm();
realm.function("log", (context, args) -> {
    System.out.println(Engine.display(args.get(0)));
    return Engine.UNDEFINED;
});
realm.run(Engine.compile("log([1, 2, 3].map(n => n * 2).join())")); // prints 2,4,6
```

Start with [ie.gaus.rocksteady.Realm] and [ie.gaus.rocksteady.Engine], then
[ie.gaus.rocksteady.nativeapi] for exposing Java objects to scripts.

## Installing

Most applications need one dependency:

```groovy
dependencies {
    implementation 'ie.gaus:rocksteady:VERSION'
}
```

`rocksteady` is the complete engine, including `Intl` and `Temporal`. To leave those out, depend
on components instead. Pick one row; do not combine the complete engine with components.

| Features | Declare |
| --- | --- |
| Complete engine | `rocksteady` |
| Core language only | `rocksteady-core` |
| Core and `Intl` | `rocksteady-intl` |
| Core and `Temporal` | `rocksteady-temporal` |
| Core, `Intl` and `Temporal` | `rocksteady-intl` and `rocksteady-temporal` |

Without `Intl`, the `Intl` object is absent and locale-sensitive methods such as
`toLocaleString` and `localeCompare` behave the same in every locale, ignoring locale options.
Without `Temporal`, the `Temporal` object is absent. The optional
[ie.gaus.rocksteady.bindings] annotation processor is a separate, compile-only dependency.

On the module path, require `ie.gaus.rocksteady` for the complete engine, or
`ie.gaus.rocksteady.core` for components; optional components are found through
`ServiceLoader`.

## What runs

- **Strict mode only.** All code runs as strict-mode JavaScript, including scripts, `eval` and
  `new Function`, whether or not it says `"use strict"`. Sloppy-mode features such as `with` are
  rejected.
- **TypeScript without a toolchain.** Erasable TypeScript runs directly: types are removed, not
  checked. Enums, namespaces with runtime code, parameter properties, decorators and TSX are not
  supported.
- **ES modules and, optionally, CommonJS.** Modules come only from a
  [ie.gaus.rocksteady.ModuleResolver] you configure. There is no `node_modules` lookup and no
  Node.js API.
- **No ambient host access.** Scripts see the standard library and whatever you register. There
  is no file, network or Java access unless you provide it.

## Threads

A [ie.gaus.rocksteady.Realm] belongs to the thread that created it. Compiled code, module caches
and native definitions are immutable and can be shared, so the usual pattern is one realm per
request or per thread, all sharing compiled code.

## Limits

Each call into a realm runs under a step budget, and a host can stop a running script with
[ie.gaus.rocksteady.Realm.Builder#interruptWhen]. These limits do not bound memory or time spent
in Java callbacks. Rocksteady is designed for trusted scripts; to run untrusted code, use a
separate process with operating-system limits.
