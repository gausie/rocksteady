package ie.gaus.rocksteady;

import ie.gaus.rocksteady.internal.modules.ModulePaths;
import ie.gaus.rocksteady.nativeapi.NativeModule;
import java.nio.file.Path;
import java.util.*;
import java.util.function.*;

/// Finds and reads the modules that a realm loads: ES module imports, CommonJS `require` calls and
/// entries that Java loads.
///
/// The simplest resolver is a lambda that changes a module ID into source text, for example the
/// `get` method of a map. This resolver uses each specifier as an ID. It returns `null` for a
/// module that it does not have:
///
/// {@snippet :
/// var sources = Map.of(
///     "main", "import {rate} from 'tax'; export const total = 100 * rate;",
///     "tax", "export const rate = 1.08;");
/// var exports = new Realm().runModule("main", sources::get);
/// }
///
/// For files, classpath resources, aliases, native modules and access control, use [#builder()].
///
/// ## How the engine loads a module
///
/// 1. [#resolve(Request)] changes the request into a [Resolution]. The resolution has a canonical
///    ID, and a provider or a native module. Two requests that resolve to the same ID share one
///    module instance in a graph.
/// 2. [#allows(Request, String)] decides if the request can load that ID. The engine calls this
///    method on each load, before it reads a source. It also calls it for modules that it loaded
///    before.
/// 3. The engine reads the source from the provider of the resolution and compiles it.
///
/// If realms on different threads share an implementation, the implementation must be thread-safe.
@FunctionalInterface
public interface ModuleResolver {
  /// Returns the source text for a module ID.
  ///
  /// @param id a canonical module ID
  /// @return the source text, or `null` if there is no such module
  String source(String id);

  /// Tells if `import source` can give scripts an opaque source object for this module. The default
  /// is `false`.
  ///
  /// @param id a canonical module ID
  /// @return `true` to permit source phase imports of the module
  default boolean hasSourceObject(String id) {
    return false;
  }

  /// Returns the raw bytes of the module, for imports `with {type: "bytes"}`. The default
  /// implementation encodes [#source(String)] as UTF-8.
  ///
  /// @param id a canonical module ID
  /// @return the bytes, or `null` if there is no such module
  default byte[] bytes(String id) {
    String text = source(id);
    return text == null ? null : text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
  }

  /// Changes a specifier into a module ID. The default [#resolve(Request)] calls this method for
  /// imports and `require` calls, but not for entries that Java loads. The default implementation
  /// returns the specifier as the ID.
  ///
  /// @param from the ID of the module that imports
  /// @param specifier the specifier as the source shows it
  /// @return the module ID, or `null` if the resolver cannot resolve the specifier
  default String resolve(String from, String specifier) {
    return specifier;
  }

  /// The cause of a module request.
  enum Kind {
    /// An ES module entry that Java loads with [Realm#runModule].
    ENTRY,
    /// `import ... from 'x'`.
    STATIC_IMPORT,
    /// `export ... from 'x'`.
    RE_EXPORT,
    /// `import defer * as ns from 'x'`.
    DEFERRED_IMPORT,
    /// `import source s from 'x'`.
    SOURCE_IMPORT,
    /// `import('x')`.
    DYNAMIC_IMPORT,
    /// `import.defer('x')`.
    DYNAMIC_DEFERRED_IMPORT,
    /// `import.source('x')`.
    DYNAMIC_SOURCE_IMPORT,
    /// `ShadowRealm.prototype.importValue`.
    SHADOW_IMPORT,
    /// A CommonJS entry that Java loads with [Realm#requireMain].
    REQUIRE_MAIN,
    /// `require('x')`.
    REQUIRE,
    /// A source map lookup by [SourceMaps]. The importer is the ID of the generated script.
    SOURCE_MAP
  }

  /// A request to load a module.
  ///
  /// @param importer the ID of the module that makes the request, or `null` for entries that Java
  ///   loads
  /// @param specifier the specifier as the source shows it, or the ID that Java gives
  /// @param kind the cause of the request
  /// @param attributes the import attributes, for example `type: "json"`
  record Request(String importer, String specifier, Kind kind, Map<String, String> attributes) {
    /// Creates a request and copies the attributes.
    ///
    /// @throws NullPointerException if `specifier`, `kind` or `attributes` is null
    public Request {
      Objects.requireNonNull(specifier);
      Objects.requireNonNull(kind);
      attributes = Map.copyOf(attributes);
    }

