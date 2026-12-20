package ie.gaus.rocksteady;

import ie.gaus.rocksteady.internal.modules.ModulePaths;
import ie.gaus.rocksteady.nativeapi.NativeModule;
import java.nio.file.Path;
import java.util.*;
import java.util.function.*;

/**
 * Supplies module source and resolves specifiers relative to the importing module. A map of source
 * texts can be used directly as a resolver with {@code sources::get}.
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
    SHADOW_IMPORT,
    REQUIRE_MAIN,
    REQUIRE,
    /** An optional diagnostic map. The importer is the generated source ID. */
    SOURCE_MAP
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
        request.kind() == Kind.ENTRY || request.kind() == Kind.REQUIRE_MAIN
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
    private final List<ModulePaths.Lookup> resolvers = new ArrayList<>();
    private final Map<String, String> aliases = new HashMap<>();
    private BiPredicate<Request, String> access = (request, id) -> true;
    private SourceMaps sourceMaps;

    private Builder() {}

    /** Only returning null continues to the next resolver. */
    public Builder custom(Function<Request, Resolution> resolver) {
      Objects.requireNonNull(resolver);
      resolvers.add((request, alias) -> resolver.apply(request));
      return this;
    }

    public Builder directory(String path) {
      return directory(Path.of(path));
    }

    /** Resolve files under this directory. Relative imports use the importing file's parent. */
    public Builder directory(Path directory) {
      resolvers.add(ModulePaths.directory(directory));
      return this;
    }

    public Builder classpath(String root) {
      var loader = Thread.currentThread().getContextClassLoader();
      return classpath(loader != null ? loader : ModuleResolver.class.getClassLoader(), root);
    }

    public Builder classpath(ClassLoader loader, String root) {
      resolvers.add(ModulePaths.classpath(loader, root));
      return this;
    }

    /** Redirect an exact specifier. Relative alias targets are rooted at a configured directory. */
    public Builder alias(String name, String target) {
      if (aliases.putIfAbsent(Objects.requireNonNull(name), Objects.requireNonNull(target)) != null)
        throw new IllegalArgumentException("Duplicate module alias " + name);
      return this;
    }

    public Builder nativeModule(String name, NativeModule module) {
      var nativeModule = Resolution.nativeModule(name, module);
      return custom(req -> name.equals(req.specifier()) ? nativeModule : null);
    }

    public Builder nativeModule(String name, NativeModule.Factory factory) {
      return nativeModule(name, NativeModule.perRealm(factory));
    }

    /** All policies must accept the original request and the resulting canonical ID. */
    public Builder allow(BiPredicate<Request, String> policy) {
      access = access.and(policy);
      return this;
    }

    /**
     * Remember map references when this resolver reads generated source. Scope this resolver and
     * its SourceMaps to the same set of source IDs. Diagnostic access uses the resolver supplied to
     * SourceMaps, independently of the policy for executable modules.
     */
    public Builder sourceMaps(SourceMaps maps) {
      sourceMaps = Objects.requireNonNull(maps);
      return this;
    }

    public ModuleResolver build() {
      var chain = List.copyOf(resolvers);
      var policy = access;
      var maps = sourceMaps;
      var redirects = new HashMap<String, String>();
      for (String name : aliases.keySet()) {
        String target = name;
        var seen = new HashSet<String>();
        while (aliases.containsKey(target)) {
          if (!seen.add(target)) throw new IllegalArgumentException("Cyclic module alias " + name);
          target = aliases.get(target);
        }
        redirects.put(name, target);
      }
      return new ModuleResolver() {
        @Override
        public Resolution resolve(Request request) {
          var target = redirects.get(request.specifier());
          if (target != null)
            request = new Request(request.importer(), target, request.kind(), request.attributes());
          for (var resolver : chain) {
            var result = resolver.resolve(request, target != null);
            if (result != null)
              return maps == null || request.kind() == Kind.SOURCE_MAP
                  ? result
                  : maps.track(result);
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
