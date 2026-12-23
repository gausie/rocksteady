// Acorn parses its own source.
var bench_input = readInput();

function bench_setup() {}

function bench_run() {
  return bench_tree(acorn.parse(bench_input, { ecmaVersion: 5 }));
}

function bench_teardown() {}
