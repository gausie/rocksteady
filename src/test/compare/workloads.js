// ES5 workloads shared by every engine in EngineComparison. Each returns a number so the
// harness can check that all engines agree. Workloads that need later syntax are in
// workloads-es2017.js.

function fib(n) {
  return n < 2 ? n : fib(n - 1) + fib(n - 2);
}

function bench_fib() {
  return fib(24);
}

// Recursion over objects and strings rather than numbers. The depth test is not `=== 0`
// because compiled Rhino 1.9.3 gets that wrong when the call passes a number literal.
function makeTree(depth) {
  return depth < 1 ? null : { value: depth, left: makeTree(depth - 1), right: makeTree(depth - 1) };
}

function sumTree(node) {
  return node === null ? 0 : node.value + sumTree(node.left) + sumTree(node.right);
}

function describeTree(node) {
  return node === null ? '.' : '(' + describeTree(node.left) + node.value + describeTree(node.right) + ')';
}

function bench_tree() {
  var tree = makeTree(13);
  return sumTree(tree) + describeTree(tree.left.left.left).length;
}

function bench_loop() {
  var s = 0;
  for (var i = 0; i < 1000000; i++) s = (s + i * i) % 1000003;
  return s;
}

// Small numeric helpers called from a loop.
function add(a, b) {
  return a + b;
}

function twice(x) {
  return add(x, x);
}

function bench_helpers() {
  var s = 0;
  for (var i = 0; i < 100000; i++) s = add(s, twice(i)) % 1000003;
  return s;
}

function bench_objects() {
  var total = 0;
  for (var i = 0; i < 50000; i++) {
    var p = { x: i, y: i * 2, z: { w: i % 7 } };
    total += p.x + p.y + p.z.w;
  }
  return total;
}

function bench_strings() {
  var parts = [];
  for (var i = 0; i < 10000; i++) parts.push('item' + i);
  var joined = parts.join(',');
  return joined.split(',').length + joined.length + joined.indexOf('item9999');
}

function bench_json() {
  var data = [];
  for (var i = 0; i < 1000; i++) data.push({ id: i, name: 'n' + i, tags: ['a', 'b'], ok: i % 2 === 0 });
  var text = JSON.stringify(data);
  return JSON.parse(text).length + text.length;
}

function bench_sort() {
  var a = [];
  var seed = 42;
  for (var i = 0; i < 10000; i++) {
    seed = (seed * 1103515245 + 12345) % 2147483648;
    a.push(seed);
  }
  a.sort(function (x, y) { return x - y; });
  return a[0] + a[a.length - 1] + a[5000];
}

// Calls a Java function supplied by the host.
function bench_host() {
  var t = 0;
  for (var i = 0; i < 100000; i++) t += price(i % 10);
  return t;
}

// Most iterations go through a try with a finally; one in a thousand throws.
function risky(i) {
  if (i % 1000 === 999) throw new Error('bad ' + i);
  return i % 13;
}

function bench_trycatch() {
  var t = 0;
  for (var i = 0; i < 200000; i++) {
    try {
      t += risky(i);
    } catch (e) {
      t -= e.message.length;
    } finally {
      t++;
    }
  }
  return t;
}
