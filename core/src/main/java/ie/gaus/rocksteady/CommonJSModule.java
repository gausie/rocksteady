package ie.gaus.rocksteady;

import java.util.Objects;
import java.util.Set;

/// The result of loading a CommonJS entry with [Realm#requireMain].
///
/// @param id the module ID that the resolver returned
/// @param exports the value of `module.exports` when the load finished. It can be any value.
///   Objects belong to the realm that loaded them.
/// @param declaredNames the names that the top level of the module code declares. This set does not
///   include the parameters of the wrapper. It is empty for native, JSON and ES modules.
public record CommonJSModule(String id, Object exports, Set<String> declaredNames) {
  /// Creates a module record and copies the declared names.
  ///
  /// @throws NullPointerException if `id` or `declaredNames` is null
  public CommonJSModule {
    Objects.requireNonNull(id);
    declaredNames = Set.copyOf(declaredNames);
  }
}
