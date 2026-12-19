package rocksteady;

import static rocksteady.Checks.eq;
import static rocksteady.Checks.fails;

import java.util.*;
import java.util.concurrent.atomic.*;
import rocksteady.nativeapi.NativeContext;
import rocksteady.nativeapi.NativeModule;
import rocksteady.nativeapi.NativeType;

final class AbortChecks {
  static void run() {
    for (var mode : ExecutionMode.values()) {
      stopInCallback(mode);
      stopBeforeCallback(mode);
      stopInBoundNumber(mode);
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
                .function("reenter", (ctx, args) -> ctx.call(args.get(0)))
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
    // Polling does not add to or round down the host's original budget.
    for (String code :
        List.of(
            "let n=0;while(n<7000)n++;n",
            "new ShadowRealm().evaluate('let n=0;while(n<7000)n++;n')")) {
      long low = 1, high = 200000;
      while (low < high) {
        long mid = (low + high) >>> 1;
        try {
          eq(7000d, Engine.realm().budget(mid).build().evaluate(code, "exact"));
          high = mid;
        } catch (JsException e) {
          eq("Cancelled", e.kind);
          low = mid + 1;
        }
      }
      var polls = new AtomicInteger();
      var enough =
          Engine.realm()
              .budget(low)
              .interruptWhen(
                  () -> {
                    polls.incrementAndGet();
                    return false;
                  })
              .build();
      eq(7000d, enough.evaluate(code, "exact"));
      eq(true, polls.get() > 1);
      var shortByOne = Engine.realm().budget(low - 1).interruptWhen(() -> false).build();
      fails("Cancelled", () -> shortByOne.evaluate(code, "short"));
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

  private static void stopBeforeCallback(ExecutionMode mode) {
    var polls = new AtomicInteger();
    var realm =
        Engine.realm().execution(mode).interruptWhen(() -> polls.incrementAndGet() >= 2).build();
    var events = new ArrayList<String>();
    realm.nativeGlobals(
        NativeModule.builder().function("mark", (c, a) -> events.add(a.getString(0))).build());
    fails(
        "Aborted",
        () -> realm.evaluate("try {mark('unexpected')} finally {mark('cleanup')}", "poll"));
    eq(List.of("cleanup"), events);
    eq(2, polls.get());
  }

  private static void stopInBoundNumber(ExecutionMode mode) {
    var requested = new AtomicBoolean();
    var realm = Engine.realm().execution(mode).interruptWhen(requested::get).build();
    realm.exportDouble(
        "work",
        x -> {
          if (x < 0) requested.set(true);
          return x + 1;
        });
    var work = realm.bindUnary(realm.evaluate("x => work(x)", "bound"));
    eq(42d, work.applyAsDouble(41));
    if (mode != ExecutionMode.BASELINE) eq(true, realm.compiledCalls() > 0);
    fails("Aborted", () -> work.applyAsDouble(-1));
    fails("Cancelled", () -> work.applyAsDouble(1));
  }

  private static final class Request {
    boolean stopped;
    final List<String> events = new ArrayList<>();

    Request stop() {
      stopped = true;
      return this;
    }
  }

  private static void stopInCallback(ExecutionMode mode) {
    var key = new NativeContext.Key<Request>();
    var type =
        NativeType.<Request>builder("Request")
            .constructor(0, (c, a) -> c.get(key).stop())
            .method("stop", 0, (r, c, a) -> r.stop().stopped)
            .staticProperty("stop", (c, t) -> c.get(key).stop().stopped)
            .build();
    var api =
        NativeModule.builder()
            .type(type)
            .value("request", c -> c.wrap(type, c.get(key)))
            .function("mark", (c, a) -> c.get(key).events.add(a.getString(0)))
            .function("stop", (c, a) -> c.get(key).stop().stopped)
            .function("visit", (c, a) -> c.call(a.get(0)))
            .function(
                "recover",
                (c, a) -> {
                  try {
                    return c.call(a.get(0));
                  } catch (JsException e) {
                    if (a.size() > 1) throw c.error("translated");
                    return -1;
                  }
                })
            .build();
    for (String recovery : List.of("", ", true"))
      for (String action :
          List.of(
              "stop()",
              "request.stop()",
              "new Request()",
              "Request.stop",
              "hostStop()",
              "numericStop(0)")) {
        var request = new Request();
        var realm =
            Engine.realm()
                .execution(mode)
                .captureStack()
                .interruptWhen(() -> request.stopped)
                .build();
        realm.nativeContext().bind(key, request);
        realm.nativeGlobals(api);
        realm.export("hostStop", args -> request.stop().stopped);
        realm.exportDouble(
            "numericStop",
            x -> {
              request.stop();
              return x;
            });
        try {
          realm.evaluate(
              """
          try {
            recover(() => visit(function inner() {
              try { %s; mark("continued"); } finally { mark("inner"); }
            })%s);
            mark("returned");
          } catch (e) { mark("caught"); } finally { mark("outer"); }
          """
                  .formatted(action, recovery),
              "nested.js");
          throw new AssertionError("Ignored stop from " + action + ": " + request.events);
        } catch (JsException e) {
          eq("Aborted", e.kind);
          eq("inner", e.frames().getFirst().function());
        }
        eq(List.of("inner", "outer"), request.events);
        fails("Cancelled", () -> realm.evaluate("1", "retired"));
      }
    var next = new Request();
    var realm = Engine.realm().execution(mode).interruptWhen(() -> next.stopped).build();
    realm.nativeContext().bind(key, next);
    realm.nativeGlobals(api);
    eq(42d, realm.evaluate("visit(() => { mark('ok'); return 42; })", "after"));
    eq(-1d, realm.evaluate("recover(() => { throw Error('expected'); })", "catchable"));
    eq(List.of("ok"), next.events);
  }
}
