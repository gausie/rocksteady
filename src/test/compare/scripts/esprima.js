// Esprima parses its own source.
var bench_input = readInput();

function bench_setup() {}

function bench_run() {
  return bench_tree(esprima.parseScript(bench_input));
}

function bench_teardown() {}
