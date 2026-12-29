package ie.gaus.rocksteady.internal.runtime;

import ie.gaus.rocksteady.JsFrame;
import ie.gaus.rocksteady.internal.bytecode.FramelessLines;
import ie.gaus.rocksteady.internal.modules.Origin;
import ie.gaus.rocksteady.internal.runtime.Functions.Closure;
import java.util.*;

/**
 * The guest stack of a realm that records stacks. Each entry is the callee of a call without a
 * frame, or a frame. A frame entry is the top frame of a trampoline, or a frame that a call without
 * a frame built or ran directly. The callers of a frame follow from its caller links. The JVM stack
 * gives the position of each call without a frame, so a call stores only its callee here.
 */
final class GuestStack {
  Object[] entries = new Object[32];
  // The guest depth of each callee entry. A walk of the callers uses it to find missing entries.
  int[] depths = new int[32];
  int size;
  // The pc of a step that can stop in the top activation without a frame, or NONE. The JVM
  // stack gives the position of the instruction, but a step comes before its instruction.
  int topPc = NONE;
  static final int NONE = -1;

  // The test JVM checks that each callee entry has its JVM frame.
  static final boolean CHECK = Boolean.getBoolean("rocksteady.checkStacks");

  // The stack of the realm that runs guest code on this thread, if it records stacks. An error
  // takes its trace at its creation, while the JVM frames that give the positions still exist.
  static final ThreadLocal<GuestStack> CURRENT = new ThreadLocal<>();

  // True after a realm in this JVM starts to record stacks. Until then, an error does not read
  // CURRENT, so errors in other realms stay fast.
  static volatile boolean used;

  // Adds an entry and returns the size before it, which the caller sets again at its end.
  int push(Object entry, int depth) {
    int at = size;
    if (at == entries.length) {
      entries = Arrays.copyOf(entries, at * 2);
      depths = Arrays.copyOf(depths, at * 2);
    }
    entries[at] = entry;
    depths[at] = depth;
    size = at + 1;
    return at;
  }

  // The entry of a frame that a call in tail position takes the place of, while its callers
  // have no frame entry of their own.
  static final Object HIDDEN = new Object();

  // A callee in tail position takes the place of its caller. A caller without a frame has its
  // own entry, so the callee takes that entry and returns -1. A frame entry also gives the
  // callers of the frame, so the entry shows those callers and the callee gets a new entry.
  // Returns the index of the frame entry, which tailEnd sets again.
  int tail(Object callee, Activation caller, int depth) {
    int at = size - 1;
    if (at >= 0 && entries[at] != caller && !(entries[at] instanceof Frame)) {
      entries[at] = callee;
      return -1;
    }
    if (at >= 0 && entries[at] == caller)
      entries[at] = caller.caller instanceof Frame up ? up : HIDDEN;
    push(callee, depth);
    return at;
  }

  void tailEnd(int at, Activation caller) {
    if (at < 0) return;
    if (entries[at] != caller && caller instanceof Frame) entries[at] = caller;
    size = at + 1;
  }

  // The index of the top entry if it is this one, else -1. An activation that started before
  // the realm recorded has no entry.
  int top(Object entry) {
    return size > 0 && entries[size - 1] == entry ? size - 1 : -1;
  }

  List<JsFrame> snapshot() {
    // The callee entries in the first frames of the trace, which need a position each.
    int frames = 0, callees = 0;
    for (int k = size - 1; k >= 0 && frames < Limits.STACK_FRAMES; k--) {
      if (entries[k] instanceof Frame f)
        for (Activation a = f, end = below(k);
            a instanceof Frame && a != end && frames < Limits.STACK_FRAMES;
            a = a.caller) frames++;
      else if (entries[k] != HIDDEN) {
        frames++;
        callees++;
      }
    }
    int[] pcs = callees == 0 ? new int[0] : framelessPcs(callees + 1);
    // The callee of a call whose step stops is not on the guest stack yet.
    boolean entering = pcs.length > 0 && pcs[0] == ENTERING;
    int next = entering ? 1 : 0;
    if (CHECK) check();
    var result = new ArrayList<JsFrame>();
    boolean top = true;
    for (int k = size - 1; k >= 0 && result.size() < Limits.STACK_FRAMES; k--) {
      if (entries[k] instanceof Frame f) {
        for (Activation a = f, end = below(k);
            a instanceof Frame && a != end && result.size() < Limits.STACK_FRAMES;
            a = a.caller) append(result, a);
      } else if (entries[k] == HIDDEN) {
        continue;
      } else if (top && entering) {
        entering = false;
        continue;
      } else {
        int pc = next < pcs.length ? pcs[next] : 0;
        next++;
        if (top && topPc != NONE) pc = topPc;
        var callee = new Activation((Closure) entries[k], null);
        callee.pc = Math.max(pc, 0);
        append(result, callee);
      }
      top = false;
    }
    return List.copyOf(result);
  }

