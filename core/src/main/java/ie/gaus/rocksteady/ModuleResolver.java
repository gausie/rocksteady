package ie.gaus.rocksteady;

import ie.gaus.rocksteady.internal.modules.ModulePaths;
import ie.gaus.rocksteady.nativeapi.NativeModule;
import java.nio.file.Path;
import java.util.*;
import java.util.function.*;

/// Finds and reads the modules a realm loads: ES module imports, CommonJS `require` calls and
/// entries loaded from Java.
///
/// The simplest resolver is a lambda from module ID to source text, such as a map's `get`. It
/// treats every specifier as an ID and returns `null` for modules it does not have:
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
/// ## How a module is loaded
///
/// 1. [#resolve(Request)] turns the request into a [Resolution]: a canonical ID plus where the
///    module comes from. Two requests that resolve to the same ID share one module instance within
///    a graph.
/// 2. [#allows(Request, String)] decides whether the request may load that ID. It is checked before
///    any source is read, every time, including for modules already loaded.
/// 3. The engine reads the source from the resolution's provider and compiles it.
///
/// Implementations must be thread-safe if they are shared between realms on different threads.
@FunctionalInterface
public interface ModuleResolver {
  /// Returns the source text for a module ID.
  ///
  /// @param id a canonical module ID
  /// @return the source text, or `null` if there is no such module
  String source(String id);

  /// Tells whether `import source` may give scripts an opaque source object for this module. Off by
  /// default.
  ///
  /// @param id a canonical module ID
  /// @return `true` to allow source phase imports of the module
  default boolean hasSourceObject(String id) {
    return false;
  }

  /// Returns the module's raw bytes, for imports `with {type: "bytes"}`. By default this encodes
  /// [#source(String)] as UTF-8.
  ///
  /// @param id a canonical module ID
  /// @return the bytes, or `null` if there is no such module
  default byte[] bytes(String id) {
    String text = source(id);
    return text == null ? null : text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
  }

  /// Turns a specifier into a module ID. Called by the default [#resolve(Request)] for imports and
  /// `require` calls, but not for entries loaded from Java. By default the specifier is the ID.
  ///
  /// @param from the ID of the importing module
  /// @param specifier the specifier as written in the source
  /// @return the module ID, or `null` if the specifier cannot be resolved
  default String resolve(String from, String specifier) {
    return specifier;
  }

  /// What caused a module request.
  enum Kind {
    /// An ES module entry loaded from Java, by [Realm#runModule].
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
    /// A CommonJS entry loaded from Java, by [Realm#requireMain].
    REQUIRE_MAIN,
    /// `require('x')`.
    REQUIRE,
    /// A source map lookup by [SourceMaps]. The importer is the ID of the generated script.
    SOURCE_MAP
  }

  /// A request to load a module.
  ///
  /// @param importer the ID of the requesting module, or `null` for entries loaded from Java
  /// @param specifier the specifier as written, or the ID passed from Java
  /// @param kind what caused the request
  /// @param attributes the import attributes, such as `type: "json"`
  record Request(String importer, String specifier, Kind kind, Map<String, String> attributes) {
    /// Creates a request, copying the attributes.
    ///
    /// @throws NullPointerException if `specifier`, `kind` or `attributes` is null
    public Request {
      Objects.requireNonNull(specifier);
      Objects.requireNonNull(kind);
      attributes = Map.copyOf(attributes);
    }

    /// Returns the `type` import attribute, such as `"json"`, `"text"` or `"bytes"`.
    ///
    /// @return the type, or `null` for a JavaScript module
    public String type() {
      return attributes.get("type");
    }
  }

  /// The outcome of resolving a request: a canonical module ID and where the module comes from.
  /// Exactly one of `provider` and `module` is set.
  ///
  /// @param id the canonical module ID
  /// @param provider reads the module's source, or `null` for a native module
  /// @param module the native module, or `null` for a source module
  record Resolution(String id, ModuleResolver provider, NativeModule module) {
    /// Creates a resolution.
    ///
    /// @throws NullPointerException if `id` is null
    /// @throws IllegalArgumentException unless exactly one of `provider` and `module` is set
    public Resolution {
      Objects.requireNonNull(id);
      if ((provider == null) == (module == null))
        throw new IllegalArgumentException("Expected one module provider");
    }

    /// Resolves to a source module read from `provider`. Reading is deferred until access has been
    /// checked.
    ///
    /// @param id the canonical module ID
    /// @param provider reads the module's source
    /// @return the resolution
    public static Resolution from(String id, ModuleResolver provider) {
      return new Resolution(id, provider, null);
    }

    /// Resolves to a source module whose text is already known.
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

  /// Resolves a request without reading the module.
  ///
  /// By default, entries loaded from Java use their specifier as the ID, other requests go through
  /// [#resolve(String, String)], and the source is read with [#source(String)].
  ///
  /// @param request the request
  /// @return the resolution, or `null` if this resolver cannot resolve the request. The load then
  ///   fails with a [JsException] of kind `RESOLUTION`.
  default Resolution resolve(Request request) {
    String id =
        request.kind() == Kind.ENTRY || request.kind() == Kind.REQUIRE_MAIN
            ? request.specifier()
            : resolve(request.importer(), request.specifier());
    return id == null ? null : Resolution.from(id, this);
  }

