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
      Object value = args.get(i);
      boolean matches =
          switch (parameters.get(i)) {
            case Primitive.NUMBER -> value instanceof Double;
            case Primitive.BOOLEAN -> value instanceof Boolean;
            case Primitive.STRING -> value instanceof String;
            case NativeType<?> type -> context.isInstance(type, value);
          };
      if (!matches) return false;
    }
    return true;
  }
}
