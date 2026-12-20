package rocksteady.internal.runtime;

import java.util.HashMap;
import java.util.Map;
import rocksteady.internal.objects.JsObject;
import rocksteady.nativeapi.NativeContext;
import rocksteady.nativeapi.NativeModule;

/** Keeps the registry and its access to guest objects outside the exported native API. */
public interface NativeDefinition {
  Registry createRegistry(RuntimeRealm realm);

  interface ModuleFunction extends Functions.NativeBody {
    Object invoke(Frame caller, Object[] args);

    Object invokeOne(Frame caller, Object arg);

    @Override
    default Object apply(Object receiver, Object[] args) {
      return invoke(null, args);
    }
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
