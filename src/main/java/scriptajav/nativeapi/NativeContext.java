package scriptajav.nativeapi;

import java.util.*;
import scriptajav.internal.runtime.GuestException;
import scriptajav.internal.runtime.RuntimeRealm;

/** Values returned by wrap belong to this callback's realm. */
public final class NativeContext {
  final RuntimeRealm realm;
  private IdentityHashMap<NativeType<?>, NativeType.Installed<?>> types;

  NativeContext(RuntimeRealm realm) {
    this.realm = realm;
  }

  void trim() {
    if (types != null) types.values().forEach(NativeType.Installed::trim);
  }

  @SuppressWarnings("unchecked")
  <T> NativeType.Installed<T> type(NativeType<T> type) {
    realm.check();
    if (types == null) types = new IdentityHashMap<>();
    return (NativeType.Installed<T>) types.computeIfAbsent(type, t -> type.install(this));
  }

  /**
   * Reuses the live JS object for this registration and Java object identity in this realm. A
   * wrapper holds its Java value strongly. Keeping only the Java value allows the wrapper and any
   * JS properties added to it to be collected.
   */
  public <T> Object wrap(NativeType<T> type, T value) {
    return type(type).wrap(value);
  }

  public scriptajav.JsException typeError(String detail) {
    return new GuestException("TypeError", detail);
  }
}
