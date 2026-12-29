package ie.gaus.rocksteady;

import static ie.gaus.rocksteady.Checks.fails;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Completed activations may be reused only after all observable state has been cleared. */
final class CallChecks {
  @ParameterizedTest
  @EnumSource(ExecutionMode.class)
  void callSites(ExecutionMode mode) {
    var realm =
        Realm.builder().stepCounting(StepCounting.EXACT).budget(10000).execution(mode).build();
    // A call site can complete in the current frame at one call, and suspend that frame for a
    // guest accessor, constructor or function at the next call.
    assertThat(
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
        """)))
        .isEqualTo("cgfs!7");
    assertThat(
            realm.run(
                Engine.compile(
                    """
        function sum(x, i, a) {return x ? [0,x-1,x-1].map(sum)[1]+a[i] : 0;}
        [3,4].map(sum).join(",");
        """)))
        .isEqualTo("6,10");
    assertThat(
            realm.run(
                Engine.compile(
                    """
        [1,2,3].map(function (v,i,a) {return this.n+a[i]+i;},{n:4}).join(",");
        """)))
        .isEqualTo("5,7,9");
    assertThat(
            realm.run(
                Engine.compile(
                    """
        [4,5].map(function (v) {
          return arguments.length+":"+arguments[1]+":"+arguments[2][arguments[1]];
        }).join(",");
        """)))
        .isEqualTo("3:0:4,3:1:5");
    assertThat(
            realm.run(
                Engine.compile(
                    """
        [4,5].map(x => () => x).map(read => read()).join(",");
        """)))
        .isEqualTo("4,5");
    assertThat(
            realm.run(
                Engine.compile(
                    """
        new Uint8Array([3,2]).map(x => x*2).join(",");
        """)))
        .isEqualTo("6,4");
    fails(
        "ReferenceError",
        () ->
            realm.run(
                Engine.compile(
                    """
        [1,2,3].map((x,i) => { if (i===2) return y; let y = x; return y; });
        """)));
    assertThat(realm.run(Engine.compile("[1,2,3].map(x => {if(x<3)return x;}).join(',')")))
        .isEqualTo("1,2,");
    assertThat(
            realm.run(
                Engine.compile(
                    """
                [3,2,1].map(function (x) {
                  var x;
                  const prior = typeof seen;
                  if (x !== 1) var seen = x;
                  return prior + ":" + x;
                }).join(",");
                """)))
        .isEqualTo("undefined:3,undefined:2,undefined:1");
    assertThat(
            realm.run(
                Engine.compile(
                    """
                [,1,,4,2].reduce(function (total, value, index) {
                  "use strict";
                  if (this !== undefined || scratch !== undefined) throw "stale";
                  var scratch = total * 10 + value;
                  return scratch + index;
                });
                """)))
        .isEqualTo(176d);
    assertThat(
            realm.run(
                Engine.compile(
                    """
                [1,2,3].reduce(function (total, value, index) {
                  return total.concat(arguments.length + ":" + index + ":" + arguments[3][index]);
                }, []).join(",");
                """)))
        .isEqualTo("4:0:1,4:1:2,4:2:3");
    var hoisted =
        realm.run(
            Engine.compile(
                """
                (function (x) {
                  if (x) { var value = x; }
                  return typeof value + ":" + typeof missing;
                })
                """));
    assertThat(realm.call(hoisted, 42)).isEqualTo("number:undefined");
    assertThat(realm.call(hoisted, 0)).isEqualTo("undefined:undefined");
    fails(
        "ReferenceError",
        () -> realm.run(Engine.compile("(function () {return typeof x; let x;})()")));
    assertThat(
            realm.run(
                Engine.compile(
                    "[1,2,3].map(x => { var saved = x; return () => saved; }).map(f => f()).join()")))
        .isEqualTo("1,2,3");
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
    assertThat(realm.nativeContext().isCallable(proxy)).isTrue();
    assertThat(realm.call(proxy, 20, 21)).isEqualTo(42d);
    assertThat(realm.nativeContext().call(proxy, 1, 2)).isEqualTo(4d);
    fails("TypeError", () -> new Realm().call(proxy, 1, 2));
    var revoked =
        realm.run(
            Engine.compile(
                """
        (() => {const pair = Proxy.revocable(() => 1, {}); pair.revoke(); return pair.proxy;})()
        """));
    fails("TypeError", () -> realm.nativeContext().call(revoked));
    var plain = realm.run(Engine.compile("new Proxy({}, {})"));
    assertThat(realm.nativeContext().isCallable(plain)).isFalse();
    fails("TypeError", () -> realm.call(plain));
    Object left = realm.run(Engine.compile("[11,12];"));
    Object right = realm.run(Engine.compile("[21,22];"));
    Object read = realm.run(Engine.compile("(function(a,i){return a[i];});"));
    for (int i = 0; i < 100; i++) assertThat(realm.call(read, left, 0)).isEqualTo(11d);
    realm.function("nested", (context, args) -> realm.call(read, right, 0));
    Object getter = realm.run(Engine.compile("({get x(){return nested();},get bad(){throw 7;}});"));
    assertThat(realm.call(read, getter, "x")).isEqualTo(21d);
    assertThat(
            realm.call(
                read,
                left,
                new ReentrantNumber(() -> assertThat(realm.call(read, right, 0)).isEqualTo(21d))))
        .isEqualTo(12d);
    fails("Throw", () -> realm.call(read, getter, "bad"));
    assertThat(realm.call(read, right, 1)).isEqualTo(22d);
    assertThat(realm.call(read, left)).isEqualTo(Engine.UNDEFINED);
    assertThat(realm.call(read, left, 0, true)).isEqualTo(11d);
    assertThat(realm.call(read, new Object[] {left, 1})).isEqualTo(12d);
    var foreign = new Realm();
    fails("TypeError", () -> foreign.call(read, left, 1));
    assertThatThrownBy(() -> realm.call(read, foreign.run(Engine.compile("[9];")), 0))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(realm.call(read, right, 1)).isEqualTo(22d);
    Object test =
        realm.run(
            Engine.compile("(function(x){if(x===0)return y;let y=x;if(x!==null)return y;});"));
    for (int i = 1; i <= 100; i++) assertThat(realm.call(test, i)).isEqualTo((double) i);
    assertThat(realm.call(test, (Object) null)).isEqualTo(Engine.UNDEFINED);
    fails("ReferenceError", () -> realm.call(test, 0));
    assertThat(realm.call(test, 3)).isEqualTo(3d);
    Object identity = realm.run(Engine.compile("(function(x,y){return y;});"));
    for (int i = 0; i < 90; i++) assertThat(realm.call(identity, left, 2)).isEqualTo(2d);
    long calls = Checks.framed(realm);
    assertThat(realm.call(identity, 2, 1)).isEqualTo(1d);
    assertThat(Checks.framed(realm)).isEqualTo(calls + (mode == ExecutionMode.BASELINE ? 1 : 0));
    assertThat(realm.call(identity, right, left)).isEqualTo(left);
    Object args = realm.run(Engine.compile("(function(x,y){return arguments;});"));
    for (int i = 0; i < 75; i++) realm.call(args, 1, 2);
    Object prior = realm.call(args, 3, 4);
    assertThat(realm.call(read, prior, 0)).isEqualTo(3d);
    assertThat(realm.call(read, realm.call(args, 9, 10), 0)).isEqualTo(9d);
    assertThat(realm.call(read, prior, 0)).isEqualTo(3d);
  }

  @Test
  void budgetStopsLoop() {
    var limited =
        Realm.builder()
            .stepCounting(StepCounting.EXACT)
            .budget(100)
            .execution(ExecutionMode.EAGER)
            .build();
    Object work = limited.run(Engine.compile("(function(x){while(x){} return x;});"));
    assertThat(limited.call(work, false)).isEqualTo(false);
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
