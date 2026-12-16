package rocksteady.internal.runtime;

import java.util.*;
import rocksteady.JsFrame;
import rocksteady.internal.runtime.RuntimeRealm.Origin;

/** Optional synchronous source stacks. Only immutable locations escape an activation. */
final class GuestStack {
  private static final int LIMIT = 32;
  final Deque<Frame> callers = new ArrayDeque<>();
  Frame active;

  List<JsFrame> snapshot() {
    if (active == null) return List.of();
    var frames = new ArrayList<JsFrame>();
    append(frames, active);
    for (var parent : callers) {
      if (frames.size() == LIMIT) break;
      append(frames, parent);
    }
    return List.copyOf(frames);
  }

  private static void append(List<JsFrame> result, Frame frame) {
    for (; frame != null && result.size() < LIMIT; frame = frame.caller) {
      var binding = frame.env.find("@origin");
      var origin = binding != null && binding.value instanceof Origin o ? o : null;
      String id = origin == null ? "<script>" : origin.id;
      boolean wrapped = origin != null && origin.commonJS;
      var span = frame.code.span();
      boolean entry = frame.callee == null || wrapped && span != null && span.start() == 0;
      String name = "";
      if (!entry) {
        Object value = frame.callee.properties.get("name");
        name = value instanceof String text && !text.isEmpty() ? text : "<anonymous>";
      }
      if (span == null) {
        result.add(new JsFrame(id, name, 0, 0));
        continue;
      }
      var instructions = frame.code.instructions();
      int offset =
          frame.pc == 0 || instructions.isEmpty()
              ? span.start()
              : instructions.get(Math.min(frame.pc, instructions.size()) - 1).offset();
      result.add(location(id, name, span.source(), offset, wrapped));
    }
  }

  static JsFrame location(String id, String name, String source, int offset, boolean wrapped) {
    int line = wrapped ? 0 : 1;
    int column = 1;
    for (int i = 0, end = Math.min(offset, source.length()); i < end; ++i) {
      char c = source.charAt(i);
      if (c == '\r' || c == '\n' || c == '\u2028' || c == '\u2029') {
        if (c == '\r' && i + 1 < end && source.charAt(i + 1) == '\n') i++;
        line++;
        column = 1;
      } else column++;
    }
    return new JsFrame(id, name, Math.max(1, line), column);
  }
}
