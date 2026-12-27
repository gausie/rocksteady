package embedding;

import ie.gaus.rocksteady.Engine;
import ie.gaus.rocksteady.ModuleCache;
import ie.gaus.rocksteady.Realm;
import ie.gaus.rocksteady.nativeapi.NativeContext;
import ie.gaus.rocksteady.nativeapi.NativeModule;
import ie.gaus.rocksteady.nativeapi.NativeType;
import java.lang.ref.Reference;
import java.lang.ref.WeakReference;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;

/** Runs with a small heap. Only the documented embedding API is available in this package. */
public final class NativeLifetime {
  private static void check(boolean ok, String message) {
    if (!ok) throw new AssertionError(message);
  }

  // G1 does not clear a weak reference to an old object at a known time. A concurrent cycle
  // can keep a dead cohort as floating garbage, mostly when other JVMs load the machine. A
  // full collection then shows if the objects are unreachable. An object with a strong
  // reference still causes a failure after the deadline.
  private static long survivors(List<? extends Reference<?>> refs, int limit)
      throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    long kept;
    while ((kept = refs.stream().filter(r -> !r.refersTo(null)).count()) >= limit
        && System.nanoTime() < deadline) {
      System.gc();
      Thread.sleep(10);
    }
    return kept;
  }

  public static void main(String[] args) throws InterruptedException {
    verify("NativeType", MyNativeDate.TYPE, MyNativeDate::new);
    verify("NativePayload", LinkedDate.TYPE, LinkedDate::new);
  }

  private static List<Object> warmReaders(Realm realm, List<WeakReference<Object>> discarded) {
    var readers = new ArrayList<Object>();
    var factory = Engine.compile("(function(obj){let v=obj.payload;return v;});");
    var input = Engine.compile("({payload:api.temporary(17)});");
    for (int i = 0; i < 128; i++) {
      Object fn = realm.run(factory);
      Object obj = realm.run(input);
      readers.add(fn);
      for (int j = 0; j < 80; j++) realm.call(fn, obj);
      discarded.add(new WeakReference<>(obj));
      discarded.add(new WeakReference<>(realm.call(fn, obj)));
    }
    // Keep the graph alive through an export. Its finished frame includes
    // a temporary native value that the exported function cannot observe.
    realm.function(
        "discard",
        (context, args) -> {
          discarded.add(new WeakReference<>(args.get(0)));
          return Engine.UNDEFINED;
        });
    String module = "discard(api.temporary(7)); export function read(x){return x;}";
    for (int i = 0; i < 128; i++) readers.add(realm.runModule("main", id -> module).get("read"));
    var cached = Realm.builder().modules(id -> "export const value={x:1};").reuseModules().build();
    for (int i = 0; i < 128; i++) {
      discarded.add(new WeakReference<>(cached.runModule("main").get("value")));
      cached.clearModules();
    }
    readers.add(cached);

    // Keep hot module code while discarding its resolvers, bindings, wrappers and exports.
    var code = new ModuleCache(4, 4096);
    var key = new NativeContext.Key<MyNativeDate>();
    var library =
        NativeModule.builder()
            .type(MyNativeDate.TYPE)
            .function("date", 0, (ctx, args) -> ctx.wrap(MyNativeDate.TYPE, ctx.get(key)))
            .build();
    for (int i = 0; i < 128; i++) {
      var date = new MyNativeDate(i);
      var isolated =
          Realm.builder()
              .commonJS()
              .moduleCache(code)
              .modules(id -> "const d = date(); exports.read = () => d.getTime();")
              .build();
      isolated.nativeContext().bind(key, date);
      isolated.nativeGlobals(library);
      var exports = isolated.requireMain("counter");
      check(Double.valueOf(i).equals(isolated.callExport(exports, "read")), "shared guest binding");
      check(
          isolated.diagnostics().get("moduleCodeHits") == (i == 0 ? 0 : 1),
          "missing compiled wrapper");
      discarded.add(new WeakReference<>(isolated.nativeContext()));
      discarded.add(new WeakReference<>(date));
      discarded.add(new WeakReference<>(exports));
    }
    readers.add(code);
    readers.add(library);
    return readers;
  }

  private static <T> void verify(String name, NativeType<T> type, IntFunction<T> create)
      throws InterruptedException {
    var retained = create.apply(12);
    var wrappers = new ArrayList<WeakReference<Object>>();
    var payloads = new ArrayList<WeakReference<T>>();
    var hosts = new ArrayList<T>();
    for (int i = 0; i < 256; i++) hosts.add(create.apply(i));
    var realm = Realm.builder().budget(100_000_000).build();
    var api =
        NativeModule.builder()
            .type(type)
            .function("retained", 0, (ctx, a) -> ctx.wrap(type, retained))
            .function(
                "rewrapAfter",
                2,
                (ctx, a) -> {
                  var date = a.get(0, type);
                  check(Double.valueOf(499999500000d).equals(realm.call(a.get(1))), "wrong sum");
                  return ctx.wrap(type, date);
                })
            .function(
                "sampleHeld",
                1,
                (ctx, a) -> {
                  // The module retains this Java payload but must not keep its JS wrapper alive.
                  Object wrapper = ctx.wrap(type, hosts.get(a.getInt(0)));
                  wrappers.add(new WeakReference<>(wrapper));
                  return wrapper;
                })
            .function("temporary", 1, (ctx, a) -> ctx.wrap(type, create.apply(a.getInt(0))))
            .function("again", 1, (ctx, a) -> ctx.wrap(type, a.get(0, type)))
            .function(
                "sample",
                1,
                (ctx, a) -> {
                  wrappers.add(new WeakReference<>(a.get(0)));
                  payloads.add(new WeakReference<>(a.get(0, type)));
                  return Engine.UNDEFINED;
                })
            .build();
    realm.nativeGlobal("api", api);
    var discarded = new ArrayList<WeakReference<Object>>();
    var readers = warmReaders(realm, discarded);
    Object churn =
        realm.run(
            Engine.compile(
                """
                const MyNativeDate = api.MyNativeDate;
                const live = new MyNativeDate(42);
                live.label = "live";
                const keep = [];
                const weak = new WeakRef(api.retained());
                const labels = new WeakMap([[weak.deref(), "original"]]);
                weak.deref().label = "old";
                weak.deref().setTime(1234);
                function sample() {
                  for (let i=0; i<256; i++) {
                    const d = new MyNativeDate(i);
                    d.self = d;
                    api.sample(d);
                    api.sample(api.temporary(i));
                    api.sampleHeld(i);
                  }
                }
                sample();
                for (let i=0; i<4096; i++) keep.push(new MyNativeDate(i));
                function churn() {
                  let sum = 0;
                  for (let i=0; i<1000000; i++) sum += new MyNativeDate(i).getTime();
                  return sum;
                }
                (function () {
                  return api.rewrapAfter(Object.assign(new MyNativeDate(1), {tag: "input"}), churn).tag;
                });
                """));
    Object javaHandle = realm.run(Engine.compile("new MyNativeDate(7)"));
    Object again = realm.run(Engine.compile("api.again"));
    var other = new Realm().nativeGlobal("api", api);
    other.run(Engine.compile("const shared = api.retained(); shared.label = 'other';"));
    for (int round = 0; round < 2; round++) {
      check("input".equals(realm.call(churn)), "lost native argument during callback");
      check(realm.call(again, javaHandle) == javaHandle, "lost live Java handle");
      check(
          Boolean.TRUE.equals(
              realm.run(
                  Engine.compile(
                      "api.again(live)===live && live.label==='live' && live.getTime()===42"))),
          "lost live JS wrapper or state");
      if (round == 0) {
        check(
            Boolean.TRUE.equals(
                realm.run(
                    Engine.compile(
                        "weak.deref()===api.retained() && api.retained().label==='old'"))),
            "WeakRef target changed before checkpoint");
      }
      realm.drainJobs();
      // The first realm's weak reference can clear while the secondary stays live.
      check(
          Boolean.TRUE.equals(
              other.run(
                  Engine.compile(
                      "shared === api.retained() && shared.label === 'other' && shared.getTime()"
                          + " === 1234"))),
          "lost the live wrapper in another realm");
      check(
          Boolean.TRUE.equals(
              realm.run(
                  Engine.compile("keep.every((d,i) => d === api.again(d) && d.getTime() === i)"))),
          "lost wrapper through collision or compaction");
    }
    // The Java payload survives independently. Its old wrapper may have been collected.
    check(
        Boolean.TRUE.equals(
            realm.run(
                Engine.compile(
                    """
                    const old = weak.deref();
                    const current = api.retained();
                    current.getTime() === 1234 && current === api.retained() &&
                      (old === undefined
                        ? current.label === undefined && !labels.has(current)
                        : old === current && current.label === "old" && labels.get(current) === "original");
                    """))),
        "re-export changed live identity or resurrected a dead wrapper");
    long keptWrappers = survivors(wrappers, 64);
    long keptPayloads = survivors(payloads, 64);
    System.out.printf(
        "%s lifetime: 2 x 1,000,000, retained %d/%d wrappers and %d/%d payloads%n",
        name, keptWrappers, wrappers.size(), keptPayloads, payloads.size());
    // Check cohorts well before the end of the run, allowing some survivors.
    // The fixed heap separately guards against retaining every new instance.
    check(
        wrappers.size() == 768 && payloads.size() == 512 && keptWrappers < 64 && keptPayloads < 64,
        "temporary wrappers or payloads survived sustained heap pressure");
    check(realm.call(again, javaHandle) == javaHandle, "realm did not stay live");
    check(survivors(discarded, 16) < 16, "a live function or module retained temporary values");
    java.lang.ref.Reference.reachabilityFence(readers);
  }
}