    /// Returns the `type` import attribute, for example `"json"`, `"text"` or `"bytes"`.
    ///
    /// @return the type, or `null` for a JavaScript module
    public String type() {
      return attributes.get("type");
    }
  }

  /// The result when a resolver resolves a request: a canonical module ID, and a provider or a
  /// native module. Exactly one of `provider` and `module` has a value.
  ///
  /// @param id the canonical module ID
  /// @param provider reads the source of the module, or `null` for a native module
  /// @param module the native module, or `null` for a source module
  record Resolution(String id, ModuleResolver provider, NativeModule module) {
    /// Creates a resolution.
    ///
    /// @throws NullPointerException if `id` is null
    /// @throws IllegalArgumentException if not exactly one of `provider` and `module` has a value
    public Resolution {
      Objects.requireNonNull(id);
      if ((provider == null) == (module == null))
        throw new IllegalArgumentException("Expected one module provider");
    }

    /// Resolves to a source module that `provider` reads. The engine reads the source only after
    /// the access check.
    ///
    /// @param id the canonical module ID
    /// @param provider reads the module's source
    /// @return the resolution
    public static Resolution from(String id, ModuleResolver provider) {
      return new Resolution(id, provider, null);
    }

    /// Resolves to a source module with source text that you know already.
    ///
    /// @param id the canonical module ID
    /// @param text the source text
    /// @return the resolution
    public static Resolution source(String id, String text) {
      Objects.requireNonNull(text);
      return from(id, ignored -> text);
    }

    /// Resolves to a native module.
    ///
    /// @param id the canonical module ID
    /// @param module the native module
    /// @return the resolution
    public static Resolution nativeModule(String id, NativeModule module) {
      return new Resolution(id, null, module);
    }
  }

  /// Resolves a request, but does not read the module.
  ///
  /// The default implementation uses the specifier as the ID for entries that Java loads. For other
  /// requests, it calls [#resolve(String, String)]. The engine then reads the source with
  /// [#source(String)].
  ///
  /// @param request the request
  /// @return the resolution, or `null` if this resolver cannot resolve the request. In that case,
  ///   the load fails with a [JsException] of kind `RESOLUTION`.
  default Resolution resolve(Request request) {
    String id =
        request.kind() == Kind.ENTRY || request.kind() == Kind.REQUIRE_MAIN
            ? request.specifier()
            : resolve(request.importer(), request.specifier());
    return id == null ? null : Resolution.from(id, this);
  }

  /// Decides if a request can load the module that it resolved to. The engine calls this method on
  /// each load. It calls it before it reads the source, makes an instance of a native module or
  /// returns a module that it loaded before. The default implementation permits all loads.
  ///
  /// @param request the original request
  /// @param id the canonical ID that the request resolved to
  /// @return `true` to permit the load, or `false` to make the load fail with a [JsException] of
  ///   kind `RESOLUTION`
  default boolean allows(Request request, String id) {
    return true;
  }

  /// Starts a builder that makes a resolver from directories, classpath roots, native modules and
  /// custom resolvers.
  ///
  /// @return a new builder
  static Builder builder() {
    return new Builder();
  }

  /// Builds a [ModuleResolver] from a chain of lookups and an access policy.
  ///
  /// The resolver tries the lookups in the sequence that you added them. The first lookup that
  /// resolves a request gives the result.
  ///
  /// {@snippet :
  /// var modules = ModuleResolver.builder()
  ///     .alias("@rates", "./rates.ts")
  ///     .directory(Path.of("scripts"))
  ///     .classpath("/shared")
  ///     .allow((request, id) -> !id.endsWith("private.ts"))
  ///     .build();
  /// var realm = Realm.builder().modules(modules).build();
  /// var exports = realm.runModule("main.ts");
  /// }
  ///
  /// Specifiers must be exact and must include file extensions. The resolver does not look in
  /// `node_modules` and does not try other extensions. The resolver reads files as UTF-8.
  final class Builder {
    private final List<ModulePaths.Lookup> resolvers = new ArrayList<>();
    private final Map<String, String> aliases = new HashMap<>();
    private BiPredicate<Request, String> access = (request, id) -> true;
    private SourceMaps sourceMaps;

    private Builder() {}

    /// Adds a resolver function. If the function returns `null`, the resolver tries the next
    /// lookup. If the function returns a resolution, the resolver does not try other lookups. The
    /// load then succeeds or fails with that resolution.
    ///
    /// @param resolver resolves requests
    /// @return this builder
    public Builder custom(Function<Request, Resolution> resolver) {
      Objects.requireNonNull(resolver);
      resolvers.add((request, alias) -> resolver.apply(request));
      return this;
    }

