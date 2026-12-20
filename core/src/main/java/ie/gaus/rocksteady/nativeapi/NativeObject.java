package ie.gaus.rocksteady.nativeapi;

import ie.gaus.rocksteady.nativeapi.NativeType.Wrapper;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.lang.ref.WeakReference;

/// An optional base class for Java objects exposed through a [NativeType], to make wrapping them
/// cheaper.
///
/// Each Java object is given one JavaScript wrapper per realm and type, found through an identity
/// lookup. Extending this class adds a field that links an object to its first wrapper, which skips
/// that lookup. Behaviour is otherwise identical to an ordinary class, so only extend it for
/// objects created in large numbers.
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

  /// Creates the object. Subclasses need do nothing more.
  protected NativeObject() {}

  final WeakReference<Wrapper> primary() {
    return primary;
  }

  final boolean link(WeakReference<Wrapper> expected, Wrapper wrapper) {
    return PRIMARY.compareAndSet(this, expected, new WeakReference<>(wrapper));
  }
}
