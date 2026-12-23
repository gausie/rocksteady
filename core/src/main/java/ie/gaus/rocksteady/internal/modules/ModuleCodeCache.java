package ie.gaus.rocksteady.internal.modules;

import ie.gaus.rocksteady.internal.compiler.ScriptCompiler;
import ie.gaus.rocksteady.internal.compiler.ScriptCompiler.CommonJSCode;
import ie.gaus.rocksteady.internal.compiler.ScriptCompiler.ModuleCode;
import java.util.LinkedHashMap;

/** Per-realm accounting for a private or explicitly shared store of successful compilations. */
public final class ModuleCodeCache {
  private record Key(String source, boolean typescript, boolean commonJS, boolean strict) {}

  private record Entry(ModuleCode module, CommonJSCode wrapper) {}

  public static final class Store {
    private final int maxEntries, maxChars;
    private final LinkedHashMap<Key, Entry> entries = new LinkedHashMap<>(16, .75f, true);
    private long chars;

    public Store(int maxEntries, int maxChars) {
      if (maxEntries < 1 || maxChars < 1)
        throw new IllegalArgumentException("Expected positive cache limits");
      this.maxEntries = maxEntries;
      this.maxChars = maxChars;
    }

    private synchronized Entry get(Key key) {
      return entries.get(key);
    }

    private synchronized Entry remember(Key key, Entry result) {
      var previous = entries.putIfAbsent(key, result);
      if (previous != null) return previous;
      chars += key.source.length();
      while (entries.size() > maxEntries || chars > maxChars)
        chars -= entries.pollFirstEntry().getKey().source.length();
      return result;
    }

    public synchronized int size() {
      return entries.size();
    }

    public synchronized void clear() {
      entries.clear();
      chars = 0;
    }
  }

  private final Store store;
  private long hits;

  public ModuleCodeCache() {
    this(new Store(128, 1 << 20));
  }

  public ModuleCodeCache(Store store) {
    this.store = store;
  }

  public long hits() {
    return hits;
  }

  public ModuleCode compile(String source, boolean typescript) {
    return load(new Key(source, typescript, false, true), null).module;
  }

  // A shared store can serve realms that differ in forceStrict, so strictness is part of the key.
  public CommonJSCode commonJS(String id, String source, boolean typescript, boolean strict) {
    return load(new Key(source, typescript, true, strict || typescript), id).wrapper;
  }

  // Always resolve and read before lookup. Compile outside the lock. Concurrent misses may
  // duplicate parsing but share the winning body, including its lazily generated JVM methods.
  private Entry load(Key key, String id) {
    boolean fits = key.source.length() <= store.maxChars;
    if (fits) {
      var cached = store.get(key);
      if (cached != null) {
        hits++;
        return cached;
      }
    }
    var result =
        key.commonJS
            ? new Entry(null, ScriptCompiler.commonJS(id, key.source, key.typescript, key.strict))
            : new Entry(new ScriptCompiler(key.source, key.typescript).module(), null);
    return fits ? store.remember(key, result) : result;
  }
}
