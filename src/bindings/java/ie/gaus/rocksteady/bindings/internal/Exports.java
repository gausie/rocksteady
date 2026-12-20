package ie.gaus.rocksteady.bindings.internal;

import java.util.List;
import javax.lang.model.element.*;

/** The complete allow-list of a single Java type, including its guest-visible signatures. */
record Exports(
    TypeElement host,
    String name,
    String binding,
    boolean module,
    List<TypeElement> types,
    Call constructor,
    List<Call> functions,
    List<Property> properties) {

  record Value(String javaType, TypeElement nativeType) {}

  record Parameter(String name, Value value) {}

  record Call(
      ExecutableElement method,
      String name,
      boolean context,
      List<Parameter> parameters,
      Value result) {
    boolean isStatic() {
      return method.getModifiers().contains(Modifier.STATIC);
    }

    int arity() {
      return parameters.size();
    }
  }

  record Property(Call get, Call set) {}

  boolean needsHost() {
    return module && functions.stream().anyMatch(f -> !f.isStatic());
  }
}
