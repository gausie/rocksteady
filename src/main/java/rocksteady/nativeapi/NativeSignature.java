package rocksteady.nativeapi;

import java.util.List;
import java.util.Objects;

/**
 * An expected result and exact argument types. Matching never runs guest code or coerces a value.
 */
public record NativeSignature(Type result, List<Type> parameters) {
  /** A primitive kind or a particular native registration in the calling realm. */
  public sealed interface Type permits Primitive, NativeType {}

  public enum Primitive implements Type {
    NUMBER,
    BOOLEAN,
    STRING
  }

  public NativeSignature(Type result, Type... parameters) {
    this(result, List.of(parameters));
  }

  public NativeSignature {
    Objects.requireNonNull(result);
    parameters = List.copyOf(parameters);
  }

  boolean accepts(NativeContext context, NativeArguments args) {
    if (args.size() != parameters.size()) return false;
    for (int i = 0; i < args.size(); i++) {
      if (!matches(parameters.get(i), context, args.get(i))) return false;
    }
    return true;
  }

  // A pattern switch here bootstraps dozens of classes on the first call in a fresh JVM.
  private static boolean matches(Type type, NativeContext context, Object value) {
    if (type == Primitive.NUMBER) return value instanceof Double;
    if (type == Primitive.BOOLEAN) return value instanceof Boolean;
    if (type == Primitive.STRING) return value instanceof String;
    return type instanceof NativeType<?> nativeType && context.isInstance(nativeType, value);
  }
}
