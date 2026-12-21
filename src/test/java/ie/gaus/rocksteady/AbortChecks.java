package ie.gaus.rocksteady;

import static ie.gaus.rocksteady.Checks.eq;
import static ie.gaus.rocksteady.Checks.fails;

import ie.gaus.rocksteady.nativeapi.NativeContext;
import ie.gaus.rocksteady.nativeapi.NativeModule;
import ie.gaus.rocksteady.nativeapi.NativeType;
import java.util.*;
import java.util.concurrent.atomic.*;

final class AbortChecks {
  static void run() {
    for (var mode : ExecutionMode.values()) {
      stopInCallback(mode);
      stopBeforeCallback(mode);
      stopInBoundNumber(mode);
      budgetCleanup(mode);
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
        var realm = Realm.builder().captureStack().execution(mode).build();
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
              realm.runCommand(
                  "function go() { try { "
                      + action
                      + "; } catch(e) {caught()} finally {cleanup()} } go();",
                  "abort.js"));
          throw new AssertionError("Unexpected completion " + action);
        } catch (JsException abort) {
          eq("Aborted", abort.kind().jsName());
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
            Realm.builder()
                .execution(mode)
                .interruptWhen(() -> polls.incrementAndGet() >= 2)
                .build();
        realm.function(
            "mark",
            (context, args) -> {
              cleaned.set(true);
              return null;
            });
        try {
          realm.runCommand("try { " + code + " } catch(e) {} finally {mark()}", "poll.js");
          throw new AssertionError("Missing interruption " + code);
        } catch (JsException e) {
          eq("Aborted", e.kind().jsName());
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
          eq(7000d, Realm.builder().budget(mid).build().runCommand(code, "exact"));
          high = mid;
        } catch (JsException e) {
          eq("Cancelled", e.kind().jsName());
          low = mid + 1;
        }
      }
      var polls = new AtomicInteger();
      var enough =
          Realm.builder()
              .budget(low)
              .interruptWhen(
                  () -> {
                    polls.incrementAndGet();
                    return false;
                  })
              .build();
      eq(7000d, enough.runCommand(code, "exact"));
      eq(true, polls.get() > 1);
      var shortByOne = Realm.builder().budget(low - 1).interruptWhen(() -> false).build();
      fails("Cancelled", () -> shortByOne.runCommand(code, "short"));
      var reserved = Realm.builder().budget(low + 1000, 1000).build();
      eq(7000d, reserved.runCommand(code, "exact"));
      var over = Realm.builder().budget(low + 999, 1000).build();
      fails("Cancelled", () -> over.runCommand(code, "short"));
    }
    for (long reserve : new long[] {-1, 10, 11}) {
      try {
        Realm.builder().budget(10, reserve).build();
        throw new AssertionError("Invalid reserve " + reserve);
      } catch (IllegalArgumentException expected) {
      }
    }
    var realm = Realm.builder().budget(5000).build();
    var ctx = realm.nativeContext();
    realm.function(
        "halt",
        (context, args) -> {
          throw ctx.abort("stop");
        });
    fails("Cancelled", () -> realm.run(Engine.compile("try{halt()}finally{for(;;){}}")));
    hardStops();
    eq(42d, new Realm().runCommand("41+1", "after"));
  }

  private static void hardStops() {
    // A reserve is only for running out of work steps. Other resource limits stay hard.
    for (String cause : List.of("interrupt(); for(;;) {}", "function f(){ reenter(f) } f()")) {
      var realm = Realm.builder().budget(100000, 10000).build();
      var cleaned = new AtomicBoolean();
      realm.function(
          "interrupt",
          (context, args) -> {
            Thread.currentThread().interrupt();
            return null;
          });
      realm.function("reenter", (context, args) -> realm.call(args.get(0)));
      realm.function("cleanup", (context, args) -> cleaned.getAndSet(true));
      try {
        fails(
            "Cancelled", () -> realm.runCommand("try {" + cause + "} finally {cleanup()}", "hard"));
      } finally {
        eq(cause.startsWith("interrupt"), Thread.interrupted());
      }
      eq(false, cleaned.get());
      fails("Cancelled", realm::drainJobs);
    }
  }

  private static void budgetCleanup(ExecutionMode mode) {
    var events = new ArrayList<String>();
    var module =
        NativeModule.builder()
            .function("mark", (ctx, a) -> events.add(a.getString(0)))
            .function("snapshot", (ctx, a) -> ctx.elements(a.get(0)))
            .function(
                "halt",
                (ctx, a) -> {
                  throw ctx.abort("stop");
                })
            .function(
                "recover",
                (ctx, a) -> {
                  try {
                    return ctx.call(a.get(0));
                  } catch (JsException ignored) {
                    return 42;
                  }
                })
            .build();
    String body =
        """
          try {
            try { %s } finally { mark('inner'); throw 'ignored' }
          } catch (e) { mark('caught') } finally { mark('outer') }
          mark('returned')
          """;
    String loop = body.formatted("for (;;) {}");
    for (String source :
        List.of(
            loop,
            body.formatted(
                "snapshot(Object.defineProperty(Array(50000), 0, {get() { mark('read') }}))"),
            body.formatted("recover(() => { try { for (;;) {} } finally { return 1 } })"),
            "Promise.resolve().then(() => {" + loop + "}).catch(() => mark('rejected'))")) {
      var realm =
          Realm.builder()
              .execution(mode)
              .captureStack()
              .budget(20000, 1000)
              .interruptWhen(() -> false)
              .build();
      realm.nativeGlobals(module);
      try {
        realm.await(realm.runCommand(source, "limit.js"));
        throw new AssertionError("Ignored limit " + source);
      } catch (JsException e) {
        eq("Cancelled", e.kind().jsName());
        eq("Execution limit exceeded", e.detail());
        eq(false, e.hasThrownValue());
        eq("limit.js", e.frames().getFirst().source());
      }
      eq(List.of("inner", "outer"), events);
      events.clear();
      fails("Cancelled", realm::drainJobs);
    }

    var hard = Realm.builder().execution(mode).budget(1000, 100).budget(1000).build();
    hard.nativeGlobals(module);
    fails("Cancelled", () -> hard.runCommand("try { for (;;) {} } finally { mark('no') }", "hard"));
    eq(List.of(), events);

    // An early stop and ordinary exhaustion must each release the same reserve just once.
    int normal = cleanupCalls(mode, module, "for (;;) {}");
    eq(true, normal > 0);
    eq(normal, cleanupCalls(mode, module, "snapshot(Array(50000))"));
    eq(normal, cleanupCalls(mode, module, "new ShadowRealm().evaluate('for (;;) {}')"));
    eq(normal, cleanupCalls(mode, module, "halt()"));
    eq(normal, cleanupCalls(mode, module, "recover(halt)"));
    eq(normal, cleanupCalls(mode, module, "requestStop()"));
  }

  private static int cleanupCalls(ExecutionMode mode, NativeModule module, String source) {
    var calls = new AtomicInteger();
    var stop = new AtomicBoolean();
    var realm =
        Realm.builder().execution(mode).budget(20000, 1000).interruptWhen(stop::get).build();
    realm.nativeGlobals(module);
    realm.function("requestStop", (context, args) -> stop.getAndSet(true));
    realm.function("count", (context, args) -> calls.incrementAndGet());
    try {
      realm.runCommand("try { " + source + " } finally { for (;;) count() }", "runaway");
      throw new AssertionError("Ignored hard limit");
    } catch (JsException e) {
      eq("Cancelled", e.kind().jsName());
      eq("Execution limit exceeded during cleanup", e.detail());
    }
    fails("Cancelled", () -> realm.runCommand("42", "retired"));
    return calls.get();
  }

  private static void stopBeforeCallback(ExecutionMode mode) {
    var polls = new AtomicInteger();
    var realm =
        Realm.builder().execution(mode).interruptWhen(() -> polls.incrementAndGet() >= 2).build();
    var events = new ArrayList<String>();
    realm.nativeGlobals(
        NativeModule.builder().function("mark", (c, a) -> events.add(a.getString(0))).build());
    fails(
        "Aborted",
        () -> realm.runCommand("try {mark('unexpected')} finally {mark('cleanup')}", "poll"));
    eq(List.of("cleanup"), events);
    eq(2, polls.get());
  }

  private static void stopInBoundNumber(ExecutionMode mode) {
    var requested = new AtomicBoolean();
    var realm = Realm.builder().execution(mode).interruptWhen(requested::get).build();
    realm.numericFunction(
        "work",
        x -> {
          if (x < 0) requested.set(true);
          return x + 1;
        });
    var work = realm.bindUnary(realm.runCommand("x => work(x)", "bound"));
    eq(42d, work.applyAsDouble(41));
    if (mode != ExecutionMode.BASELINE) eq(true, realm.diagnostics().get("compiledCalls") > 0);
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
            Realm.builder()
                .execution(mode)
                .captureStack()
                .interruptWhen(() -> request.stopped)
                .build();
        realm.nativeContext().bind(key, request);
        realm.nativeGlobals(api);
        realm.function("hostStop", (context, args) -> request.stop().stopped);
        realm.numericFunction(
            "numericStop",
            x -> {
              request.stop();
              return x;
            });
        try {
          realm.runCommand(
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
          eq("Aborted", e.kind().jsName());
          eq("inner", e.frames().getFirst().function());
        }
        eq(List.of("inner", "outer"), request.events);
        fails("Cancelled", () -> realm.runCommand("1", "retired"));
      }
    var next = new Request();
    var realm = Realm.builder().execution(mode).interruptWhen(() -> next.stopped).build();
    realm.nativeContext().bind(key, next);
    realm.nativeGlobals(api);
    eq(42d, realm.runCommand("visit(() => { mark('ok'); return 42; })", "after"));
    eq(-1d, realm.runCommand("recover(() => { throw Error('expected'); })", "catchable"));
    eq(List.of("ok"), next.events);
  }
}
