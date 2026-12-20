package ie.gaus.rocksteady;

import java.util.Objects;
import java.util.Set;

/// The result of loading a CommonJS entry with [Realm#loadCommonJS].
///
/// @param id the module ID returned by the resolver
/// @param exports the value of `module.exports` when loading finished. It may be any value, and
///   objects belong to the realm that loaded them.
/// @param declaredNames the names declared at the top level of the module's own code, excluding the
///   wrapper's parameters. Empty for native, JSON and ES modules.
public record CommonJSModule(String id, Object exports, Set<String> declaredNames) {
  /// Creates a module record, copying the declared names.
  ///
  /// @throws NullPointerException if `id` or `declaredNames` is null
  public CommonJSModule {
    Objects.requireNonNull(id);
    declaredNames = Set.copyOf(declaredNames);
  }
}
