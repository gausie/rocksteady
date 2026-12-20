package ie.gaus.rocksteady;

import ie.gaus.rocksteady.internal.modules.ModuleCodeCache;

/// A bounded store of compiled modules, shared between realms.
///
/// Give the same cache to many realms with [Realm.Builder#moduleCache] to compile each module
/// source once. Only compiled code is shared: every realm still resolves, reads and access-checks
/// its modules, and gets its own module instances and globals. A cached entry is reused only when
/// the source text is identical. The cache is thread-safe.
///
/// The limits bound the number of entries and their total source length. They do not bound the
/// memory used by compiled code.
public final class ModuleCache {
  final ModuleCodeCache.Store store;

  /// Creates an empty cache.
  ///
  /// @param maxEntries the most compiled modules to keep
  /// @param maxSourceChars the most source text to keep, in UTF-16 code units, summed over entries
  public ModuleCache(int maxEntries, int maxSourceChars) {
    store = new ModuleCodeCache.Store(maxEntries, maxSourceChars);
  }

  /// Returns the number of compiled modules currently held.
  ///
  /// @return the entry count
  public int size() {
    return store.size();
  }

  /// Removes every entry. Modules already loaded in a realm are unaffected.
  public void clear() {
    store.clear();
  }
}
