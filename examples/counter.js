function counter(n) {
  return function () { n = n + 1; return n; };
}
const next = counter(40);
print(next());
print(next());
next();
