# Checking source maps from build tools

Use Node with `typescript`, `esbuild`, `rollup`, `webpack` and
`@jridgewell/trace-mapping` available to the script. Set `NODE_PATH` if
these packages are installed outside this checkout. They are optional test
tools. The Java decoder and the regular Gradle checks need no Node packages.

Run from the Rocksteady root after building the standalone JAR.

```sh
./gradlew jar
node tools/source-maps/generate.cjs build/source-maps
java -cp build/libs/rocksteady-0.1.0-preview.jar tools/source-maps/CheckMaps.java build/source-maps
```

The generator writes TypeScript source, CommonJS output, linked and inline
maps and a table of expected locations to the supplied directory. Use a
dedicated output directory. It replaces files with the same names.
For syntax errors it corrupts a throw operand at the original token,
leaving subsequent offsets unchanged. The independent reader supplies the
original coordinates. The Java probe checks each generated position and
the resulting source name, line and column in all three execution modes.

We exercised TypeScript 6.0.3, esbuild 0.21.5, Rollup 4.63.1, webpack
5.114.1 and trace-mapping 0.3.25. The 60 cases cover runtime throws,
rejected errors and syntax errors for two branches. Both esbuild and
webpack put the branches on the same generated line. In the webpack
build without module concatenation they mapped to different TS files.
With concatenation enabled both locations mapped to the caller in
`entry.ts`, at different columns. Diagnostics can only recover positions
present in the map.

[ECMA-426](https://tc39.es/ecma426/) specifies the map format.
Rocksteady uses the trailing line comment rule that needs no JS parser,
so lookup still works for syntax errors. The host controls map access
and can format or retain the generated frames separately.
