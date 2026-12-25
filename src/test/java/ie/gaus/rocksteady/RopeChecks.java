package ie.gaus.rocksteady;

import static ie.gaus.rocksteady.Checks.fails;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/// A long result of `+` is a rope. Scripts and hosts must see it as an ordinary string.
final class RopeChecks {
  // Long enough that each step of the loop gives a rope.
  private static final String LONG =
      "let s = ''; for (let i = 0; i < 300; i++) s += String.fromCharCode(97 + i % 26);";

  private static Object run(ExecutionMode mode, String js) {
    return Realm.builder().execution(mode).build().run(Engine.compile(LONG + js));
  }

  @ParameterizedTest
  @EnumSource(ExecutionMode.class)
  void ropesAreStrings(ExecutionMode mode) {
    assertThat(
            run(
                mode,
                """
        const flat = 'abcdefghijklmnopqrstuvwxyz'.repeat(12).slice(0, 300);
        const o = {}; o[s] = 1;
        const m = new Map([[s, 2]]);
        [typeof s, s === flat, flat === s, s == flat, s.length, s[299], s.charCodeAt(1),
         o[flat], m.get(flat), new Set([s, flat]).size, JSON.stringify(s).length,
         Object.is(s, flat), [flat].indexOf(s), [flat].includes(s), s < flat + 'a',
         switchOn(s), String(s) === flat, `${s}` === flat, Object(s).length,
         /z$/.test(s.slice(0, 26)), s.split('a').length, [...s].length, s in o].join();
        function switchOn(v) { switch (v) { case flat: return 'case'; default: return 'none'; } }
        """))
        .isEqualTo(
            "string,true,true,true,300,n,98,1,2,1,302,true,0,true,true,case,true,true,300,true,"
                + "13,300,true");
  }

  @ParameterizedTest
  @EnumSource(ExecutionMode.class)
  void sharedBuffers(ExecutionMode mode) {
    // Two appends to the same rope must not change each other's characters.
    assertThat(
            run(
                mode,
                """
        const a = s + 'X', b = s + 'Y', c = a + a;
        const d = 'p' + s, e = d + 'q', f = s + s;
        [a.slice(-2), b.slice(-2), a.length, c.length, c.slice(299, 302), d.slice(0, 2),
         e.slice(-2), f.length, f.slice(299, 301)].join();
        """))
        .isEqualTo("nX,nY,301,602,nXa,pa,nq,600,na");
  }

  @Test
  void hostsGetStrings() {
    var realm = new Realm();
    var seen = new Object[1];
    realm.function(
        "host",
        (context, args) -> {
          seen[0] = args.get(0);
          return args.getString(0).length();
        });
    Object result = realm.run(Engine.compile(LONG + "host(s); s"));
    assertThat(result).isInstanceOf(String.class);
    assertThat(seen[0]).isInstanceOf(String.class);
    assertThat((String) result).hasSize(300);
    Object fn = realm.run(Engine.compile("(function () { return s + '!'; })"));
    assertThat(realm.call(fn)).isInstanceOf(String.class);
    Object list = realm.nativeContext().elements(realm.run(Engine.compile("[s]")));
    assertThat(((List<?>) list).getFirst()).isInstanceOf(String.class);
    Map<String, Object> props =
        realm.nativeContext().properties(realm.run(Engine.compile("({s})")));
    assertThat(props.get("s")).isInstanceOf(String.class);
  }

  @Test
  void errorsKeepTheirText() {
    fails("TypeError", () -> new Realm().run(Engine.compile(LONG + "s in s")));
    assertThat(
            new Realm()
                .run(
                    Engine.compile(
                        LONG
                            + """
          const e = new Error('m'); e.message = s;
          String(e).length + ',' + eval('"' + s + '"').length + ',' + Number('1' + '0'.repeat(80) + '');
          """)))
        .isEqualTo("307,300,1e+80");
  }

  @Test
  void deepRopesNeedNoStack() throws Exception {
    // A rope of many appends and prepends flattens without recursion, on a small stack.
    Object[] result = new Object[1];
    Thread thread =
        new Thread(
            null,
            () ->
                result[0] =
                    new Realm()
                        .run(
                            Engine.compile(
                                """
            let s = 'x'.repeat(100);
            for (let i = 0; i < 20000; i++) s = i % 3 ? s + 'a' : 'b' + s;
            s.length + ',' + s.charCodeAt(s.length - 1);
            """)),
            "small",
            256 * 1024);
    thread.start();
    thread.join();
    assertThat(result[0]).isEqualTo("20100,97");
  }
}
