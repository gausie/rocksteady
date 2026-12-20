package ie.gaus.rocksteady.nativeapi;

import ie.gaus.rocksteady.nativeapi.NativeType.Wrapper;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.lang.ref.WeakReference;

/**
 * Optional base class for Java objects exposed to JavaScript through {@link NativeType}. A weak
 * link to the first wrapper avoids an identity lookup on construction. Plain Java classes have the
 * same identity, realm isolation and lifetime semantics.
 */
public abstract class NativeObject {
  private static final VarHandle PRIMARY;

  static {
    try {
      PRIMARY =
          MethodHandles.lookup().findVarHandle(NativeObject.class, "primary", WeakReference.class);
    } catch (ReflectiveOperationException e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  private transient volatile WeakReference<Wrapper> primary;

  protected NativeObject() {}

  final WeakReference<Wrapper> primary() {
    return primary;
  }

  final boolean link(WeakReference<Wrapper> expected, Wrapper wrapper) {
    return PRIMARY.compareAndSet(this, expected, new WeakReference<>(wrapper));
  }
}
