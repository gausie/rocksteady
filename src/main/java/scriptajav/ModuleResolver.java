package scriptajav;


/** Supplies module source and resolves specifiers relative to the importing module. */
@FunctionalInterface
public interface ModuleResolver {
  String source(String id);

  /** Opt in to an opaque source object for a host-defined module. */
  default boolean hasSourceObject(String id) {
    return false;
  }

  default byte[] bytes(String id) {
    String text = source(id);
    return text == null ? null : text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
  }

  default String resolve(String from, String specifier) {
    return specifier;
  }
}