    /// Adds a different resolver, for example a lambda that changes a module ID into source text.
    /// If its [ModuleResolver#resolve(Request)] returns `null`, the resolver tries the next lookup.
    ///
    /// A resolver that implements only [ModuleResolver#source(String)] accepts all requests. Thus,
    /// add it last.
    ///
    /// @param resolver the resolver to consult
    /// @return this builder
    public Builder resolver(ModuleResolver resolver) {
      Objects.requireNonNull(resolver);
      resolvers.add((request, alias) -> resolver.resolve(request));
      return this;
    }

    /// Adds a directory of module files. See [#directory(Path)].
    ///
    /// @param path the directory
    /// @return this builder
    public Builder directory(String path) {
      return directory(Path.of(path));
    }

    /// Adds a directory of module files.
    ///
    /// Entries and bare specifiers are paths relative to the directory. Relative specifiers, for
    /// example `./x.js`, are relative to the file that imports. Module IDs are real file paths. The
    /// resolver rejects paths that go out of the directory, also through symbolic links.
    ///
    /// @param directory the directory
    /// @return this builder
    /// @throws IllegalArgumentException if `directory` is not a readable directory
    public Builder directory(Path directory) {
      resolvers.add(ModulePaths.directory(directory));
      return this;
    }

    /// Adds classpath resources below `root`. The context class loader of the current thread loads
    /// them. See [#classpath(ClassLoader, String)].
    ///
    /// @param root the resource path prefix, such as `/scripts`
    /// @return this builder
    public Builder classpath(String root) {
      var loader = Thread.currentThread().getContextClassLoader();
      return classpath(loader != null ? loader : ModuleResolver.class.getClassLoader(), root);
    }

    /// Adds classpath resources below `root`. Module IDs have the form `classpath:/root/name.js`.
    /// Relative specifiers are relative to the resource that imports.
    ///
    /// @param loader the class loader that loads the resources
    /// @param root the resource path prefix, such as `/scripts`
    /// @return this builder
    public Builder classpath(ClassLoader loader, String root) {
      resolvers.add(ModulePaths.classpath(loader, root));
      return this;
    }

    /// Sends an exact specifier to a different specifier. The resolver resolves a relative target
    /// against the configured directories and classpath roots, not against the module that imports.
    /// Access policies see the original specifier.
    ///
    /// @param name the specifier to send to a different specifier
    /// @param target the specifier that the resolver loads instead
    /// @return this builder
    /// @throws IllegalArgumentException if `name` has an alias already
    public Builder alias(String name, String target) {
      if (aliases.putIfAbsent(Objects.requireNonNull(name), Objects.requireNonNull(target)) != null)
        throw new IllegalArgumentException("Duplicate module alias " + name);
      return this;
    }

    /// Adds a native module with an exact specifier.
    ///
    /// @param name the specifier, which is also the module ID
    /// @param module the native module
    /// @return this builder
    public Builder nativeModule(String name, NativeModule module) {
      var nativeModule = Resolution.nativeModule(name, module);
      return custom(req -> name.equals(req.specifier()) ? nativeModule : null);
    }

    /// Adds a native module that the factory makes separately for each realm, on the first
    /// permitted load in that realm. If the factory throws an exception, the engine calls the
    /// factory again on the next load.
    ///
    /// @param name the specifier, which is also the module ID
    /// @param factory makes the module for a realm
    /// @return this builder
    public Builder nativeModule(String name, NativeModule.Factory factory) {
      return nativeModule(name, NativeModule.perRealm(factory));
    }

    /// Adds an access policy. The resolver permits a load only if all policies accept it. See
    /// [ModuleResolver#allows].
    ///
    /// @param policy tests the original request and the canonical ID that it resolved to
    /// @return this builder
    public Builder allow(BiPredicate<Request, String> policy) {
      access = access.and(policy);
      return this;
    }

    /// Records the `sourceMappingURL` comments in the sources that this resolver reads. Then `maps`
    /// can translate stack frames. The resolver that you give to [SourceMaps] controls how the
    /// engine reads the maps. This resolver does not control it.
    ///
    /// @param maps the object that records the source map references
    /// @return this builder
    public Builder sourceMaps(SourceMaps maps) {
      sourceMaps = Objects.requireNonNull(maps);
      return this;
    }

    /// Makes the resolver. You can use the builder again after this call.
    ///
    /// @return the resolver
    /// @throws IllegalArgumentException if the aliases make a cycle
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
