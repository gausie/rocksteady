# Checking source maps from build tools

Use Node. The script must have access to `typescript`, `esbuild`, `rollup`,
`webpack` and `@jridgewell/trace-mapping`. If these packages are not in this
checkout, set `NODE_PATH`. These packages are optional test tools. The Java
decoder and the usual Gradle checks do not need Node packages.

Build the standalone JAR. Then run these commands from the Rocksteady root
directory:

```sh
./gradlew jar
node tools/source-maps/generate.cjs build/source-maps
java -cp build/libs/rocksteady-0.1.0-preview.jar tools/source-maps/CheckMaps.java build/source-maps
```

The generator writes these files to the directory that you give:

- TypeScript source
- CommonJS output
- Linked maps and inline maps
- A table of expected locations.

Use a directory that contains no other files. The generator replaces
files that have the same names.

For syntax errors, the generator puts an incorrect value in place of a
`throw` operand at the original token. The offsets after it do not change.
The independent reader (`trace-mapping`) gives the original coordinates.
The Java probe checks each generated position in all three execution
modes. It also checks the source name, line and column that each position
maps to.

We tested TypeScript 6.0.3, esbuild 0.21.5, Rollup 4.63.1, webpack
5.114.1 and trace-mapping 0.3.25. The 60 cases include runtime throws,
rejected errors and syntax errors for two branches. Both esbuild and
webpack put the two branches on the same generated line. In the webpack
build without module concatenation, the branches mapped to different TS
files. With module concatenation, the two locations mapped to the caller
in `entry.ts`, at different columns. Diagnostics can recover only the
positions that are in the map.

[ECMA-426](https://tc39.es/ecma426/) specifies the map format.
Rocksteady uses the rule that finds the `sourceMappingURL` comment in the
line comments at the end of the file. This rule does not need a JS parser.
Thus, the lookup also operates for syntax errors. The
host controls access to the maps. The host can also format or keep the
generated frames separately.
