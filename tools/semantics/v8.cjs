const fs = require("node:fs");
const vm = require("node:vm");
globalThis.recordResult = value => console.log(value);
vm.runInThisContext(fs.readFileSync(__dirname + "/script.js", "utf8"), {filename: "script.js"});
import("./entry.mjs").catch(e => {
  console.error(e);
  process.exitCode = 1;
});
