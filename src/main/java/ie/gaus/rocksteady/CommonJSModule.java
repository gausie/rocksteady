package ie.gaus.rocksteady;

import java.util.Objects;
import java.util.Set;

/**
 * One load of a CommonJS entry. The id is the resolver's canonical name. The exports value is the
 * current module.exports, which may be a primitive or a handle in the loading realm. The immutable
 * set of declared names describes the wrapper's own top-level declarations, excluding parameters
 * and nested scopes. It is empty for native, JSON and ES modules.
 */
public record CommonJSModule(String id, Object exports, Set<String> declaredNames) {
  public CommonJSModule {
    Objects.requireNonNull(id);
    declaredNames = Set.copyOf(declaredNames);
  }
}
