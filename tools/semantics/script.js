"use strict";
(() => {
  const value = {};
  const checks = {};
  checks.strictReceiver = (function () { return this; })() === undefined;
  checks.dynamicStrictReceiver = Function('"use strict";return this;')() === undefined;
  eval('var evalOnly = 42;');
  checks.evalIsolation = typeof evalOnly;
  checks.unmappedArguments = (function (n) { n = 2; return arguments[0]; })(1);
  checks.localBinding = (function () { const undefined = 5; return undefined; })();
  try {
    const generator = 1;
    generator = 2;
  } catch (e) {
    checks.constAssignment = e instanceof TypeError;
  }

  let reads = 0;
  const exports = {
    n: 40,
    get main() {
      reads++;
      return new Proxy(function (x) { return this.n + x; }, {
        apply(fn, receiver, args) { return Reflect.apply(fn, receiver, args); }
      });
    }
  };
  checks.receiverAndGetter = [exports.main(2), reads];

  let coerced = 0;
  const thrown = {toString() { coerced++; return "changed"; }};
  try { throw thrown; } catch (caught) {
    checks.throwIdentity = [caught === thrown, coerced];
  }
  const descriptor = Object.freeze({amount: 42});
  try { descriptor.amount = 5; } catch (e) {
    checks.writeFailure = [e instanceof TypeError, descriptor.amount];
  }
  let calls = 0;
  checks.nullish = [null?.unused(calls++) ?? "none", calls, 0 ?? 5, false ?? 6];
  const data = JSON.parse('{"__proto__":{"x":2},"12":"a","1":"b","n":[] }');
  checks.keys = [Object.keys(data), data.__proto__.x, Object.getPrototypeOf(data) === Object.prototype];

  const callbacks = [];
  for (let i = 0; i < 3; i++) callbacks.push(() => ++i);
  checks.capture = [callbacks.map(f => f()), callbacks.map(f => f())];
  const sparse = [, 1, , 3];
  const result = sparse.map((n, k) => { if (k === 1) sparse[2] = 2; return n * 3; });
  checks.sparse = [result.length, Object.keys(result), result];
  class Account {
    #balance = 40;
    get amount() { return this.#balance; }
    credit(delta) { this.#balance += delta; }
  }
  class Specific extends Account { get amount() { return super.amount + 1; } }
  const instance = new Specific();
  instance.credit(1);
  checks.privateState = instance.amount;
  const memo = new WeakMap([[value, instance]]);
  checks.identity = [memo.get(value) === instance, memo.has({}), new Set([NaN, NaN, -0, 0]).size];
  const trail = [];
  function* events() {
    try { yield 1; yield 2; } finally { trail.push("closed"); }
  }
  for (const event of events()) { trail.push(event); break; }
  checks.cleanup = trail;
  checks.numbers = [String(9007199254740997n - 3n), Object.is(-0, 0), 0.1 + 0.2];
  checks.unicode = ["A😀B".length, Array.from("A😀B").length, /\p{Letter}+/u.test("ñ")];
  const enumerable = [];
  const keys = new Proxy({2: 3, x: 4}, {
    ownKeys(target) { enumerable.push("keys"); return Reflect.ownKeys(target); },
    getOwnPropertyDescriptor(target, key) {
      enumerable.push("descriptor " + key);
      return Reflect.getOwnPropertyDescriptor(target, key);
    },
    get(target, key, receiver) {
      enumerable.push("get " + key);
      return Reflect.get(target, key, receiver);
    }
  });
  checks.enumeration = [Object.entries(keys), enumerable];
  const dispatch = [];
  const nestedReason = {};
  try {
    [1].map(() => {
      try { throw nestedReason; } finally { dispatch.push("finally"); }
    });
  } catch (e) { dispatch.push(e === nestedReason); }
  checks.callbackFailure = dispatch;
  const thenable = [];
  const pending = Promise.resolve({
    get then() {
      thenable.push("getter");
      return resolve => { thenable.push("resolve"); resolve(42); };
    }
  });
  thenable.push("synchronous");
  pending.then(n => thenable.push(n));
  const order = [];
  const rejected = Promise.reject("handled");
  Promise.resolve().then(() => order.push("job"));
  function nested(f) { f(); }
  nested(() => order.push("filter"));
  order.push("outer");
  rejected.catch(() => order.push("caught"));
  pending.then(() => {
    checks.jobs = order;
    checks.thenable = thenable;
    recordResult(JSON.stringify({script: checks}));
  });
})();
