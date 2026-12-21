package ie.gaus.rocksteady.internal.objects;

import java.util.*;
import java.util.function.*;

/**
 * Own properties of a prototype that array fast paths read through. Remembers, for good, whether an
 * index key was ever added, since a hole in an array reads through to it.
 */
public final class IndexWatch extends LinkedHashMap<Object, Object> {
  private boolean indexed;

  public boolean indexed() {
    return indexed;
  }

  private void watch(Object key) {
    if (!indexed && JsObject.index(key) >= 0) indexed = true;
  }

  @Override
  public Object put(Object key, Object value) {
    watch(key);
    return super.put(key, value);
  }

  @Override
  public void putAll(Map<?, ?> m) {
    for (Object key : m.keySet()) watch(key);
    super.putAll(m);
  }

  @Override
  public Object putIfAbsent(Object key, Object value) {
    watch(key);
    return super.putIfAbsent(key, value);
  }

  @Override
  public Object computeIfAbsent(Object key, Function<? super Object, ?> mapping) {
    watch(key);
    return super.computeIfAbsent(key, mapping);
  }

  @Override
  public Object compute(Object key, BiFunction<? super Object, ? super Object, ?> remapping) {
    watch(key);
    return super.compute(key, remapping);
  }

  @Override
  public Object merge(
      Object key, Object value, BiFunction<? super Object, ? super Object, ?> remapping) {
    watch(key);
    return super.merge(key, value, remapping);
  }
}
