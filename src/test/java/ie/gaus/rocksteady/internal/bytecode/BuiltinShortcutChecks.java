package ie.gaus.rocksteady.internal.bytecode;

import static org.assertj.core.api.Assertions.assertThat;

import ie.gaus.rocksteady.Engine;
import ie.gaus.rocksteady.Realm;
import ie.gaus.rocksteady.internal.runtime.Activation;
import ie.gaus.rocksteady.internal.runtime.Functions.Builtin;
import ie.gaus.rocksteady.internal.runtime.Handover;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/// A frameless call site links the string built-ins of two numbers, and String.fromCharCode, when
/// it passes a number unboxed. A site that passes only boxed values keeps the general path.
public final class BuiltinShortcutChecks {
  private static final MethodType PREFIX =
      MethodType.methodType(
          Object.class,
          Object.class,
          RuntimeRealm.class,
          Activation.class,
          int.class,
          int.class,
          int.class,
          Object.class);

  private static boolean links(Builtin fn, Object expected, Class<?>... types) throws Throwable {
    boolean linked = links(fn, expected, false, types);
    assertThat(links(fn, expected, true, types)).isEqualTo(linked);
    return linked;
  }

  // In tail position the site gives HOSTED, and the value waits in the realm.
  private static boolean links(Builtin fn, Object expected, boolean tail, Class<?>... types)
      throws Throwable {
    var site = new FramelessSite(PREFIX.appendParameterTypes(types), tail, false);
    var before = site.getTarget();
    List<Object> args = new ArrayList<>(List.of(fn, fn.owner, 0, 0, 0, 0, "abcdef", 1d, 3d));
    args.set(2, null);
    args.subList(CallProtocol.PREFIX + types.length, args.size()).clear();
    Object result = site.dynamicInvoker().invokeWithArguments(args);
    if (tail) {
      assertThat(result).isSameAs(RuntimeRealm.HOSTED);
      result = Handover.hosted(fn.owner);
    }
    assertThat(result).isEqualTo(expected);
    return site.getTarget() != before;
  }

  @Test
  void numbersLinkTextBuiltins() throws Throwable {
    var realm = Realm.builder().build();
    var slice = (Builtin) realm.run(Engine.compile("String.prototype.slice"));
    var substring = (Builtin) realm.run(Engine.compile("String.prototype.substring"));
    var substr = (Builtin) realm.run(Engine.compile("String.prototype.substr"));
    var fromCharCode = (Builtin) realm.run(Engine.compile("String.fromCharCode"));
    for (var pair :
        List.of(List.<Object>of(slice, "bc"), List.of(substring, "bc"), List.of(substr, "bcd"))) {
      var fn = (Builtin) pair.get(0);
      Object expected = pair.get(1);
      assertThat(links(fn, expected, double.class, double.class)).as(fn.initialName).isTrue();
      assertThat(links(fn, expected, double.class, Object.class)).as(fn.initialName).isTrue();
      assertThat(links(fn, expected, Object.class, double.class)).as(fn.initialName).isTrue();
      assertThat(links(fn, expected, Object.class, Object.class)).as(fn.initialName).isFalse();
    }
    assertThat(links(fromCharCode, "\u0001", double.class)).isTrue();
    assertThat(links(fromCharCode, "\u0001", Object.class)).isFalse();
  }
}
