# Rocksteady

Rocksteady runs JavaScript and TypeScript on the JVM. It compiles guest code to JVM bytecode. It
has no dependencies other than Java 25. The host has full control of the items that scripts can
get access to.

```java
var realm = new Realm();
realm.function("log", (context, args) -> {
    System.out.println(Engine.display(args.get(0)));
    return Engine.UNDEFINED;
});
realm.run(Engine.compile("log([1, 2, 3].map(n => n * 2).join())")); // prints 2,4,6
```

Start with [ie.gaus.rocksteady.Realm] and [ie.gaus.rocksteady.Engine]. To expose Java objects
to scripts, read [ie.gaus.rocksteady.nativeapi].

## Installing

Most applications need only one dependency:

```groovy
dependencies {
    implementation 'ie.gaus:rocksteady:VERSION'
}
```

`rocksteady` is the complete engine, with `Intl` and `Temporal`. If you do not want those
features, declare components instead. Select one row. Do not use the complete engine together
with components.

| Features | Declare |
| --- | --- |
| Complete engine | `rocksteady` |
| Core language only | `rocksteady-core` |
| Core and `Intl` | `rocksteady-intl` |
| Core and `Temporal` | `rocksteady-temporal` |
| Core, `Intl` and `Temporal` | `rocksteady-intl` and `rocksteady-temporal` |

Without `Intl`, there is no `Intl` object. Methods that use the locale, for example
`toLocaleString` and `localeCompare`, then operate the same in all locales and ignore locale
options. Without `Temporal`, there is no `Temporal` object. The optional
[ie.gaus.rocksteady.bindings] annotation processor is a separate, compile-only dependency.

On the module path, require `ie.gaus.rocksteady` for the complete engine. For components, require
`ie.gaus.rocksteady.core`. `ServiceLoader` finds the optional components.

## What runs

- **Sloppy mode and strict mode.** Scripts, indirect `eval` and `new Function` run in sloppy mode,
  unless the code starts with `"use strict"`. Modules and TypeScript always run in strict mode.
  To keep all code in strict mode, use [ie.gaus.rocksteady.Engine#compileStrict(String)] and
  [ie.gaus.rocksteady.Realm.Builder#forceStrict()]. At this time, `arguments` objects do not
  follow changes to parameters, and functions that a block declares stay in that block.
- **TypeScript without a toolchain.** Erasable TypeScript runs directly. Rocksteady removes the
  types, but it does not check them. Rocksteady does not support these items: enums, namespaces
  with runtime code, parameter properties, decorators and TSX.
- **ES modules and, if you enable it, CommonJS.** Modules come only from a
  [ie.gaus.rocksteady.ModuleResolver] that you configure. Rocksteady does not look in
  `node_modules`, and it has no Node.js API.
- **No host access by default.** Scripts can see the standard library and the items that you
  register. Scripts have no access to files, the network or Java unless you give it.

## Threads

A [ie.gaus.rocksteady.Realm] belongs to the thread that made it. Compiled code, module caches
and native definitions do not change, and many realms can share them. Thus, it is usual to make
one realm for each request or for each thread. All of these realms share the compiled code.

## Limits

Each call into a realm has a step budget. A host can stop a script while it runs, with
[ie.gaus.rocksteady.Realm.Builder#interruptWhen]. These limits do not control memory or the time
in Java callbacks. Rocksteady is for trusted scripts. To run untrusted code, use a separate
process with operating-system limits.
