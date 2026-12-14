package scriptajav;

import java.util.*;
import java.util.function.*;
import scriptajav.nativeapi.NativeModule;

/**
 * Supplies module source and resolves specifiers relative to the importing module. A source map can
 * be used directly as a resolver with {@code sources::get}.
 */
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

  enum Kind {
    ENTRY,
    STATIC_IMPORT,
    RE_EXPORT,
    DEFERRED_IMPORT,
    SOURCE_IMPORT,
    DYNAMIC_IMPORT,
    DYNAMIC_DEFERRED_IMPORT,
    DYNAMIC_SOURCE_IMPORT,
    SHADOW_IMPORT
  }

  /** The original request. Entry points have a null importer. */
  record Request(String importer, String specifier, Kind kind, Map<String, String> attributes) {
    public Request {
      Objects.requireNonNull(specifier);
      Objects.requireNonNull(kind);
      attributes = Map.copyOf(attributes);
    }

    public String type() {
      return attributes.get("type");
    }
  }

  /** A canonical ID and either a lazy source provider or a native definition. */
  record Resolution(String id, ModuleResolver provider, NativeModule module) {
    public Resolution {
      Objects.requireNonNull(id);
      if ((provider == null) == (module == null))
        throw new IllegalArgumentException("Expected one module provider");
    }

    public static Resolution from(String id, ModuleResolver provider) {
      return new Resolution(id, provider, null);
    }

    public static Resolution source(String id, String text) {
      Objects.requireNonNull(text);
      return from(id, ignored -> text);
    }

    public static Resolution nativeModule(String id, NativeModule module) {
      return new Resolution(id, null, module);
    }
  }

  /** Resolve a request without reading module contents. Null means unhandled. */
  default Resolution resolve(Request request) {
    String id =
        request.kind() == Kind.ENTRY
            ? request.specifier()
            : resolve(request.importer(), request.specifier());
    return id == null ? null : Resolution.from(id, this);
  }

  /**
   * Called before loading a source, instantiating a native module or returning a cached instance.
   */
  default boolean allows(Request request, String id) {
    return true;
  }

  static Builder builder() {
    return new Builder();
  }

  final class Builder {
    private final List<Function<Request, Resolution>> resolvers = new ArrayList<>();
    private BiPredicate<Request, String> access = (request, id) -> true;

    private Builder() {}

    /** Only returning null continues to the next resolver. */
    public Builder custom(Function<Request, Resolution> resolver) {
      resolvers.add(Objects.requireNonNull(resolver));
      return this;
    }

    /** All policies must accept the original request and the resulting canonical ID. */
    public Builder allow(BiPredicate<Request, String> policy) {
      access = access.and(policy);
      return this;
    }

    public ModuleResolver build() {
      var chain = List.copyOf(resolvers);
      var policy = access;
      return new ModuleResolver() {
        @Override
        public Resolution resolve(Request request) {
          for (var resolver : chain) {
            var result = resolver.apply(request);
            if (result != null) return result;
          }
          return null;
        }

        @Override
        public boolean allows(Request request, String id) {
          return policy.test(request, id);
        }

        @Override
        public String source(String id) {
          var request = new Request(null, id, Kind.ENTRY, Map.of());
          var result = resolve(request);
          if (result == null || result.provider() == null || !allows(request, result.id()))
            return null;
          return result.provider().source(result.id());
        }
      };
    }
  }
}
