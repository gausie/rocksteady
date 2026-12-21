// Workloads that need syntax after ES5. EngineComparison loads each section on its own, so an
// engine that cannot parse one shows n/a for that workload only. A workload may return a promise.

// @workload generators
function* range(n) {
  for (var i = 0; i < n; i++) yield i;
}

function bench_generators() {
  var t = 0;
  for (var k = 0; k < 10; k++) for (var v of range(10000)) t += v % 7;
  return t;
}

// @workload async
async function step(x) {
  return (x * 3 + 1) % 1009;
}

async function chain(n) {
  var s = 0;
  for (var i = 0; i < n; i++) s = await step(s);
  return s;
}

function bench_async() {
  return chain(20000);
}
