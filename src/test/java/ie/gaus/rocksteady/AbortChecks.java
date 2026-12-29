package ie.gaus.rocksteady;

import static ie.gaus.rocksteady.Checks.fails;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ie.gaus.rocksteady.nativeapi.NativeContext;
import ie.gaus.rocksteady.nativeapi.NativeModule;
import ie.gaus.rocksteady.nativeapi.NativeType;
import java.util.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

final class AbortChecks {
  @ParameterizedTest
  @EnumSource(ExecutionMode.class)
  void abortRunsFinally(ExecutionMode mode) {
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
      assertThatThrownBy(
              () ->
                  realm.await(
                      realm.runCommand(
                          "function go() { try { "
                              + action
                              + "; } catch(e) {caught()} finally {cleanup()} } go();",
                          "abort.js")))
          .isInstanceOfSatisfying(
              JsException.class,
              abort -> {
                assertThat(abort.kind().jsName()).isEqualTo("Aborted");
                assertThat(abort.detail()).isEqualTo("stop");
                assertThat(abort.hasThrownValue()).isFalse();
                if (!action.startsWith("Promise.resolve"))
                  assertThat(abort.frames().getFirst().source()).isEqualTo("abort.js");
              });
      assertThat(calls).isEqualTo(List.of("finally"));
      fails("Cancelled", () -> realm.drainJobs());
    }
  }

  @ParameterizedTest
  @EnumSource(ExecutionMode.class)
  void interruptPolls(ExecutionMode mode) {
    for (String code :
        List.of(
            "for(;;){}",
            "Array(100000).includes(1)",
            "/(a*)*b/.test('a'.repeat(40))",
            "/(?:a|a)+?b/.exec('a'.repeat(40))",
            "'a'.repeat(40).replace(/(a+)+b/g, '')",
            "function work(n){let i=0; while(i < n) i=i+1; return i} work(100000)")) {
      var polls = new AtomicInteger();
      var cleaned = new AtomicBoolean();
      var realm =
          Realm.builder().execution(mode).interruptWhen(() -> polls.incrementAndGet() >= 2).build();
      realm.function(
          "mark",
          (context, args) -> {
            cleaned.set(true);
            return null;
          });
      assertThatThrownBy(
              () ->
                  realm.runCommand("try { " + code + " } catch(e) {} finally {mark()}", "poll.js"))
          .isInstanceOfSatisfying(
              JsException.class, e -> assertThat(e.kind().jsName()).isEqualTo("Aborted"));
      assertThat(cleaned.get()).isTrue();
      assertThat(polls.get()).isEqualTo(2);
    }
  }

  @Test
  void pollingKeepsBudget() {
    // Polling does not add to or round down the host's original budget.
    for (String code :
        List.of(
            "let n=0;while(n<7000)n++;n",
            "new ShadowRealm().evaluate('let n=0;while(n<7000)n++;n')")) {
      long low = 1, high = 200000;
      while (low < high) {
        long mid = (low + high) >>> 1;
        try {
          assertThat(
                  Realm.builder()
                      .stepCounting(StepCounting.EXACT)
                      .budget(mid)
                      .build()
                      .runCommand(code, "exact"))
              .isEqualTo(7000d);
          high = mid;
        } catch (JsException e) {
          assertThat(e.kind().jsName()).isEqualTo("Cancelled");
          low = mid + 1;
        }
      }
      var polls = new AtomicInteger();
      var enough =
          Realm.builder()
              .stepCounting(StepCounting.EXACT)
              .budget(low)
              .interruptWhen(
                  () -> {
                    polls.incrementAndGet();
                    return false;
                  })
              .build();
      assertThat(enough.runCommand(code, "exact")).isEqualTo(7000d);
      assertThat(polls.get() > 1).isTrue();
      var shortByOne =
          Realm.builder()
              .stepCounting(StepCounting.EXACT)
              .budget(low - 1)
              .interruptWhen(() -> false)
              .build();
      fails("Cancelled", () -> shortByOne.runCommand(code, "short"));
      var reserved =
          Realm.builder().stepCounting(StepCounting.EXACT).budget(low + 1000, 1000).build();
      assertThat(reserved.runCommand(code, "exact")).isEqualTo(7000d);
      var over = Realm.builder().stepCounting(StepCounting.EXACT).budget(low + 999, 1000).build();
      fails("Cancelled", () -> over.runCommand(code, "short"));
    }
  }

  @Test
  void invalidReserve() {
    for (long reserve : new long[] {-1, 10, 11}) {
      assertThatThrownBy(
              () -> Realm.builder().stepCounting(StepCounting.EXACT).budget(10, reserve).build())
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test
  void abortInFinallyCancels() {
    var realm = Realm.builder().stepCounting(StepCounting.EXACT).budget(5000).build();
    var ctx = realm.nativeContext();
    realm.function(
        "halt",
        (context, args) -> {
          throw ctx.abort("stop");
        });
    fails("Cancelled", () -> realm.run(Engine.compile("try{halt()}finally{for(;;){}}")));
  }

  @Test
  void hardStops() {
    // A reserve is only for an empty budget of work steps. Other resource limits stay hard.
    for (String cause : List.of("interrupt(); for(;;) {}", "function f(){ reenter(f) } f()")) {
      var realm = Realm.builder().stepCounting(StepCounting.EXACT).budget(100000, 10000).build();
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
        assertThat(Thread.interrupted()).isEqualTo(cause.startsWith("interrupt"));
      }
      assertThat(cleaned.get()).isFalse();
      fails("Cancelled", realm::drainJobs);
    }
    // A hard stop must not affect the next realm.
    assertThat(new Realm().runCommand("41+1", "after")).isEqualTo(42d);
  }

  @ParameterizedTest
  @EnumSource(ExecutionMode.class)
  void budgetCleanup(ExecutionMode mode) {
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
              .stepCounting(StepCounting.EXACT)
              .budget(20000, 1000)
              .interruptWhen(() -> false)
              .build();
      realm.nativeGlobals(module);
      assertThatThrownBy(() -> realm.await(realm.runCommand(source, "limit.js")))
          .isInstanceOfSatisfying(
              JsException.class,
              e -> {
                assertThat(e.kind().jsName()).isEqualTo("Cancelled");
                assertThat(e.detail()).isEqualTo("Execution limit exceeded");
                assertThat(e.hasThrownValue()).isFalse();
                assertThat(e.frames().getFirst().source()).isEqualTo("limit.js");
              });
      assertThat(events).isEqualTo(List.of("inner", "outer"));
      events.clear();
      fails("Cancelled", realm::drainJobs);
    }

    var hard =
        Realm.builder()
            .execution(mode)
            .stepCounting(StepCounting.EXACT)
            .budget(1000, 100)
            .budget(1000)
            .build();
    hard.nativeGlobals(module);
    fails("Cancelled", () -> hard.runCommand("try { for (;;) {} } finally { mark('no') }", "hard"));
    assertThat(events).isEqualTo(List.of());

    // An early stop and ordinary exhaustion must each release the same reserve just once.
    int normal = cleanupCalls(mode, module, "for (;;) {}");
    assertThat(normal > 0).isTrue();
    assertThat(cleanupCalls(mode, module, "snapshot(Array(50000))")).isEqualTo(normal);
    assertThat(cleanupCalls(mode, module, "new ShadowRealm().evaluate('for (;;) {}')"))
        .isEqualTo(normal);
    assertThat(cleanupCalls(mode, module, "halt()")).isEqualTo(normal);
    assertThat(cleanupCalls(mode, module, "recover(halt)")).isEqualTo(normal);
    assertThat(cleanupCalls(mode, module, "requestStop()")).isEqualTo(normal);
  }

  private static int cleanupCalls(ExecutionMode mode, NativeModule module, String source) {
    var calls = new AtomicInteger();
    var stop = new AtomicBoolean();
    var realm =
        Realm.builder()
            .execution(mode)
            .stepCounting(StepCounting.EXACT)
            .budget(20000, 1000)
            .interruptWhen(stop::get)
            .build();
    realm.nativeGlobals(module);
    realm.function("requestStop", (context, args) -> stop.getAndSet(true));
    realm.function("count", (context, args) -> calls.incrementAndGet());
    assertThatThrownBy(
            () ->
                realm.runCommand("try { " + source + " } finally { for (;;) count() }", "runaway"))
        .isInstanceOfSatisfying(
            JsException.class,
            e -> {
              assertThat(e.kind().jsName()).isEqualTo("Cancelled");
              assertThat(e.detail()).isEqualTo("Execution limit exceeded during cleanup");
            });
    fails("Cancelled", () -> realm.runCommand("42", "retired"));
    return calls.get();
  }

  @ParameterizedTest
  @EnumSource(ExecutionMode.class)
  void stopBeforeCallback(ExecutionMode mode) {
    var polls = new AtomicInteger();
    var realm =
        Realm.builder()
            .stepCounting(StepCounting.EXACT)
            .execution(mode)
            .interruptWhen(() -> polls.incrementAndGet() >= 2)
            .build();
    var events = new ArrayList<String>();
    realm.nativeGlobals(
        NativeModule.builder().function("mark", (c, a) -> events.add(a.getString(0))).build());
    fails(
        "Aborted",
        () -> realm.runCommand("try {mark('unexpected')} finally {mark('cleanup')}", "poll"));
    assertThat(events).isEqualTo(List.of("cleanup"));
    assertThat(polls.get()).isEqualTo(2);
  }

  @ParameterizedTest
  @EnumSource(ExecutionMode.class)
  void stopInBoundNumber(ExecutionMode mode) {
    var requested = new AtomicBoolean();
    var realm = Realm.builder().execution(mode).interruptWhen(requested::get).build();
    realm.numericFunction(
        "work",
        x -> {
          if (x < 0) requested.set(true);
          return x + 1;
        });
    var work = realm.bindUnary(realm.runCommand("x => work(x)", "bound"));
    assertThat(work.applyAsDouble(41)).isEqualTo(42d);
    assertThat(Checks.framed(realm)).isEqualTo(mode == ExecutionMode.BASELINE ? 1L : 0L);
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

  @ParameterizedTest
  @EnumSource(ExecutionMode.class)
  void stopInCallback(ExecutionMode mode) {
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
        assertThatThrownBy(
                () ->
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
                        "nested.js"))
            .isInstanceOfSatisfying(
                JsException.class,
                e -> {
                  assertThat(e.kind().jsName()).isEqualTo("Aborted");
                  assertThat(e.frames().getFirst().function()).isEqualTo("inner");
                });
        assertThat(request.events).isEqualTo(List.of("inner", "outer"));
        fails("Cancelled", () -> realm.runCommand("1", "retired"));
      }
    var next = new Request();
    var realm = Realm.builder().execution(mode).interruptWhen(() -> next.stopped).build();
    realm.nativeContext().bind(key, next);
    realm.nativeGlobals(api);
    assertThat(realm.runCommand("visit(() => { mark('ok'); return 42; })", "after")).isEqualTo(42d);
    assertThat(realm.runCommand("recover(() => { throw Error('expected'); })", "catchable"))
        .isEqualTo(-1d);
    assertThat(next.events).isEqualTo(List.of("ok"));
  }
}
