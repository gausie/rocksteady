package ie.gaus.rocksteady.bindings.internal;

import static ie.gaus.rocksteady.bindings.internal.Exports.*;

import java.util.*;
import javax.lang.model.element.TypeElement;

/** Ambient declarations for the same JS-visible signatures used by JavaAdapter. */
final class TypeScript {
  private final Map<TypeElement, Exports> models;

  private TypeScript(Map<TypeElement, Exports> models) {
    this.models = models;
  }

  static boolean restricted(String name) {
    return Set.of(
            "any",
            "bigint",
            "boolean",
            "never",
            "number",
            "object",
            "string",
            "symbol",
            "undefined",
            "unknown")
        .contains(name);
  }

  static String generate(Exports module, Map<TypeElement, Exports> models) {
    var ts = new TypeScript(models);
    var out = new StringBuilder("declare module \"").append(module.name()).append("\" {\n");
    for (var f : module.functions()) out.append("  export function ").append(ts.signature(f));
    for (var type : module.types()) ts.writeClass(out, models.get(type));
    return out.append("}\n").toString();
  }

  private void writeClass(StringBuilder out, Exports model) {
    out.append("  export class ").append(model.name()).append(" {\n");
    if (model.constructor() == null) out.append("    private constructor();\n");
    else out.append("    constructor").append(parameters(model.constructor())).append(";\n");
    for (var p : model.properties()) {
      out.append("    ");
      if (p.set() == null) out.append("readonly ");
      out.append(p.get().name()).append(": ").append(type(p.get().result())).append(";\n");
    }
    for (var fn : model.functions()) {
      out.append("    ");
      if (fn.isStatic()) out.append("static ");
      out.append(signature(fn));
    }
    out.append("  }\n");
  }

  private String signature(Call f) {
    return f.name() + parameters(f) + ": " + type(f.result()) + ";\n";
  }

  private String parameters(Call f) {
    var names = new HashSet<String>();
    var args = new StringJoiner(", ", "(", ")");
    for (var p : f.parameters()) {
      String name = BindingProcessor.identifier(p.name()) ? p.name() : "arg" + names.size();
      while (!names.add(name)) name = "_" + name;
      args.add(name + ": " + type(p.value()));
    }
    return args.toString();
  }

  private String type(Value value) {
    if (value.nativeType() != null) return models.get(value.nativeType()).name();
    return switch (value.javaType()) {
      case "void", "boolean" -> value.javaType();
      case "double", "int" -> "number";
      case "java.lang.String" -> "string";
      case "java.lang.Object" -> "unknown";
      default -> throw new AssertionError(value);
    };
  }
}
