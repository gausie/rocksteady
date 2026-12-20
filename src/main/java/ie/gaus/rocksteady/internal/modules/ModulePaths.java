package ie.gaus.rocksteady.internal.modules;

import ie.gaus.rocksteady.ModuleResolver;
import ie.gaus.rocksteady.ModuleResolver.Request;
import ie.gaus.rocksteady.ModuleResolver.Resolution;
import ie.gaus.rocksteady.internal.diagnostics.SourceMap;
import ie.gaus.rocksteady.internal.runtime.GuestException;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Explicit roots for host-configured modules. A lookup returns a lazy provider. */
public final class ModulePaths {
  private static final String CLASSPATH = "classpath:/";

  private ModulePaths() {}

  @FunctionalInterface
  public interface Lookup {
    Resolution resolve(Request request, boolean alias);
  }

  private static GuestException denied() {
    return new GuestException("ResolutionError", "Invalid or inaccessible module path");
  }

  private static void validate(String specifier) {
    if (specifier.startsWith("/")
        || specifier.indexOf('\\') >= 0
        || specifier.indexOf(0) >= 0
        || specifier.contains(":")) throw denied();
  }

  private static boolean relative(String specifier) {
    return specifier.startsWith("./") || specifier.startsWith("../");
  }

  private static boolean scheme(String name) {
    // Host-defined schemes belong to other providers. Reject drive letters as paths.
    return name.indexOf(':') > 1 && name.indexOf('/') < 0;
  }

  private interface Reader {
    InputStream open() throws IOException;
  }

  private static Resolution resource(String id, boolean map, Reader reader) {
    return Resolution.from(
        id,
        new ModuleResolver() {
          @Override
          public byte[] bytes(String ignored) {
            try (var stream = reader.open()) {
              if (!map) return stream.readAllBytes();
              byte[] data = stream.readNBytes(SourceMap.LIMIT + 1);
              if (data.length > SourceMap.LIMIT) throw denied();
              return data;
            } catch (IOException e) {
              throw denied();
            }
          }

          @Override
          public String source(String ignored) {
            try {
              return StandardCharsets.UTF_8
                  .newDecoder()
                  .decode(ByteBuffer.wrap(bytes(id)))
                  .toString();
            } catch (IOException e) {
              throw new GuestException("ResolutionError", "Module source is not UTF-8");
            }
          }
        });
  }

  private static Resolution localFile(String id, Path path, Path root, Request request)
      throws IOException {
    Path real = path.toRealPath();
    if (!real.startsWith(root) || !Files.isRegularFile(real)) throw denied();
    return resource(
        id == null ? real.toString() : id,
        request.kind() == ModuleResolver.Kind.SOURCE_MAP,
        () -> {
          // A policy callback can run between resolution and opening the source.
          if (!path.toRealPath().equals(real) || !Files.isRegularFile(real)) throw denied();
          return Files.newInputStream(real, LinkOption.NOFOLLOW_LINKS);
        });
  }

  private static void checkMissing(Path target, Path root) {
    // A missing child of an escaping or dangling symlink must not fall through.
    Path parent = target;
    while (parent != null && !Files.exists(parent, LinkOption.NOFOLLOW_LINKS))
      parent = parent.getParent();
    try {
      if (parent == null || !parent.toRealPath().startsWith(root)) throw denied();
    } catch (IOException e) {
      throw denied();
    }
  }

  /** The explicit Path API permits only relative dependencies of its real entry. */
  public static final class FileEntry implements ModuleResolver {
    private final Path path;
    private final String source;

    public FileEntry(RuntimeRealm realm, Path realPath) throws IOException {
      this.path = realPath;
      String id = path.toString();
      if (realm.configuredModules != null) {
        ModuleAccess.suppliedEntry(realm, realm.configuredModules, id);
        if (!path.toRealPath().equals(path)) throw denied();
      }
      if (id.endsWith(".tsx") || id.endsWith(".d.ts"))
        throw new GuestException("SyntaxError", "Unsupported TypeScript file " + id);
      source = Files.readString(path);
    }

