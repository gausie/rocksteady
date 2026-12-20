package ie.gaus.rocksteady.internal.modules;

import ie.gaus.rocksteady.ModuleResolver;
import ie.gaus.rocksteady.ModuleResolver.Kind;
import ie.gaus.rocksteady.ModuleResolver.Request;
import ie.gaus.rocksteady.ModuleResolver.Resolution;
import ie.gaus.rocksteady.internal.runtime.GuestException;
import ie.gaus.rocksteady.internal.runtime.HostAbort;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import java.util.Map;
import java.util.function.Supplier;

/** The access decision precedes all reads and all lookups of cached guest values. */
public final class ModuleAccess {
  private ModuleAccess() {}

  static <T> T host(Supplier<T> callback) {
    try {
      return callback.get();
    } catch (GuestException | HostAbort e) {
      throw e;
    } catch (RuntimeException e) {
      throw new GuestException("ResolutionError", "Module provider failed");
    }
  }

  public static void suppliedEntry(RuntimeRealm realm, ModuleResolver resolver, String id) {
    check(realm, resolver, new Request(null, id, Kind.ENTRY, Map.of()), id);
  }

  static void check(RuntimeRealm realm, ModuleResolver resolver, Request request, String id) {
    var configured = realm.configuredModules;
    if (configured != null && configured != resolver && !host(() -> configured.allows(request, id))
        || !host(() -> resolver.allows(request, id)))
      throw new GuestException(
          "ResolutionError", "Module access denied for " + request.specifier());
  }

  static Resolution resolve(RuntimeRealm realm, ModuleResolver resolver, Request request) {
    var result = host(() -> resolver.resolve(request));
    if (result == null
        && resolver == realm.configuredModules
        && request.type() == null
        && realm.nativeBindings != null) {
      var registered = realm.nativeBindings.modules.get(request.specifier());
      if (registered != null) result = Resolution.nativeModule(request.specifier(), registered);
    }
    if (result == null)
      throw new GuestException("ResolutionError", "Unknown specifier " + request.specifier());
    String id = result.id();
    check(realm, resolver, request, id);
    return request.type() == null ? registered(realm, result) : result;
  }

  static Resolution registered(RuntimeRealm realm, Resolution result) {
    if (realm.nativeBindings != null) {
      String id = result.id();
      var registered = realm.nativeBindings.modules.get(id);
      if (registered != null) return Resolution.nativeModule(id, registered);
    }
    return result;
  }

  static String source(Resolution input) {
    var provider = input.provider();
    String text = provider == null ? null : host(() -> provider.source(input.id()));
    if (text == null) throw new GuestException("ResolutionError", "Missing module " + input.id());
    return text;
  }
}
