package ie.gaus.rocksteady.internal.ir;

import ie.gaus.rocksteady.ModuleResolver.Kind;
import java.util.Map;

/// A module that a module imports or exports from, with the names that it takes from that module.
public record Dependency(
    String source,
    Map<String, String> imports,
    boolean star,
    Kind kind,
    Map<String, String> attributes,
    String namespace) {
  public Dependency {
    imports = Map.copyOf(imports);
    attributes = Map.copyOf(attributes);
  }

  public boolean deferred() {
    return kind == Kind.DEFERRED_IMPORT;
  }

  public boolean sourcePhase() {
    return kind == Kind.SOURCE_IMPORT;
  }

  public String type() {
    return attributes.get("type");
  }
}
