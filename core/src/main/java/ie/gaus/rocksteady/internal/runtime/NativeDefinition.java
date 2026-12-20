package ie.gaus.rocksteady.internal.runtime;

import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.nativeapi.NativeContext;
import ie.gaus.rocksteady.nativeapi.NativeModule;
import java.util.HashMap;
import java.util.Map;

/** Keeps the registry and its access to guest objects outside the exported native API. */
public interface NativeDefinition {
  Registry createRegistry(RuntimeRealm realm);

  interface ModuleFunction extends Functions.NativeBody {
    Object invokeOne(Object arg);
  }

  // NativeModule is sealed. Its private implementation creates a registry independently
  // of which (if any) module the host installs first.
  NativeDefinition FACTORY = (NativeDefinition) NativeModule.builder().build();

  abstract class Registry {
    public final Map<String, NativeModule> modules = new HashMap<>();

    public abstract NativeContext context();

    public abstract void trimWrappers();

    public abstract Map<String, Object> exports(NativeModule module);

    public abstract JsObject global(NativeModule module);
  }
}