    public void runModule(RuntimeRealm realm) {
      new ModuleGraph(realm, this).loadFile(path.toString());
    }

    @Override
    public String source(String id) {
      return path.toString().equals(id) ? source : null;
    }

    @Override
    public Resolution resolve(Request request) {
      if (!relative(request.specifier()) || request.importer() == null) return null;
      try {
        Path target = Path.of(request.importer()).resolveSibling(request.specifier());
        return localFile(null, target, path.getParent(), request);
      } catch (IOException | InvalidPathException e) {
        throw denied();
      }
    }
  }

  public static Lookup directory(Path directory) {
    final Path root;
    try {
      root = directory.toRealPath();
      if (!Files.isDirectory(root)) throw new IllegalArgumentException("Expected a directory");
    } catch (IOException e) {
      throw new IllegalArgumentException("Cannot open module directory", e);
    }
    return (request, alias) -> {
      String name = request.specifier();
      if (scheme(name)) return null;
      validate(name);
      Path base = root;
      String importer = request.importer();
      if (!alias
          && importer != null
          && (relative(name) || request.kind() == ModuleResolver.Kind.SOURCE_MAP)) {
        if (importer.startsWith(CLASSPATH)) return null;
        Path from = Path.of(importer);
        if (from.isAbsolute() && !from.startsWith(root)) return null;
        if (from.getParent() != null) base = root.resolve(from.getParent());
      }
      Path target = base.resolve(name).normalize();
      if (!target.startsWith(root)) throw denied();
      try {
        return localFile(null, target, root, request);
      } catch (NoSuchFileException missing) {
        checkMissing(target, root);
        return null;
      } catch (IOException e) {
        throw denied();
      }
    };
  }

  public static Lookup classpath(ClassLoader loader, String directory) {
    Objects.requireNonNull(loader);
    String folder = directory.startsWith("/") ? directory.substring(1) : directory;
    if (folder.startsWith("/")
        || folder.contains("\\")
        || folder.contains(":")
        || folder.contains("%")
        || folder.contains("?")
        || folder.contains("#")
        || Arrays.asList(folder.split("/")).contains(".."))
      throw new IllegalArgumentException("Invalid classpath root");
    String prefix = folder.isEmpty() || folder.endsWith("/") ? folder : folder + "/";
    String root = CLASSPATH + prefix;
    return (request, alias) -> {
      String name = request.specifier();
      if (scheme(name)) return null;
      validate(name);
      if (name.contains("%") || name.contains("?") || name.contains("#")) throw denied();
      String importer = request.importer();
      if (!alias
          && importer != null
          && (relative(name) || request.kind() == ModuleResolver.Kind.SOURCE_MAP)) {
        if (importer.startsWith(CLASSPATH)) {
          if (!importer.startsWith(root)) return null;
          name = importer.substring(root.length(), importer.lastIndexOf('/') + 1) + name;
        } else if (Path.of(importer).isAbsolute()) return null;
      }
      Deque<String> parts = new ArrayDeque<>();
      for (String part : name.split("/")) {
        if (part.equals(".") || part.isEmpty()) continue;
        if (part.equals("..")) {
          if (parts.isEmpty()) throw denied();
          parts.removeLast();
        } else parts.addLast(part);
      }
      if (parts.isEmpty()) throw denied();
      String key = prefix + String.join("/", parts);
      URL resource = loader.getResource(key);
      if (resource == null) return null;
      if (resource.getProtocol().equals("file")) {
        try {
          var path = Path.of(resource.toURI());
          Path base = path;
          for (int i = 0; i < parts.size(); i++) base = base.getParent();
          return localFile(CLASSPATH + key, path, base.toRealPath(), request);
        } catch (IOException | URISyntaxException e) {
          throw denied();
        }
      }
      return resource(
          CLASSPATH + key, request.kind() == ModuleResolver.Kind.SOURCE_MAP, resource::openStream);
    };
  }
}