  /// Decides whether a request may load the module it resolved to. Called on every load, before the
  /// source is read, a native module is instantiated or an already loaded module is returned.
  /// Allows everything by default.
  ///
  /// @param request the original request
  /// @param id the canonical ID it resolved to
  /// @return `true` to allow the load; `false` fails it with a [JsException] of kind `RESOLUTION`
  default boolean allows(Request request, String id) {
    return true;
  }

  /// Starts building a resolver from directories, classpath roots, native modules and custom
  /// resolvers.
  ///
  /// @return a new builder
  static Builder builder() {
    return new Builder();
  }

  /// Builds a [ModuleResolver] from a chain of sources and an access policy.
  ///
  /// Sources are tried in the order they were added; the first to resolve a request wins.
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
  /// Specifiers must be exact and include file extensions: there is no `node_modules` lookup or
  /// extension probing. Files are read as UTF-8.
  final class Builder {
    private final List<ModulePaths.Lookup> resolvers = new ArrayList<>();
    private final Map<String, String> aliases = new HashMap<>();
    private BiPredicate<Request, String> access = (request, id) -> true;
    private SourceMaps sourceMaps;

    private Builder() {}

    /// Adds a resolver function. If it returns `null`, the next source is tried. Once it returns a
    /// resolution, the load either succeeds with it or fails.
    ///
    /// @param resolver resolves requests
    /// @return this builder
    public Builder custom(Function<Request, Resolution> resolver) {
      Objects.requireNonNull(resolver);
      resolvers.add((request, alias) -> resolver.apply(request));
      return this;
    }

    /// Adds another resolver, such as a lambda from module ID to source text. If its
    /// [ModuleResolver#resolve(Request)] returns `null`, the next source is tried.
    ///
    /// A resolver that only implements [ModuleResolver#source(String)] claims every request, so add
    /// it last.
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
    /// Entries and bare specifiers are paths relative to the directory; relative specifiers such as
    /// `./x.js` are relative to the importing file. Module IDs are real file paths. Paths that
    /// leave the directory, including through symbolic links, are rejected.
    ///
    /// @param directory the directory
    /// @return this builder
    /// @throws IllegalArgumentException if `directory` is not a readable directory
    public Builder directory(Path directory) {
      resolvers.add(ModulePaths.directory(directory));
      return this;
    }

    /// Adds classpath resources under `root`, loaded with the thread's context class loader. See
    /// [#classpath(ClassLoader, String)].
    ///
    /// @param root the resource path prefix, such as `/scripts`
    /// @return this builder
    public Builder classpath(String root) {
      var loader = Thread.currentThread().getContextClassLoader();
      return classpath(loader != null ? loader : ModuleResolver.class.getClassLoader(), root);
    }

    /// Adds classpath resources under `root`. Module IDs have the form `classpath:/root/name.js`.
    /// Relative specifiers are relative to the importing resource.
    ///
    /// @param loader loads the resources
    /// @param root the resource path prefix, such as `/scripts`
    /// @return this builder
    public Builder classpath(ClassLoader loader, String root) {
      resolvers.add(ModulePaths.classpath(loader, root));
      return this;
    }

    /// Redirects an exact specifier to another. A relative target is resolved against the
    /// configured directories and classpath roots, not against the importing module. Access
    /// policies see the original specifier.
    ///
    /// @param name the specifier to redirect
    /// @param target the specifier to load instead
    /// @return this builder
    /// @throws IllegalArgumentException if `name` already has an alias
    public Builder alias(String name, String target) {
      if (aliases.putIfAbsent(Objects.requireNonNull(name), Objects.requireNonNull(target)) != null)
        throw new IllegalArgumentException("Duplicate module alias " + name);
      return this;
    }

    /// Adds a native module under an exact specifier.
    ///
    /// @param name the specifier, which is also the module ID
    /// @param module the native module
    /// @return this builder
    public Builder nativeModule(String name, NativeModule module) {
      var nativeModule = Resolution.nativeModule(name, module);
      return custom(req -> name.equals(req.specifier()) ? nativeModule : null);
    }

    /// Adds a native module created separately for each realm, on its first permitted load. If the
    /// factory throws, it is tried again on the next load.
    ///
    /// @param name the specifier, which is also the module ID
    /// @param factory creates the module for a realm
    /// @return this builder
    public Builder nativeModule(String name, NativeModule.Factory factory) {
      return nativeModule(name, NativeModule.perRealm(factory));
    }

    /// Adds an access policy. A load is allowed only if every policy accepts it. See
    /// [ModuleResolver#allows].
    ///
    /// @param policy tests the original request and the canonical ID it resolved to
    /// @return this builder
    public Builder allow(BiPredicate<Request, String> policy) {
      access = access.and(policy);
      return this;
    }

    /// Records `sourceMappingURL` comments in the sources this resolver reads, so `maps` can later
    /// translate stack frames. Reading the maps themselves is governed by the resolver given to
    /// [SourceMaps], not by this one.
    ///
    /// @param maps where to record source map references
    /// @return this builder
    public Builder sourceMaps(SourceMaps maps) {
      sourceMaps = Objects.requireNonNull(maps);
      return this;
    }

    /// Creates the resolver. The builder can be reused afterwards.
    ///
    /// @return the resolver
    /// @throws IllegalArgumentException if aliases form a cycle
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
