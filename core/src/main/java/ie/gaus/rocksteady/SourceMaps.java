package ie.gaus.rocksteady;

import ie.gaus.rocksteady.ModuleResolver.Kind;
import ie.gaus.rocksteady.ModuleResolver.Request;
import ie.gaus.rocksteady.ModuleResolver.Resolution;
import ie.gaus.rocksteady.internal.diagnostics.SourceMap;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;

/// Uses source maps to translate stack frames in generated JavaScript to the original sources.
///
/// A script identifies its map with a `//# sourceMappingURL=` comment at its end. This class
/// records these references when the engine loads the scripts. It reads and decodes the maps only
/// when you call [#original(List)].
///
/// {@snippet :
/// var maps = new SourceMaps(ModuleResolver.builder()
///     .directory(root)
///     .allow((request, id) -> id.endsWith(".map") || request.specifier().startsWith("data:"))
///     .build());
/// var scripts = ModuleResolver.builder().directory(root).sourceMaps(maps).build();
/// var realm = Realm.builder().modules(scripts).captureStack().build();
/// try {
///   realm.runModule("bundle.js");
/// } catch (JsException e) {
///   for (var frame : maps.original(e.frames())) System.err.println("    at " + frame);
/// }
/// }
///
/// The resolver that you give to the constructor reads map files, with requests of kind
/// [ModuleResolver.Kind#SOURCE_MAP]. Its access policy applies to maps, separately from the policy
/// for modules. For an inline `data:` map, this class calls the policy with the data URL as the
/// specifier and the ID of the generated script. This class uses the original sources that a map
/// names only as labels. It never reads them.
///
/// This class supports only version 3 maps with flat mappings. It does not support index maps. Use
/// an instance on one thread only.
public final class SourceMaps {
  private final ModuleResolver resolver;
  private final Map<String, String> references = new HashMap<>();

  /// Creates an empty set of references.
  ///
  /// @param resolver reads map files and decides which map files this class can read
  public SourceMaps(ModuleResolver resolver) {
    this.resolver = Objects.requireNonNull(resolver);
  }

  /// Records the source map reference of a script that you give directly, for example to
  /// [Realm#runCommand]. This class records scripts automatically if a resolver that
  /// [ModuleResolver.Builder#sourceMaps] configured reads them. If you register an ID again, the
  /// new reference replaces the old reference.
  ///
  /// @param id the ID that the script runs with
  /// @param source the exact source text that runs
  public void register(String id, String source) {
    Objects.requireNonNull(id);
    String link = reference(source);
    if (link == null) references.remove(id);
    else references.put(id, link);
  }

  // The normal module access check must run before we register anything.
  Resolution track(Resolution input) {
    if (input.provider() == null) return input;
    var provider = input.provider();
    return Resolution.from(
        input.id(),
        new ModuleResolver() {
          @Override
          public String source(String id) {
            String text = provider.source(id);
            if (text != null) register(id, text);
            return text;
          }

          @Override
          public byte[] bytes(String id) {
            return provider.bytes(id);
          }

          @Override
          public boolean hasSourceObject(String id) {
            return provider.hasSourceObject(id);
          }
        });
  }

  /// Translates frames to positions in the original sources.
  ///
  /// For each call, this method reads each map one time at most, and it does the access check
  /// again. This method does not change a frame in these conditions:
  ///
  /// - The script of the frame has no map.
  /// - The map is missing, or the access policy refuses it.
  /// - The map is not correctly formed, or has no mapping for the position.
  ///
  /// This method keeps the function names.
  ///
  /// @param frames frames from [JsException#frames()] or from the stack trace of a native context
  /// @return the translated frames, in the same order
  public List<JsFrame> original(List<JsFrame> frames) {
    if (frames.isEmpty() || references.isEmpty()) return List.copyOf(frames);
    var mapped = new ArrayList<>(frames);
    var seen = new HashSet<String>();
    for (var frame : frames) {
      String id = frame.source();
      String link = references.get(id);
      if (link == null || frame.line() <= 0 || frame.column() <= 0 || !seen.add(id)) continue;
      try {
        var request = new Request(id, link, Kind.SOURCE_MAP, Map.of());
        if (link.regionMatches(true, 0, "data:", 0, 5)) {
          if (resolver.allows(request, id)) SourceMap.apply(frames, mapped, id, id, inline(link));
        } else {
          Resolution file = resolver.resolve(request);
          if (file != null && file.provider() != null && resolver.allows(request, file.id())) {
            var text = file.provider().source(file.id());
            if (text != null) SourceMap.apply(frames, mapped, id, file.id(), text);
          }
        }
      } catch (RuntimeException | CharacterCodingException unavailable) {
        // A failed diagnostic lookup must preserve the original guest failure.
      }
    }
    return List.copyOf(mapped);
  }

  private static final Pattern DATA =
      Pattern.compile(
          "data:application/json(?:;charset=utf-?8)?;base64,", Pattern.CASE_INSENSITIVE);

  private static String inline(String link) throws CharacterCodingException {
    var prefix = DATA.matcher(link);
    if (!prefix.lookingAt()) throw new IllegalArgumentException();
    byte[] data = Base64.getDecoder().decode(link.substring(prefix.end()));
    if (data.length > SourceMap.LIMIT) throw new IllegalArgumentException();
    return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(data)).toString();
  }

  // ECMA-426 extraction without parsing. Only standalone trailing line comments qualify.
  private static final Pattern COMMENT =
      Pattern.compile("//[#@][\\s\\p{Zs}\ufeff]*sourceMappingURL=([^\\s\\p{Zs}\ufeff]*)");

  private static boolean terminator(char c) {
    return c == '\r' || c == '\n' || c == '\u2028' || c == '\u2029';
  }

  private static boolean space(char c) {
    return c == '\t' || c == '\f' || c == '\u000b' || c == '\ufeff' || Character.isSpaceChar(c);
  }

  private static String reference(String source) {
    if (!source.contains("sourceMappingURL=")) return null;
    int end = source.length();
    while (end > 0) {
      char c = source.charAt(end - 1);
      if (space(c) || terminator(c)) {
        end--;
        continue;
      }
      int start = end;
      while (start > 0 && !terminator(source.charAt(start - 1))) {
        char ch = source.charAt(--start);
        if (ch == '"'
            || ch == '\''
            || ch == '`'
            || ch == '*' && start + 1 < end && source.charAt(start + 1) == '/') return null;
      }
      int first = start;
      while (first < end && space(source.charAt(first))) first++;
      if (!source.startsWith("//", first)) return null;
      var m = COMMENT.matcher(source).region(first, end);
      if (m.matches()) {
        int length = m.end(1) - m.start(1);
        return length > 0 && length <= 24 * 1024 * 1024 ? m.group(1) : null;
      }
      end = start;
    }
    return null;
  }
}
