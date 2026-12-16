package rocksteady;

import static rocksteady.Checks.eq;
import static rocksteady.Checks.fails;

import java.util.*;
import java.util.concurrent.atomic.*;
import rocksteady.nativeapi.NativeModule;

final class AbortChecks {
  static void run() {
    for (var mode : ExecutionMode.values()) {
      for (String action :
          List.of(
              "halt()",
              "new Promise(resolve => { resolve(); halt(); })",
              "reenter(halt)",
              "try { halt() } finally { return 4 }",
              "try { halt() } finally { throw 'lost' }",
              "for(;;) try { halt() } finally { break }",
              "(async () => { try { halt() } finally { await 5 } })()",
              "Promise.resolve().then(halt).catch(caught)")) {
        var calls = new ArrayList<>();
        var realm = Engine.realm().captureStack().execution(mode).build();
        var lib =
            NativeModule.builder()
                .function(
                    "halt",
                    (ctx, args) -> {
                      throw ctx.abort("stop");
                    })
                .function("reenter", (ctx, args) -> realm.call(args.get(0)))
                .function("caught", (ctx, args) -> calls.add("caught"))
                .function("cleanup", (ctx, args) -> calls.add("finally"))
                .build();
        realm.nativeGlobals(lib);
        try {
          realm.await(
              realm.evaluate(
                  "function go() { try { "
                      + action
                      + "; } catch(e) {caught()} finally {cleanup()} } go();",
                  "abort.js"));
          throw new AssertionError("Unexpected completion " + action);
        } catch (JsException abort) {
          eq("Aborted", abort.kind);
          eq("stop", abort.detail());
          eq(false, abort.hasThrownValue());
          if (!action.startsWith("Promise.resolve"))
            eq("abort.js", abort.frames().getFirst().source());
        }
        eq(List.of("finally"), calls);
        fails("Cancelled", () -> realm.drainJobs());
      }
      for (String code :
          List.of(
              "for(;;){}",
              "Array(100000).includes(1)",
              "function work(n){let i=0; while(i < n) i=i+1; return i} work(100000)")) {
        var polls = new AtomicInteger();
        var cleaned = new AtomicBoolean();
        var realm =
            Engine.realm()
                .execution(mode)
                .interruptWhen(() -> polls.incrementAndGet() >= 2)
                .build();
        realm.export(
            "mark",
            args -> {
              cleaned.set(true);
              return null;
            });
        try {
          realm.evaluate("try { " + code + " } catch(e) {} finally {mark()}", "poll.js");
          throw new AssertionError("Missing interruption " + code);
        } catch (JsException e) {
          eq("Aborted", e.kind);
        }
        eq(true, cleaned.get());
        eq(2, polls.get());
      }
    }
    var realm = Engine.realm().budget(5000).build();
    var ctx = realm.nativeContext();
    realm.export(
        "halt",
        args -> {
          throw ctx.abort("stop");
        });
    fails("Cancelled", () -> realm.run(Engine.compile("try{halt()}finally{for(;;){}}")));
    eq(42d, new Realm().evaluate("41+1", "after"));
  }
}
