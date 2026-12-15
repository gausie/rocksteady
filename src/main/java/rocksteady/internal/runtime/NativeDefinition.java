package rocksteady.internal.runtime;

import java.util.HashMap;
import java.util.Map;
import rocksteady.internal.objects.JsObject;
import rocksteady.nativeapi.NativeModule;

/** Keeps the registry and its access to guest objects outside the exported native API. */
public interface NativeDefinition {
  Registry createRegistry(RuntimeRealm realm);

  static Registry install(NativeModule module, RuntimeRealm realm) {
    // NativeModule is sealed. Its only implementation implements this internal interface.
    return ((NativeDefinition) module).createRegistry(realm);
  }

  abstract class Registry {
    public final Map<String, NativeModule> modules = new HashMap<>();

    public abstract void trimWrappers();

    public abstract Map<String, Object> exports(NativeModule module);

    public abstract JsObject global(NativeModule module);
  }
}