  // The next frame entry under entry k. The callers of a frame end there, because that entry
  // gives the rest of the stack.
  private Frame below(int k) {
    for (int j = k - 1; j >= 0; j--) if (entries[j] instanceof Frame f) return f;
    return null;
  }

  private static void append(List<JsFrame> result, Activation frame) {
    Origin origin = null;
    // Not through a with statement, whose object can be a proxy that throws.
    for (Environment e = frame.scope(); e != null && origin == null; e = e.parent)
      if (e.with == null && e.cells.get("@origin") instanceof BindingCell b)
        origin = b.value instanceof Origin o ? o : null;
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
      return;
    }
    var instructions = code.instructions();
    int offset =
        frame.pc == 0 || instructions.isEmpty()
            ? span.start()
            : instructions.get(Math.min(frame.pc, instructions.size()) - 1).offset();
    result.add(span.file().location(id, name, offset, wrapped));
  }

  // An error made while the realm of this thread records stacks.
  static List<JsFrame> created() {
    if (!used) return List.of();
    var stack = CURRENT.get();
    return stack == null ? List.of() : stack.snapshot();
  }

  // ------------------------------------------------------------ positions from the JVM stack

  private static final StackWalker WALKER =
      StackWalker.getInstance(StackWalker.Option.SHOW_HIDDEN_FRAMES);

  // The walk gives this for an activation that is in the step of its call and is not on the
  // guest stack yet.
  static final int ENTERING = -2;
  // And this for an activation whose entry has no line numbers.
  static final int UNKNOWN = -3;

  /**
   * The pc of each activation without a frame on the JVM stack, from the top, up to limit of them.
   * The walk does not count three kinds of JVM frame. A frame in a cold path has its pc in its
   * {@link Frame}. A frame that a call in tail position replaced is not on the guest stack. An
   * earlier part of an entry continues in a later part.
   */
  static int[] framelessPcs(int limit) {
    return WALKER.walk(
        frames -> {
          int[] pcs = new int[Math.min(limit, 64)];
          int n = 0;
          // Whether the frame above, other than method handles, is a frameless entry.
          boolean callee = false;
          for (var it = frames.iterator(); it.hasNext() && n < limit; ) {
            var frame = it.next();
            String type = frame.getClassName();
            if (type.startsWith("java.lang.invoke.")) continue;
            boolean entry = FramelessLines.entry(type, frame.getMethodName());
            if (entry) {
              int line = frame.getLineNumber(), pc = NONE;
              if (line == FramelessLines.ENTRY) pc = ENTERING;
              else if (line > 0 && line < FramelessLines.TAIL) pc = line;
              // A built-in that a call in tail position calls does not replace the caller.
              else if (line >= FramelessLines.TAIL && line < FramelessLines.STUB) {
                if (!callee) pc = line - FramelessLines.TAIL + 1;
              } else if (line <= 0) pc = UNKNOWN;
              if (pc != NONE) {
                if (n == pcs.length) pcs = Arrays.copyOf(pcs, n * 2);
                pcs[n++] = pc;
              }
            }
            callee = entry;
          }
          return Arrays.copyOf(pcs, n);
        });
  }

  // Each callee entry has one frame without a frame object on the JVM stack, in the same order.
  private void check() {
    int callees = 0;
    for (int k = 0; k < size; k++) if (entries[k] instanceof Closure) callees++;
    int[] pcs = framelessPcs(Integer.MAX_VALUE);
    if (pcs.length != callees)
      throw new AssertionError(
          "Activations without a frame on the JVM stack: " + pcs.length + " for " + callees);
  }
}
