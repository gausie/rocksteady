package ie.gaus.rocksteady.internal.modules;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.runtime.Values.flat;
import static ie.gaus.rocksteady.internal.runtime.Values.string;

import ie.gaus.rocksteady.JsException;
import ie.gaus.rocksteady.ModuleResolver.Kind;
import ie.gaus.rocksteady.ModuleResolver.Request;
import ie.gaus.rocksteady.internal.builtins.JsPromise;
import ie.gaus.rocksteady.internal.compiler.Instructions.Instruction;
import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.runtime.GuestException;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import java.util.LinkedHashMap;
import java.util.Map;

/// The import() and import.meta expressions.
public final class DynamicImport {
  private DynamicImport() {}

  // The host entry point alone pumps jobs. An import job must never drain
  // unrelated jobs recursively while its own dependency is suspended.
  public static void evaluate(RuntimeRealm realm, Object[] regs, Instruction i, Origin origin) {
    if (i.data().equals("meta")) {
      if (origin == null) throw new GuestException("SyntaxError", "Missing module context");
      regs[i.dest()] = origin.meta;
      return;
    }
    JsPromise p = new JsPromise(realm);
    regs[i.dest()] = p;
    try {
      String spec = string(regs[i.left()]);
      Map<String, String> options = Map.of();
      if (i.right() >= 0 && regs[i.right()] != UNDEFINED) {
        JsObject opts = realm.requireObject(regs[i.right()]);
        Object attributes = realm.read(opts, "with");
        if (attributes != UNDEFINED) {
          JsObject attrs = realm.requireObject(attributes);
          options = new LinkedHashMap<>();
          for (String key : attrs.ownNames()) {
            if (!attrs.enumerable(key)) continue;
            if (!(flat(realm.read(attrs, key)) instanceof String attr))
              throw new GuestException("TypeError", "Invalid import attribute");
            options.put(key, attr);
          }
        }
      }
      Kind kind =
          switch ((String) i.data()) {
            case "source" -> Kind.DYNAMIC_SOURCE_IMPORT;
            case "defer" -> Kind.DYNAMIC_DEFERRED_IMPORT;
            default -> Kind.DYNAMIC_IMPORT;
          };
      var request = new Request(origin == null ? null : origin.id, spec, kind, options);
      realm.jobs.addLast(
          () -> {
            try {
              if (origin == null) throw new GuestException("TypeError", "No module resolver");
              var input = origin.graph.resolve(request);
              if (kind == Kind.DYNAMIC_SOURCE_IMPORT) {
                p.resolve(origin.graph.sourceBinding(input).get(), false);
                return;
              }
              boolean deferred = kind == Kind.DYNAMIC_DEFERRED_IMPORT;
              if (request.type() == null) {
                origin.graph.importNamespace(input, p, deferred);
                return;
              }
              ModuleInstance module = origin.graph.dataModule(input, request.type());
              p.resolve(deferred ? module.deferredNamespace() : module.namespace(), false);
            } catch (GuestException e) {
              realm.reject(
                  p,
                  e.kind() == JsException.Kind.RESOLUTION
                      ? new GuestException("TypeError", e.getMessage())
                      : e);
            } catch (java.nio.file.InvalidPathException e) {
              realm.reject(p, new GuestException("TypeError", "Invalid module path"));
            }
          });
    } catch (GuestException e) {
      realm.reject(p, e);
    }
  }
}
