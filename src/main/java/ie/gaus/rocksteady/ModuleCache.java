package ie.gaus.rocksteady;

import ie.gaus.rocksteady.internal.modules.ModuleCodeCache;

/**
 * A bounded, thread-safe store of compiled ES modules and CommonJS wrappers. Share one cache across
 * fresh realms to reuse code while keeping their globals, module instances and host objects
 * separate. The cache retains source text and compiled code. Its source limit is not a JVM memory
 * limit.
 */
public final class ModuleCache {
  final ModuleCodeCache.Store store;

  /** Bound both the number of compilations and the combined source length in UTF-16 code units. */
  public ModuleCache(int maxEntries, int maxSourceChars) {
    store = new ModuleCodeCache.Store(maxEntries, maxSourceChars);
  }

  /** Number of cached compilations. */
  public int size() {
    return store.size();
  }

  /** Drop cached compilations. This does not affect loaded modules or in-progress loads. */
  public void clear() {
    store.clear();
  }
}
