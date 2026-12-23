package ie.gaus.rocksteady;

import ie.gaus.rocksteady.internal.modules.ModuleCodeCache;

/// A store of compiled modules with limits, that realms can share.
///
/// To compile each module source one time only, give the same cache to many realms with
/// [Realm.Builder#moduleCache]. The realms share only the compiled code. Each realm still resolves,
/// reads and does the access check for its modules. Each realm also gets its own module instances
/// and globals. The cache uses an entry again only if the source text is identical. The cache is
/// thread-safe.
///
/// The limits control the number of entries and their total source length. They do not control the
/// memory that the compiled code uses.
public final class ModuleCache {
  final ModuleCodeCache.Store store;

  /// Creates an empty cache.
  ///
  /// @param maxEntries the maximum number of compiled modules to keep
  /// @param maxSourceChars the maximum total source text to keep for all entries, in UTF-16 code
  ///   units
  public ModuleCache(int maxEntries, int maxSourceChars) {
    store = new ModuleCodeCache.Store(maxEntries, maxSourceChars);
  }

  /// Returns the number of compiled modules that the cache holds now.
  ///
  /// @return the entry count
  public int size() {
    return store.size();
  }

  /// Removes all entries. This has no effect on modules that a realm loaded before.
  public void clear() {
    store.clear();
  }
}
