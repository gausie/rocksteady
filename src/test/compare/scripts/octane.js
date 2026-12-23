// Runs one Octane suite as base.js does, without its timing. Each benchmark is set up once, an
// iteration runs every benchmark of the suite once, and teardown runs at the end. The suites
// check their own output, in the run or the teardown, and throw if it is wrong.
var bench_suite;

function bench_setup(name) {
  var suites = BenchmarkSuite.suites;
  for (var i = 0; i < suites.length; i++) if (suites[i].name == name) bench_suite = suites[i];
  BenchmarkSuite.ResetRNG();
  for (var j = 0; j < bench_suite.benchmarks.length; j++) bench_suite.benchmarks[j].Setup();
}

function bench_run() {
  for (var j = 0; j < bench_suite.benchmarks.length; j++) bench_suite.benchmarks[j].run();
  return 'self-checked';
}

function bench_teardown() {
  for (var j = 0; j < bench_suite.benchmarks.length; j++) bench_suite.benchmarks[j].TearDown();
}
