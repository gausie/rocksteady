// Generate real TypeScript, esbuild, Rollup and webpack maps. The independent
// trace-mapping reader supplies original positions for the generated tokens.
const { join, resolve, basename } = require("node:path");
const fs = require("node:fs");
const ts = require("typescript");
const esbuild = require("esbuild");
const { rollup } = require("rollup");
const webpack = require("webpack");
const { TraceMap, originalPositionFor } = require("@jridgewell/trace-mapping");
const assert = require("node:assert/strict");

fs.mkdirSync(resolve(process.argv[2]), { recursive: true });
const dir = fs.realpathSync(process.argv[2]);
const file = (name) => join(dir, name);
const put = (name, text) => fs.writeFileSync(file(name), text);
const read = (name) => fs.readFileSync(file(name), "utf8");

function fn(side) {
  return [
    "export function " + side + "(mode: string) {",
    '  if (mode === "reject") return Promise.reject(new Error("reject-' +
      side +
      '"));',
    '  throw "runtime-' + side + '";',
    "}",
    "",
  ].join("\n");
}

const main =
  "export function main(side: string, mode: string) {\n" +
  '  return side === "left" ? left(mode) : right(mode);\n}\n';
put("left.ts", fn("left"));
put("right.ts", fn("right"));
put(
  "entry.ts",
  'import {left} from "./left";\nimport {right} from "./right";\n' + main,
);
put("one.ts", fn("left") + fn("right") + main);

function typescript(text, name, commonJS) {
  const js = ts.transpileModule(text, {
    fileName: name,
    compilerOptions: {
      sourceMap: true,
      inlineSources: true,
      target: ts.ScriptTarget.ES2020,
      module: commonJS ? ts.ModuleKind.CommonJS : ts.ModuleKind.ESNext,
    },
  });
  const map = JSON.parse(js.sourceMapText);
  map.sources = [name];
  return { code: js.outputText.split("//# sourceMappingURL=")[0], map };
}

async function build() {
  const single = typescript(read("one.ts"), "one.ts", true);
  put("typescript.js", single.code);
  put("typescript.js.map", JSON.stringify(single.map));

  esbuild.buildSync({
    entryPoints: [file("entry.ts")],
    bundle: true,
    format: "cjs",
    minify: true,
    target: "es2020",
    sourcemap: "external",
    outfile: file("esbuild.js"),
  });

  const bundle = await rollup({
    input: file("entry.ts"),
    plugins: [
      {
        name: "local-typescript",
        resolveId(id) {
          if (id.startsWith(".")) return file(id + ".ts");
        },
        transform(text, id) {
          return typescript(text, basename(id), false);
        },
      },
    ],
  });
  await bundle.write({
    file: file("rollup.js"),
    format: "cjs",
    sourcemap: true,
  });
  await bundle.close();

  // Use the same TS transform in webpack. Resolve typescript relative to the probe.
  put(
    "loader.cjs",
    "const ts = require(" +
      JSON.stringify(require.resolve("typescript")) +
      ");\n" +
      typescript.toString() +
      "\nmodule.exports = function(source) {\n" +
      "const js = typescript(source,this.resourcePath,false);\n" +
      "this.callback(null,js.code,js.map);\n};\n",
  );
  for (const concatenateModules of [false, true]) {
    const filename = concatenateModules ? "concatenated.js" : "webpack.js";
    await new Promise((ok, fail) =>
      webpack(
        {
          context: dir,
          mode: "production",
          entry: "./entry.ts",
          target: "node",
          output: {
            path: dir,
            filename,
            library: { type: "commonjs2" },
            uniqueName: "checks",
          },
          optimization: { concatenateModules },
          devtool: "source-map",
          resolve: { extensions: [".ts"] },
          module: { rules: [{ test: /\.ts$/, loader: file("loader.cjs") }] },
        },
        (err, stats) =>
          err || stats.hasErrors()
            ? fail(err || new Error(stats.toString()))
            : ok(),
      ),
    );
  }
}

function position(code, needle) {
  const i = code.indexOf(needle);
  assert.ok(i >= 0, needle);
  const lines = code.slice(0, i).split("\n");
  return { line: lines.length, column: lines.at(-1).length };
}

function cases(tool) {
  const js = read(tool + ".js")
    .split("//# sourceMappingURL=")[0]
    .trimEnd();
  const raw = read(tool + ".js.map");
  const map = new TraceMap(raw);
  const tests = [];
  for (const inline of [false, true]) {
    const name = tool + (inline ? "-inline" : "");
    const url = inline
      ? "data:application/json;charset=utf-8;base64," +
        Buffer.from(raw).toString("base64")
      : tool + ".js.map";
    const save = (name, code) =>
      put(name + ".js", code + "\n//# sourceMappingURL=" + url + "\n");
    save(name, js);
    for (const side of ["left", "right"]) {
      for (const type of ["runtime", "reject", "syntax"]) {
        const literal = '"runtime-' + side + '"';
        const syntax = type === "syntax";
        const run = syntax ? name + "-invalid-" + side : name;
        const needle = syntax
          ? literal
          : type === "reject"
            ? '("reject-' + side + '"'
            : js.match(new RegExp("throw\\s*" + literal))?.[0];
        assert.ok(needle, tool + " " + side + " " + type);
        const gen = position(js, needle);
        if (syntax) save(run, js.replace(literal, ";".padEnd(literal.length)));
        const loc = originalPositionFor(map, gen);
        assert.ok(loc.source, tool + " " + side + " " + type);
        let expected = tool === "typescript" ? "one.ts" : side + ".ts";
        if (tool === "concatenated") {
          // Webpack may move the throw to an inlined call site in entry.ts.
          expected = basename(loc.source);
        } else {
          assert.equal(
            basename(loc.source),
            expected,
            tool + " " + side + " " + type,
          );
          assert.equal(
            loc.line,
            (tool === "typescript" && side === "right" ? 4 : 0) +
              (type === "reject" ? 2 : 3),
          );
        }
        tests.push(
          [
            run + ".js",
            side,
            type,
            gen.line,
            gen.column + 1,
            expected,
            loc.line,
            loc.column + 1,
          ].join("\t"),
        );
      }
    }
  }
  if (tool === "esbuild" || tool === "webpack") {
    const a = tests[0].split("\t"),
      b = tests[3].split("\t");
    assert.equal(a[3], b[3]);
    assert.notEqual(a[4], b[4]);
  }
  return tests;
}
build()
  .then(() => {
    const tools = [
      "typescript",
      "esbuild",
      "rollup",
      "webpack",
      "concatenated",
    ];
    const rows = tools.flatMap(cases);
    console.log(
      ts.version,
      esbuild.version,
      require("rollup").VERSION,
      webpack.version,
    );
    put("locations.tsv", rows.join("\n") + "\n");
  })
  .catch((e) => {
    console.error(e);
    process.exitCode = 1;
  });
