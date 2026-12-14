package scriptajav;

import static scriptajav.Checks.eq;
import static scriptajav.Checks.fails;

/** Completed activations may be reused only after all observable state has been cleared. */
final class CallChecks {
  static void run() {
    for (ExecutionMode mode : ExecutionMode.values()) {
      var realm = new Realm(10000, mode);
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
      Object left = realm.run(Engine.compile("[11,12];"));
      Object right = realm.run(Engine.compile("[21,22];"));
      Object read = realm.run(Engine.compile("(function(a,i){return a[i];});"));
      for (int i = 0; i < 100; i++) eq(11d, realm.call(read, left, 0));
      realm.export("nested", args -> realm.call(read, right, 0));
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
      long calls = realm.compiledCalls();
      eq(1d, realm.call(identity, 2, 1));
      eq(calls + (mode == ExecutionMode.BASELINE ? 0 : 1), realm.compiledCalls());
      eq(left, realm.call(identity, right, left));
      Object args = realm.run(Engine.compile("(function(x,y){return arguments;});"));
      for (int i = 0; i < 75; i++) realm.call(args, 1, 2);
      Object prior = realm.call(args, 3, 4);
      eq(3d, realm.call(read, prior, 0));
      eq(9d, realm.call(read, realm.call(args, 9, 10), 0));
      eq(3d, realm.call(read, prior, 0));
    }
    var limited = new Realm(100, ExecutionMode.EAGER);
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
