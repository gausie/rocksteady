package ie.gaus.rocksteady.internal.bytecode;

import static org.assertj.core.api.Assertions.assertThat;

import ie.gaus.rocksteady.Engine;
import ie.gaus.rocksteady.ExecutionMode;
import ie.gaus.rocksteady.Realm;
import ie.gaus.rocksteady.internal.runtime.Functions.Closure;
import java.lang.classfile.ClassFile;
import java.lang.classfile.attribute.StackMapFrameInfo;
import java.lang.classfile.attribute.StackMapTableAttribute;
import java.lang.ref.WeakReference;
import java.util.BitSet;
import org.junit.jupiter.api.Test;

/// Generated classes live in metaspace, which the program does not see. These checks keep the
/// number and the size of the classes for a fixed script from growing again without notice.
final class CodeMemoryChecks {

  // Collects until the reference is clear, or gives up after some attempts.
  private static boolean collected(WeakReference<?> ref) throws InterruptedException {
    for (int attempt = 0; attempt < 20 && ref.get() != null; attempt++) {
      System.gc();
      Thread.sleep(10);
    }
    return ref.get() == null;
  }

  // A hot body runs its specialized code. The generic code that ran before it must not stay in
  // memory, because most hot bodies never go back to it.
  @Test
  void failedSpecializedCodeIsReleased() throws InterruptedException {
    var realm = Realm.builder().execution(ExecutionMode.TIERED).build();
    Object f =
        realm.run(
            Engine.compile(
                """
                function f(a, b) {
                  var s = 0;
                  for (var i = 0; i < a; i++) s += i * b;
                  return s;
                }
                f
                """));
    var body = CompiledBody.of(((Closure) f).code);
    for (int i = 0; i < TierPolicy.WARM + TierPolicy.HOT; i++) {
      assertThat(realm.call(f, 3, 2)).isEqualTo(6.0);
    }
    var specialized = new WeakReference<>(body.ready());
    assertThat(specialized.get()).isNotNull();
    // A string fails the guard on the type of b.
    assertThat(realm.call(f, 3, "x")).isEqualTo(Double.NaN);
    assertThat(body.ready()).isNotSameAs(specialized.get());
    assertThat(collected(specialized)).isTrue();
    assertThat(realm.call(f, 3, 2)).isEqualTo(6.0);
  }

  // A body with many locals that it sets in the middle, and calls, property reads and branches,
  // as in the large programs. Its frameless entry has a stack map frame at each jump.
  private static final String MANY_LOCALS =
      """
      function g(o, n) {
        var a = 0, b = 1, s = '';
        for (var i = 0; i < n; i++) {
          var c = o.x + i, d = o.y * c;
          if (c > d) { var e = o.f(c); a += e; } else { var h = o.g(d); b -= h; }
          var k = a * b, m = o.z, p = m ? k : d;
          if (p > 10) s += o.name; else if (p < 0) s = o.f(s); else a = o.g(a, b, c);
          var q = o.w + p, r = q - k, t = r * 2;
          b += t > 0 ? t : -t;
        }
        return a + b + s;
      }
      g
      """;

  // The JVM keeps each stack map frame in metaspace. Most frames must be the one byte form that
  // repeats the locals of the frame before (see LocalDefaults), and not the full form.
  @Test
  void stackMapFramesAreSmall() {
    var realm = Realm.builder().execution(ExecutionMode.TIERED).build();
    Object g = realm.run(Engine.compile(MANY_LOCALS));
    var code = ((Closure) g).code;
    byte[] bytes = new OptimizingCompiler(code, 0, new BitSet(), false).classBytes();
    int frames = 0, full = 0;
    for (var method : ClassFile.of().parse(bytes).methods())
      for (var attribute : method.code().orElseThrow().attributes())
        if (attribute instanceof StackMapTableAttribute table)
          for (StackMapFrameInfo frame : table.entries()) {
            frames++;
            if (frame.frameType() == 255) full++;
          }
    assertThat(frames).isGreaterThan(20);
    assertThat(full).isLessThan(frames / 10);
  }

  // Each method of a class costs metaspace besides its code. The cold paths of a frameless entry
  // that take the same locals share a method. Each call below has a cold path for a result that
  // it cannot use without a frame, and each takes the same locals.
  @Test
  void coldPathsShareMethods() {
    var source = new StringBuilder("function h(o) {\n");
    for (int k = 0; k < 40; k++) source.append("  o.f").append(k).append("(o);\n");
    source.append("  return o;\n}\nh\n");
    var realm = Realm.builder().execution(ExecutionMode.TIERED).build();
    Object h = realm.run(Engine.compile(source.toString()));
    byte[] bytes = new OptimizingCompiler(((Closure) h).code, 0, new BitSet(), false).classBytes();
    // With a method for each cold path, the class had 85 methods.
    assertThat(ClassFile.of().parse(bytes).methods()).hasSizeLessThanOrEqualTo(8);
  }
}
