package ie.gaus.rocksteady.internal.runtime;

import ie.gaus.rocksteady.JsFrame;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm.Origin;
import java.util.*;

/** Optional synchronous source stacks. Only immutable locations escape an activation. */
final class GuestStack {
  final Deque<Activation> callers = new ArrayDeque<>();
  Activation active;

  List<JsFrame> snapshot() {
    if (active == null) return List.of();
    var frames = new ArrayList<JsFrame>();
    append(frames, active);
    for (var parent : callers) {
      if (frames.size() == Limits.STACK_FRAMES) break;
      append(frames, parent);
    }
    return List.copyOf(frames);
  }

  private static void append(List<JsFrame> result, Activation frame) {
    for (; frame != null && result.size() < Limits.STACK_FRAMES; frame = frame.caller) {
      var binding = frame.scope().find("@origin");
      var origin = binding != null && binding.value instanceof Origin o ? o : null;
      String id = origin == null ? "<script>" : origin.id;
      boolean wrapped = origin != null && origin.commonJS;
      var code = frame.body();
      var span = code.span();
      boolean entry = frame.callee == null || wrapped && span != null && span.start() == 0;
      String name = "";
      if (!entry) {
        Object value = frame.callee.properties.get("name");
        name = Values.flat(value) instanceof String text && !text.isEmpty() ? text : "<anonymous>";
      }
      if (span == null) {
        result.add(new JsFrame(id, name, 0, 0));
        continue;
      }
      var instructions = code.instructions();
      int offset =
          frame.pc == 0 || instructions.isEmpty()
              ? span.start()
              : instructions.get(Math.min(frame.pc, instructions.size()) - 1).offset();
      result.add(span.file().location(id, name, offset, wrapped));
    }
  }
}
