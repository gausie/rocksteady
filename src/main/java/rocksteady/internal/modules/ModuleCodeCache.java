package rocksteady.internal.modules;

import java.util.LinkedHashMap;
import rocksteady.internal.compiler.ScriptCompiler;
import rocksteady.internal.compiler.ScriptCompiler.ModuleCode;

/**
 * A per-realm cache of successful compilations. Resolve and read the source before consulting it,
 * so a new graph observes edits and access decisions.
 */
public final class ModuleCodeCache {
  private static final int MAX_ENTRIES = 128, MAX_CHARS = 1 << 20;

  private record Key(String source, boolean typescript) {}

  private final LinkedHashMap<Key, ModuleCode> entries = new LinkedHashMap<>(16, .75f, true);
  private int chars;
  private long hits;

  public long hits() {
    return hits;
  }

  public ModuleCode compile(String source, boolean typescript) {
    if (source.length() > MAX_CHARS) return new ScriptCompiler(source, typescript).module();
    var key = new Key(source, typescript);
    var cached = entries.get(key);
    if (cached != null) {
      hits++;
      return cached;
    }
    var code = new ScriptCompiler(source, typescript).module();
    entries.put(key, code);
    chars += source.length();
    while (entries.size() > MAX_ENTRIES || chars > MAX_CHARS)
      chars -= entries.pollFirstEntry().getKey().source().length();
    return code;
  }
}
