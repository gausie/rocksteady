package ie.gaus.rocksteady.bindings.internal;

import static ie.gaus.rocksteady.bindings.internal.Exports.*;

import java.util.Map;
import java.util.StringJoiner;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.TypeElement;

/** Direct calls through the same builders a host can use by hand. */
final class JavaAdapter {
  private final Exports model;
  private final Map<TypeElement, Exports> models;
  private final String host, self, ctx, args;

  private JavaAdapter(Exports model, Map<TypeElement, Exports> models) {
    this.model = model;
    this.models = models;
    host = local("host");
    self = local("self");
    ctx = local("ctx");
    args = local("args");
  }

  // A parameter called 'host' would hide a package such as host.catalog.
  private String local(String name) {
    while (true) {
      String prefix = name + ".";
      if (models.values().stream().noneMatch(m -> m.binding().startsWith(prefix))) return name;
      name = "$" + name;
    }
  }

  static String generate(Exports model, Map<TypeElement, Exports> models, String id) {
    return new JavaAdapter(model, models).source(id);
  }

  private String source(String id) {
    var code = new StringBuilder();
    var binding = model.binding();
    int split = binding.lastIndexOf('.');
    if (split >= 0) code.append("package ").append(binding, 0, split).append(";\n\n");
    String simple = binding.substring(split + 1);
    code.append("public final class ")
        .append(simple)
        .append(" {\n  private ")
        .append(simple)
        .append("() {}\n\n");
    var hostType = model.host().getQualifiedName();
    if (model.module()) {
      code.append("  public static final String ID = ")
          .append(id)
          .append(";\n")
          .append("  public static ie.gaus.rocksteady.nativeapi.NativeModule create(");
      if (model.needsHost()) code.append(hostType).append(" ").append(host);
      code.append(") {\n");
      if (model.needsHost())
        code.append("    java.util.Objects.requireNonNull(").append(host).append(");\n");
      code.append("    return ie.gaus.rocksteady.nativeapi.NativeModule.builder()\n");
      for (var type : model.types())
        code.append("        .type(").append(registration(type)).append(")\n");
    } else {
      code.append("  public static final ie.gaus.rocksteady.nativeapi.NativeType<")
          .append(hostType)
          .append("> TYPE =\n      ie.gaus.rocksteady.nativeapi.NativeType.<")
          .append(hostType)
          .append(">builder(\"")
          .append(model.name())
          .append("\")\n");
      var ctor = model.constructor();
      if (ctor != null)
        code.append("        .constructor(")
            .append(ctor.arity())
            .append(", ")
            .append(callback(ctor))
            .append(")\n");
    }
    for (var fn : model.functions()) {
      var builder = model.module() ? "function" : fn.isStatic() ? "staticFunction" : "method";
      code.append("        .")
          .append(builder)
          .append("(\"")
          .append(fn.name())
          .append("\", ")
          .append(fn.arity())
          .append(", ")
          .append(callback(fn))
          .append(")\n");
    }
    for (var p : model.properties()) {
      code.append("        .property(\"")
          .append(p.get().name())
          .append("\", ")
          .append(callback(p.get()));
      if (p.set() != null) code.append(", ").append(callback(p.set()));
      code.append(")\n");
    }
    code.append("        .build();\n");
    if (model.module()) code.append("  }\n");
    return code.append("}\n").toString();
  }

  private String registration(TypeElement type) {
    return models.get(type).binding() + ".TYPE";
  }

  private String callback(Call f) {
    boolean ctor = f.method().getKind() == ElementKind.CONSTRUCTOR;
    boolean instance = !model.module() && !f.isStatic() && !ctor;
    String lambda = "(" + (instance ? self + ", " : "") + ctx + ", " + args + ") -> ";
    String receiver =
        f.isStatic() ? model.host().getQualifiedName().toString() : instance ? self : host;
    var values = new StringJoiner(", ", "(", ")");
    if (f.context()) values.add(ctx);
    for (int i = 0; i < f.arity(); i++) values.add(read(f.parameters().get(i).value(), i));
    if (ctor) return lambda + "new " + model.host().getQualifiedName() + values;
    String call = receiver + "." + f.method().getSimpleName() + values;
    return lambda
        + switch (f.result().javaType()) {
          case "void" -> "{ " + call + "; return ie.gaus.rocksteady.Engine.UNDEFINED; }";
          case "java.lang.String" -> "java.util.Objects.requireNonNull(" + call + ")";
          default ->
              f.result().nativeType() == null
                  ? call
                  : ctx + ".wrap(" + registration(f.result().nativeType()) + ", " + call + ")";
        };
  }

  private String read(Value value, int i) {
    if (value.nativeType() != null)
      return args + ".get(" + i + ", " + registration(value.nativeType()) + ")";
    String method =
        switch (value.javaType()) {
          case "boolean" -> "getBoolean";
          case "int" -> "getInt";
          case "double" -> "getDouble";
          case "java.lang.String" -> "getString";
          case "java.lang.Object" -> "get";
          default -> throw new AssertionError(value);
        };
    return args + "." + method + "(" + i + ")";
  }
}
