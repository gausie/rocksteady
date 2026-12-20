package ie.gaus.rocksteady.internal.runtime;

import ie.gaus.rocksteady.internal.objects.JsObject;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Optional engine services. Only the factories are shared between realms. */
public final class OptionalLibraries {
  private OptionalLibraries() {}

  public interface Localized {
    String kind();
  }

  public interface Locales {
    public List<String> tags(Object input);

    public Object compare(String left, String right, Object[] args);

    public Object format(Object value, Object[] args);

    public Object localDate(double time, String method, Object[] args);

    public JsObject prototype(String kind);
  }

  public interface Dates {
    public JsObject fromDate(long millis);
  }

  public interface LocaleFactory {
    Locales create(RuntimeRealm realm);
  }

  public interface DateFactory {
    Dates create(RuntimeRealm realm);
  }

  private static final ClassLoader LOADER = OptionalLibraries.class.getClassLoader();
  public static final LocaleFactory INTL;
  public static final DateFactory TEMPORAL;

  static {
    Set<String> components = components();
    if ((components.contains("intl") || components.contains("temporal"))
        && !components.contains("time")) throw invalid("missing rocksteady-time");
    INTL = factory(components, "intl", LocaleFactory.class);
    TEMPORAL = factory(components, "temporal", DateFactory.class);
  }

  private static LinkageError invalid(String reason) {
    return new LinkageError("Invalid Rocksteady installation: " + reason);
  }

  // Every published JAR contributes one descriptor. A direct javac build has none.
  private static Set<String> components() {
    var found = new HashSet<String>();
    String version = null;
    try {
      var resources = LOADER.getResources("META-INF/rocksteady/components");
      while (resources.hasMoreElements()) {
        var url = resources.nextElement();
        // The standalone JAR already identifies itself in its manifest.
        if (found.isEmpty()
            && !resources.hasMoreElements()
            && "rocksteady".equals(OptionalLibraries.class.getPackage().getImplementationTitle()))
          return Set.of("standalone");
        try (var in = url.openStream()) {
          String line = new String(in.readAllBytes(), StandardCharsets.UTF_8).strip();
          int space = line.indexOf(' ');
          if (space < 1 || space == line.length() - 1) throw invalid("bad descriptor at " + url);
          String part = line.substring(0, space), current = line.substring(space + 1);
          if (!Set.of("standalone", "core", "time", "intl", "temporal").contains(part))
            throw invalid("unknown component " + part);
          if (version != null && !version.equals(current))
            throw invalid("mixed versions " + version + " and " + current);
          if (!found.add(part)) throw invalid("duplicate " + part);
          version = current;
        }
      }
    } catch (IOException e) {
      throw new LinkageError("Cannot read Rocksteady component descriptors", e);
    }
    if (found.contains("standalone")) {
      if (found.size() > 1) throw invalid("choose the standalone JAR or component JARs");
    } else if (!found.isEmpty() && !found.contains("core"))
      throw invalid("missing rocksteady-core");
    return found;
  }

  private static <T> T factory(Set<String> installed, String part, Class<T> type) {
    var providers = java.util.ServiceLoader.load(type, LOADER).iterator();
    if (!providers.hasNext()) {
      if (installed.contains("standalone") || installed.contains(part))
        throw invalid("missing factory for rocksteady-" + part);
      return null;
    }
    if (!installed.isEmpty() && !installed.contains("standalone") && !installed.contains(part))
      throw invalid("unexpected rocksteady-" + part);
    T provider = providers.next();
    if (provider.getClass().getClassLoader() != LOADER)
      throw invalid("rocksteady-" + part + " must share the core class loader");
    if (providers.hasNext()) throw invalid("duplicate factory for rocksteady-" + part);
    return provider;
  }
}
