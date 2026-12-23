package ie.gaus.rocksteady.nativeapi;

import ie.gaus.rocksteady.nativeapi.NativeType.Wrapper;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.lang.ref.WeakReference;

/// An optional base class for Java objects that a [NativeType] shows to scripts. It decreases the
/// cost to wrap these objects.
///
/// Each Java object gets one JavaScript wrapper for each realm and type. The engine finds the
/// wrapper with an identity lookup. This class adds a field that links an object to its first
/// wrapper, and thus the engine does not do that lookup. In all other ways, the behavior is the
/// same as for an ordinary class. Thus, extend this class only for objects that you make in large
/// quantities.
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

  /// Creates the object. Subclasses do not have to do more.
  protected NativeObject() {}

  final WeakReference<Wrapper> primary() {
    return primary;
  }

  final boolean link(WeakReference<Wrapper> expected, Wrapper wrapper) {
    return PRIMARY.compareAndSet(this, expected, new WeakReference<>(wrapper));
  }
}
