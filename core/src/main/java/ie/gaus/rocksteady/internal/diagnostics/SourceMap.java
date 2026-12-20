package ie.gaus.rocksteady.internal.diagnostics;

import ie.gaus.rocksteady.JsFrame;
import ie.gaus.rocksteady.internal.builtins.JSON;
import java.net.URI;
import java.nio.file.Path;
import java.util.*;

/** Decode a flat version 3 map once, retaining only segments needed by this diagnostic. */
public final class SourceMap {
  public static final int LIMIT = 16 * 1024 * 1024;
  private static final String ALPHABET =
      "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
  private final List<?> sources;
  private final String root, mappings;
  private final int names;
  private int cursor;

  private SourceMap(String text) {
    if (text.length() > LIMIT
        || !(JSON.document(text) instanceof Map<?, ?> data)
        || !Double.valueOf(3).equals(data.get("version"))
        || !(data.get("mappings") instanceof String segments)
        || !(data.get("sources") instanceof List<?> files)
        || data.containsKey("sections")) throw new IllegalArgumentException();
    for (Object file : files)
      if (file != null && !(file instanceof String)) throw new IllegalArgumentException();
    sources = files;
    mappings = segments;
    root = data.get("sourceRoot") == null ? "" : (String) data.get("sourceRoot");
    List<?> ids = data.containsKey("names") ? (List<?>) data.get("names") : List.of();
    for (Object name : ids) if (!(name instanceof String)) throw new IllegalArgumentException();
    names = ids.size();
  }

  private static final class Position {
    final int index, column;
    int best = -1, source = -1, line, originalColumn;

    Position(int index, JsFrame frame) {
      this.index = index;
      column = frame.column() - 1;
    }
  }

  public static void apply(
      List<JsFrame> frames, List<JsFrame> output, String id, String base, String text) {
    var map = new SourceMap(text);
    var targets = new HashMap<Integer, List<Position>>();
    for (int i = 0; i < frames.size(); i++) {
      JsFrame frame = frames.get(i);
      if (frame.source().equals(id) && frame.line() > 0 && frame.column() > 0)
        targets
            .computeIfAbsent(frame.line() - 1, ignored -> new ArrayList<>())
            .add(new Position(i, frame));
    }
    // Validate the entire mappings field before changing even the first frame.
    map.read(targets);
    for (var positions : targets.values()) {
      for (var pos : positions) {
        if (pos.source < 0) continue;
        var name = (String) map.sources.get(pos.source);
        if (name == null || name.isEmpty()) continue;
        var path = map.location(base, name);
        if (path == null) continue;
        output.set(
            pos.index,
            new JsFrame(
                path, frames.get(pos.index).function(), pos.line + 1, pos.originalColumn + 1));
      }
    }
  }

  private String location(String base, String name) {
    String path = root.isEmpty() || root.endsWith("/") ? root + name : root + "/" + name;
    if (path.chars().anyMatch(c -> Character.isISOControl(c) || c == 0x2028 || c == 0x2029))
      return null;
    try {
      // Preserve tool-specific URLs such as webpack:///src/file.ts. Labels never initiate I/O.
      if (path.indexOf(':') > 1 && URI.create(path.replace(" ", "%20")).isAbsolute()) return path;
      if (base.indexOf(':') > 1)
        return URI.create(base).resolve(path.replace(" ", "%20")).normalize().toString();
      return Path.of(base).resolveSibling(path).normalize().toString();
    } catch (IllegalArgumentException invalid) {
      return null;
    }
  }

  private int delta() {
    long value = 0;
    for (int shift = 0; shift <= 30; shift += 5) {
      if (cursor >= mappings.length()) throw new IllegalArgumentException();
      int digit = ALPHABET.indexOf(mappings.charAt(cursor++));
      if (digit < 0) throw new IllegalArgumentException();
      value |= (long) (digit & 31) << shift;
      if (digit < 32) {
        if (value > 0xffffffffL) throw new IllegalArgumentException();
        int magnitude = (int) (value >>> 1);
        if ((value & 1) == 0) return magnitude;
        return magnitude == 0 ? Integer.MIN_VALUE : -magnitude;
      }
    }
    throw new IllegalArgumentException();
  }

  private int advance(int last, int limit) {
    int next = Math.addExact(last, delta());
    if (next < 0 || next >= limit) throw new IllegalArgumentException();
    return next;
  }

  private boolean field() {
    return cursor < mappings.length()
        && mappings.charAt(cursor) != ','
        && mappings.charAt(cursor) != ';';
  }

  private void read(Map<Integer, List<Position>> targets) {
    int row = 0, column = 0, source = 0, line = 0, originalColumn = 0, name = 0;
    var wanted = targets.get(0);
    while (cursor < mappings.length()) {
      if (mappings.charAt(cursor) == ';') {
        cursor++;
        column = 0;
        wanted = targets.get(++row);
        continue;
      }
      column = advance(column, Integer.MAX_VALUE);
      boolean mapped = field();
      if (mapped) {
        source = advance(source, sources.size());
        line = advance(line, Integer.MAX_VALUE);
        originalColumn = advance(originalColumn, Integer.MAX_VALUE);
        if (field()) name = advance(name, names);
        if (field()) throw new IllegalArgumentException();
      }
      if (wanted != null) {
        for (Position target : wanted) {
          // A one-field segment starts an explicitly unmapped range.
          if (column > target.column || column < target.best) continue;
          target.best = column;
          target.source = mapped ? source : -1;
          target.line = line;
          target.originalColumn = originalColumn;
        }
      }
      if (cursor < mappings.length() && mappings.charAt(cursor) == ',') {
        cursor++;
        if (!field()) throw new IllegalArgumentException();
      }
    }
  }
}
