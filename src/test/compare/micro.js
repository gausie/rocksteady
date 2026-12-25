// Rocksteady-only micro workloads for MicroBench. Each isolates one call shape or built-in
// shortcut that workloads.js does not reach on its own. `price` is a numericFunction supplied by
// the harness, and sq, mix and clamp are called from Java by its host rows.

var words = [];
for (var i = 0; i < 2000; i++) words.push('item' + i);
var nums = [];
var seed = 42;
for (var i = 0; i < 10000; i++) {
  seed = (seed * 1103515245 + 12345) % 2147483648;
  nums.push(seed);
}
var objs = [];
for (var i = 0; i < 10000; i++) objs.push({ k: nums[i] });
var key = '9';

// Array callbacks: the string-test shape with a literal and a variable key, and one that is not.
function bench_strlit() {
  var n = 0;
  for (var k = 0; k < 20; k++) n += words.filter(function (x) { return x.includes('9'); }).length;
  return n;
}
function bench_strvar() {
  var n = 0;
  for (var k = 0; k < 20; k++) n += words.filter(function (x) { return x.includes(key); }).length;
  return n;
}
function bench_strother() {
  var n = 0;
  for (var k = 0; k < 20; k++) n += words.filter(function (x) { return x.length > 5; }).length;
  return n;
}
// Strings: appends in a loop, short keys, and medium strings that the loop reads once.
function bench_strappend() {
  var s = '';
  for (var i = 0; i < 20000; i++) s += String.fromCharCode(97 + i % 26);
  return s.length;
}
function bench_strshort() {
  var o = {}, n = 0;
  for (var i = 0; i < 20000; i++) {
    var k = 'k' + (i % 100);
    o[k] = i;
    n += k.length;
  }
  return n;
}
function bench_strread() {
  var n = 0;
  for (var i = 0; i < 2000; i++) {
    var s = words[i] + ' and ' + words[(i * 7) % 2000] + ' and then a tail of more than forty chars';
    n += s.charCodeAt(s.length - 1) + s.length;
  }
  return n;
}
function bench_reduce() { return nums.reduce(function (a, b) { return a + b % 7; }, 0); }
function bench_map() { return nums.map(function (x) { return x * 2; }).length; }
function bench_foreach() {
  var t = 0;
  nums.forEach(function (x) { t += x % 3; });
  return t;
}

// Comparators: the subtracting shape both ways round, on objects, and a general one.
function bench_sortobj() {
  var a = objs.slice();
  a.sort(function (x, y) { return x.k - y.k; });
  return a[0].k;
}
function bench_sortdesc() {
  var a = nums.slice();
  a.sort(function (x, y) { return y - x; });
  return a[0];
}
function bench_sortcmp() {
  var a = nums.slice();
  a.sort(function (x, y) { return x < y ? -1 : x > y ? 1 : 0; });
  return a[0];
}

// Small helpers: two and three parameters, one calling the other in tail position.
function add(a, b) { return a + b; }
function twice(x) { return add(x, x); }
function bench_helpers2() {
  var s = 0;
  for (var i = 0; i < 100000; i++) s = add(s, twice(i)) % 1000003;
  return s;
}
function add3(a, b, c) { return a + b + c; }
function twice3(x) { return add3(x, x, 0); }
function bench_helpers3() {
  var s = 0;
  for (var i = 0; i < 100000; i++) s = add3(s, twice3(i), 0) % 1000003;
  return s;
}
function bench_add3only() {
  var s = 0;
  for (var i = 0; i < 100000; i++) s = add3(s, i, 1) % 1000003;
  return s;
}

// A non-numeric wrapper that returns another call's result.
function getv(o) { return o.v; }
function wrap(o) { return getv(o); }
var box = { v: 3 };
function bench_wrapper() {
  var s = 0;
  for (var i = 0; i < 100000; i++) s = (s + wrap(box)) % 1000003;
  return s;
}

// A fresh closure per outer iteration, each called a few times.
function bench_inner() {
  var t = 0;
  for (var k = 0; k < 2000; k++) {
    var h = function (a) { return a + 1; };
    for (var i = 0; i < 50; i++) t = h(t) % 1000003;
  }
  return t;
}

// Hot callees with a try, which still needs a frame, and with nine parameters.
function guarded(x) {
  try {
    return x + 1;
  } catch (e) {
    return 0;
  }
}
function bench_trycallee() {
  var s = 0;
  for (var i = 0; i < 100000; i++) s = guarded(s) % 1000003;
  return s;
}
function nine(a, b, c, d, e, f, g, h, j) { return a + b + c + d + e + f + g + h + j; }
function bench_nineparams() {
  var s = 0;
  for (var i = 0; i < 100000; i++) s = nine(s, i, 1, 2, 3, 4, 5, 6, 7) % 1000003;
  return s;
}

// A host numericFunction, from a small function and from the loop itself, and a numeric built-in.
function total(n) { return price(n) * 3; }
function bench_numhost() {
  var t = 0;
  for (var i = 0; i < 100000; i++) t += total(i % 10);
  return t;
}
function bench_numhostdirect() {
  var t = 0;
  for (var i = 0; i < 100000; i++) t += price(i % 10);
  return t;
}
function bench_math() {
  var t = 0;
  for (var i = 0; i < 100000; i++) t += Math.sqrt(i);
  return t;
}

// Sloppy functions that use arguments: with parameters, which the object maps, assigned and only
// read, and a forwarding wrapper with none.
function optional(a, b) {
  if (arguments.length < 2) b = 1;
  return a * b + a;
}
function bench_argsmapped() {
  var s = 0;
  for (var i = 0; i < 100000; i++) s = (s + optional(i, 3) + optional(i)) % 1000003;
  return s;
}
function sum(a, b) {
  var t = a + b;
  for (var k = 2; k < arguments.length; k++) t += arguments[k];
  return t;
}
function bench_argsread() {
  var s = 0;
  for (var i = 0; i < 100000; i++) s = sum(s, i, 1, 2) % 1000003;
  return s;
}
function forward() { return add.apply(null, arguments); }
function bench_argsforward() {
  var s = 0;
  for (var i = 0; i < 100000; i++) s = forward(s, i) % 1000003;
  return s;
}

// Called from Java by the host rows.
function sq(x) { return x * x + 1; }
function mix(x, y) { return x * y + 1; }
function clamp(x) {
  if (x < 3) return 3;
  return x;
}
