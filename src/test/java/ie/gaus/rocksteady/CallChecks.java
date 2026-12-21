package ie.gaus.rocksteady;

import static ie.gaus.rocksteady.Checks.eq;
import static ie.gaus.rocksteady.Checks.fails;

/** Completed activations may be reused only after all observable state has been cleared. */
final class CallChecks {
  static void run() {
    for (ExecutionMode mode : ExecutionMode.values()) {
      var realm = Realm.builder().budget(10000).execution(mode).build();
      // A call site can alternate between completing in the current frame and
      // suspending it for a guest accessor, constructor or function.
      eq(
          "cgfs!7",
          realm.run(
              Engine.compile(
                  """
          (function() {
            let trace="";
            function Box(){trace+="c";}
            function invoke(o, fn) { o.value = fn(o.value); return o.value; }
            const b=new Box();
            Object.defineProperty(b, "value", {
              get(){trace+="g";return 4;},
              set(x){trace+="s";if (x===5) throw 1;}
            });
            const a={value:-7};
            invoke(a, Math.abs);
            try { invoke(b, x=>{trace+="f";return x+1;}); } catch (e) {trace+="!";}
            return trace+invoke(a, Math.abs);
          })();
          """)));
      eq(
          "6,10",
          realm.run(
              Engine.compile(
                  """
          function sum(x, i, a) {return x ? [0,x-1,x-1].map(sum)[1]+a[i] : 0;}
          [3,4].map(sum).join(",");
          """)));
      eq(
          "5,7,9",
          realm.run(
              Engine.compile(
                  """
          [1,2,3].map(function (v,i,a) {return this.n+a[i]+i;},{n:4}).join(",");
          """)));
      eq(
          "3:0:4,3:1:5",
          realm.run(
              Engine.compile(
                  """
          [4,5].map(function (v) {
            return arguments.length+":"+arguments[1]+":"+arguments[2][arguments[1]];
          }).join(",");
          """)));
      eq(
          "4,5",
          realm.run(
              Engine.compile(
                  """
          [4,5].map(x => () => x).map(read => read()).join(",");
          """)));
      eq(
          "6,4",
          realm.run(
              Engine.compile(
                  """
          new Uint8Array([3,2]).map(x => x*2).join(",");
          """)));
      fails(
          "ReferenceError",
          () ->
              realm.run(
                  Engine.compile(
                      """
          [1,2,3].map((x,i) => { if (i===2) return y; let y = x; return y; });
          """)));
      eq("1,2,", realm.run(Engine.compile("[1,2,3].map(x => {if(x<3)return x;}).join(',')")));
      eq(
          "undefined:3,undefined:2,undefined:1",
          realm.run(
              Engine.compile(
                  """
                  [3,2,1].map(function (x) {
                    var x;
                    const prior = typeof seen;
                    if (x !== 1) var seen = x;
                    return prior + ":" + x;
                  }).join(",");
                  """)));
      eq(
          176d,
          realm.run(
              Engine.compile(
                  """
                  [,1,,4,2].reduce(function (total, value, index) {
                    if (this !== undefined || scratch !== undefined) throw "stale";
                    var scratch = total * 10 + value;
                    return scratch + index;
                  });
                  """)));
      eq(
          "4:0:1,4:1:2,4:2:3",
          realm.run(
              Engine.compile(
                  """
                  [1,2,3].reduce(function (total, value, index) {
                    return total.concat(arguments.length + ":" + index + ":" + arguments[3][index]);
                  }, []).join(",");
                  """)));
      var hoisted =
          realm.run(
              Engine.compile(
                  """
                  (function (x) {
                    if (x) { var value = x; }
                    return typeof value + ":" + typeof missing;
                  })
                  """));
      eq("number:undefined", realm.call(hoisted, 42));
      eq("undefined:undefined", realm.call(hoisted, 0));
      fails(
          "ReferenceError",
          () -> realm.run(Engine.compile("(function () {return typeof x; let x;})()")));
      eq(
          "1,2,3",
          realm.run(
              Engine.compile(
                  "[1,2,3].map(x => { var saved = x; return () => saved; }).map(f => f()).join()")));
      var proxy =
          realm.run(
              Engine.compile(
                  """
          new Proxy((x, y) => x + y, {
            apply(target, receiver, args) {
              if (receiver !== undefined) throw new Error("Unexpected receiver");
              return 1 + target(...args);
            }
          })
          """));
      eq(true, realm.nativeContext().isCallable(proxy));
      eq(42d, realm.call(proxy, 20, 21));
      eq(4d, realm.nativeContext().call(proxy, 1, 2));
      fails("TypeError", () -> new Realm().call(proxy, 1, 2));
      var revoked =
          realm.run(
              Engine.compile(
                  """
          (() => {const pair = Proxy.revocable(() => 1, {}); pair.revoke(); return pair.proxy;})()
          """));
      fails("TypeError", () -> realm.nativeContext().call(revoked));
      var plain = realm.run(Engine.compile("new Proxy({}, {})"));
      eq(false, realm.nativeContext().isCallable(plain));
      fails("TypeError", () -> realm.call(plain));
      Object left = realm.run(Engine.compile("[11,12];"));
      Object right = realm.run(Engine.compile("[21,22];"));
      Object read = realm.run(Engine.compile("(function(a,i){return a[i];});"));
      for (int i = 0; i < 100; i++) eq(11d, realm.call(read, left, 0));
      realm.function("nested", (context, args) -> realm.call(read, right, 0));
      Object getter =
          realm.run(Engine.compile("({get x(){return nested();},get bad(){throw 7;}});"));
      eq(21d, realm.call(read, getter, "x"));
      eq(
          12d,
          realm.call(read, left, new ReentrantNumber(() -> eq(21d, realm.call(read, right, 0)))));
      fails("Throw", () -> realm.call(read, getter, "bad"));
      eq(22d, realm.call(read, right, 1));
      eq(Engine.UNDEFINED, realm.call(read, left));
      eq(11d, realm.call(read, left, 0, true));
      eq(12d, realm.call(read, new Object[] {left, 1}));
      var foreign = new Realm();
      fails("TypeError", () -> foreign.call(read, left, 1));
      try {
        realm.call(read, foreign.run(Engine.compile("[9];")), 0);
        throw new AssertionError("Accepted a foreign argument");
      } catch (IllegalArgumentException expected) {
      }
      eq(22d, realm.call(read, right, 1));
      Object test =
          realm.run(
              Engine.compile("(function(x){if(x===0)return y;let y=x;if(x!==null)return y;});"));
      for (int i = 1; i <= 100; i++) eq((double) i, realm.call(test, i));
      eq(Engine.UNDEFINED, realm.call(test, (Object) null));
      fails("ReferenceError", () -> realm.call(test, 0));
      eq(3d, realm.call(test, 3));
      Object identity = realm.run(Engine.compile("(function(x,y){return y;});"));
      for (int i = 0; i < 90; i++) eq(2d, realm.call(identity, left, 2));
      long calls = realm.diagnostics().get("compiledCalls");
      eq(1d, realm.call(identity, 2, 1));
      eq(
          calls + (mode == ExecutionMode.BASELINE ? 0 : 1),
          realm.diagnostics().get("compiledCalls"));
      eq(left, realm.call(identity, right, left));
      Object args = realm.run(Engine.compile("(function(x,y){return arguments;});"));
      for (int i = 0; i < 75; i++) realm.call(args, 1, 2);
      Object prior = realm.call(args, 3, 4);
      eq(3d, realm.call(read, prior, 0));
      eq(9d, realm.call(read, realm.call(args, 9, 10), 0));
      eq(3d, realm.call(read, prior, 0));
    }
    var limited = Realm.builder().budget(100).execution(ExecutionMode.EAGER).build();
    Object work = limited.run(Engine.compile("(function(x){while(x){} return x;});"));
    eq(false, limited.call(work, false));
    fails("Cancelled", () -> limited.call(work, true));
    fails("Cancelled", () -> limited.call(work, false));
  }

  private static final class ReentrantNumber extends Number {
    final Runnable action;

    ReentrantNumber(Runnable action) {
      this.action = action;
    }

    public int intValue() {
      return 1;
    }

    public long longValue() {
      return 1;
    }

    public float floatValue() {
      return 1;
    }

    public double doubleValue() {
      action.run();
      return 1;
    }
  }
}
