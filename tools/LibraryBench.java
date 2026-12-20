package ie.gaus.rocksteady;

// Also compile against revisions with a nested Realm.
import ie.gaus.rocksteady.Engine.*;
import java.lang.management.ManagementFactory;
import java.util.*;
import java.util.function.Supplier;

/** Standalone probe for tools/compare-library. Keep setup out of hot samples. */
public final class LibraryBench {
  private static final int WARMUP = Integer.getInteger("rocksteady.benchWarmup", 8);
  static final com.sun.management.ThreadMXBean bean =
      (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
  static volatile Object sink;
  static final StringJoiner output = new StringJoiner(",", "{", "}");

  static void measure(String name, int count, Supplier<Object> work) {
    long[] times = new long[9], bytes = new long[9];
    for (int run = -WARMUP; run < 9; run++) {
      long thread = Thread.currentThread().threadId();
      long first = bean.getThreadAllocatedBytes(thread), start = System.nanoTime();
      for (int i = 0; i < count; i++) sink = work.get();
      long end = System.nanoTime(), last = bean.getThreadAllocatedBytes(thread);
      if (run >= 0) {
        times[run] = (end - start) / count;
        bytes[run] = (last - first) / count;
      }
    }
    Arrays.sort(times);
    Arrays.sort(bytes);
    output.add("\"" + name + "_ns\":" + times[4]);
    output.add("\"" + name + "_bytes\":" + bytes[4]);
  }

  // A native object may never receive a guest property. Measure both lifetimes separately.
  private static void instances(String family) {
    String expression =
        switch (family) {
          case "Date" -> "new Date(x)";
          case "Temporal" -> "new Temporal.PlainDate(2024, 3, x)";
          case "Intl" -> "new Intl.NumberFormat('en-US')";
          case "Map", "Set", "WeakMap", "WeakSet", "DisposableStack", "AsyncDisposableStack" ->
              "new " + family + "()";
          default -> throw new IllegalArgumentException("No construction probe for " + family);
        };
    var realm = new Realm();
    Object input = 12d;
    int iterations = family.equals("Intl") ? 5000 : 65536;
    for (boolean write : new boolean[] {false, true}) {
      var fn =
          realm.run(
              Engine.compile(
                  "(function(x){const o = "
                      + expression
                      + (write ? "; o.label=x" : "")
                      + "; return o;});"));
      measure(write ? "firstWrite" : "construct", iterations, () -> realm.call(fn, input));
      var verify = realm.run(Engine.compile("(function(o){return o.label;});"));
      Object actual = realm.call(verify, sink);
      if (write ? !input.equals(actual) : actual != Engine.UNDEFINED)
        throw new AssertionError("Invalid instance result");
    }
  }

  // Runs on either the standalone JAR or core, including releases before the fallback fixes.
  private static void localeMethods() {
    var realm = new Realm();
    realm.run(
        Engine.compile(
            """
            const obj = {toLocaleString() { return 'x'; }};
            const arr = [obj, obj, obj];
            function join(x) { return arr.toLocaleString('en-US', x); }
            function ascii(s) { return s.localeCompare('beta'); }
            function unicode(s) { return s.localeCompare('ö'); }
            """));
    for (String name : List.of("join", "ascii", "unicode")) {
      var fn = realm.run(Engine.compile(name + ";"));
      Object input =
          switch (name) {
            case "join" -> Engine.UNDEFINED;
            case "ascii" -> "alpha";
            default -> "o\u0308";
          };
      measure(name, 13000, () -> realm.call(fn, input));
    }
  }

  public static void main(String[] args) {
    String family = args[0];
    if (family.equals("Locale")) {
      localeMethods();
      System.out.println(output);
      return;
    }
    if (args.length > 1 && args[1].equals("--instances")) {
      instances(family);
      System.out.println(output);
      return;
    }
    String expr =
        switch (family) {
          case "Math" -> "Math.sqrt(x)+Math.abs(x)+Math.pow(x,2)";
          case "JSON" -> "JSON.stringify(JSON.parse(x))";
          case "Temporal" -> "Temporal.PlainDate.from(x).add({days:2}).day";
          case "Intl" -> "formatter.format(x)";
          case "Object" -> "Object.keys({a:x,b:2}).length";
          case "Date" -> "new Date(x).getTime()";
          case "Map" -> "new Map().set(x,x).get(x)";
          case "RegExp" -> "new RegExp('a+').test('aba')";
          case "Uint8Array" -> "new Uint8Array([x,2])[0]";
          case "Array" -> "[x,2,3].slice(1).join(',')";
          case "String" -> "String(x).slice(1)";
          case "Number" -> "Number(x).toFixed(2)";
          default -> throw new IllegalArgumentException(family);
        };
    Object input =
        switch (family) {
          case "JSON" -> "{\"a\":[1,2,3],\"b\":true}";
          case "Temporal" -> "2020-03-04";
          default -> 12.5d;
        };
    var init = Engine.compile(family + ";");
    String setup = family.equals("Intl") ? "const formatter=new Intl.NumberFormat('en-US');" : "";
    var script = Engine.compile(setup + "function probe(x){return " + expr + ";}probe;");
    measure("realm", 300, Realm::new);
    measure("first", 90, () -> new Realm().run(init));
    var realm = new Realm();
    var fn = realm.run(script);
    measure("call", family.equals("Math") ? 50000 : 5000, () -> realm.call(fn, input));
    if (family.equals("String")) {
      var matches =
          realm.run(
              Engine.compile(
                  """
                  const names = ['red fox', 'grey owl', 'blue jay'];
                  function matches(word) { return names.some(name => name.includes(word)); }
                  matches;
                  """));
      measure("predicate", 5000, () -> realm.call(matches, "jay"));
      if (!Boolean.TRUE.equals(sink) || !Boolean.FALSE.equals(realm.call(matches, "tern")))
        throw new AssertionError("Stale search result");
    }
    if (family.equals("Map")) {
      var refresh =
          realm.run(
              Engine.compile(
                  """
                  const rooms = new Map();
                  for (let i = 0; i < 2304; ++i) rooms.set(i, i);
                  function refresh() {
                    const before = new Set(rooms.keys());
                    return [...rooms.keys()].filter(i => !before.has(i)).length;
                  }
                  function explicitNext() {
                    const it = rooms.keys();
                    let total = 0;
                    for (let item = it.next(); !item.done; item = it.next()) total += item.value;
                    return total;
                  }
                  refresh;
                  """));
      measure("refresh", 40, () -> realm.call(refresh));
      if (!Double.valueOf(0).equals(sink)) throw new AssertionError(sink);
      var explicitNext = realm.run(Engine.compile("explicitNext;"));
      measure("next", 40, () -> realm.call(explicitNext));
      if (!Double.valueOf(2304 * 2303 / 2).equals(sink)) throw new AssertionError(sink);
    }
    System.out.println(output);
  }
}
