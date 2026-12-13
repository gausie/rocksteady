package scriptajav;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Optional engine services. Only the factories are shared between realms. */
final class OptionalLibraries {
  private OptionalLibraries() {}

  interface Localized {
    String kind();
  }

  interface Locales {
    List<String> tags(Object input);

    Object compare(String left, String right, Object[] args);

    Object format(Object value, Object[] args);

    Object localDate(double time, String method, Object[] args);

    JsObject prototype(String kind);
  }

  interface Dates {
    JsObject fromDate(long millis);
  }

  interface LocaleFactory {
    Locales create(Realm realm);
  }

  interface DateFactory {
    Dates create(Realm realm);
  }

  private static final ClassLoader LOADER = OptionalLibraries.class.getClassLoader();
  static final LocaleFactory INTL;
  static final DateFactory TEMPORAL;

  // Core must load without these classes. BytecodeLinkageChecks checks the names in a full build.
  static final String INTL_FACTORY = "scriptajav.Intl$Factory";
  static final String TEMPORAL_FACTORY = "scriptajav.Temporal$Factory";
  static final String TIME_INTERFACE = "scriptajav.TemporalFields";

  static {
    Set<String> components = components();
    INTL = factory(components, "intl", INTL_FACTORY, LocaleFactory.class);
    TEMPORAL = factory(components, "temporal", TEMPORAL_FACTORY, DateFactory.class);
    if (INTL != null || TEMPORAL != null) {
      if (!components.isEmpty()
          && !components.contains("standalone")
          && !components.contains("time")) throw invalid("missing scriptajav-time");
      try {
        Class.forName(TIME_INTERFACE, false, LOADER);
      } catch (ClassNotFoundException e) {
        throw invalid("missing scriptajav-time");
      }
    }
  }

  private static LinkageError invalid(String reason) {
    return new LinkageError("Invalid Scriptajav installation: " + reason);
  }

  // Every published JAR contributes one descriptor. A direct javac build has none.
  private static Set<String> components() {
    var found = new HashSet<String>();
    String version = null;
    try {
      var resources = LOADER.getResources("META-INF/scriptajav/components");
      while (resources.hasMoreElements()) {
        var url = resources.nextElement();
        // The standalone JAR already identifies itself in its manifest.
        if (found.isEmpty()
            && !resources.hasMoreElements()
            && "scriptajav".equals(OptionalLibraries.class.getPackage().getImplementationTitle()))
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
      throw new LinkageError("Cannot read Scriptajav component descriptors", e);
    }
    if (found.contains("standalone")) {
      if (found.size() > 1) throw invalid("choose the standalone JAR or component JARs");
    } else if (!found.isEmpty() && !found.contains("core"))
      throw invalid("missing scriptajav-core");
    return found;
  }

  // Only these two engine factories are eligible. Resolve each once without initializing
  // its enclosing library, then construct fresh built-ins on first use in each realm.
  private static <T> T factory(
      Set<String> installed, String part, String className, Class<T> type) {
    boolean expected = installed.contains("standalone") || installed.contains(part);
    try {
      Class<?> impl = Class.forName(className, false, LOADER);
      if (!expected && !installed.isEmpty()) throw invalid("unexpected scriptajav-" + part);
      if (impl.getClassLoader() != LOADER)
        throw invalid("scriptajav-" + part + " must share the core class loader");
      return impl.asSubclass(type).getDeclaredConstructor().newInstance();
    } catch (ClassNotFoundException e) {
      if (!expected) return null;
      throw invalid("missing factory for scriptajav-" + part);
    } catch (ReflectiveOperationException | ClassCastException e) {
      throw new LinkageError("Cannot load scriptajav-" + part, e);
    }
  }
}
