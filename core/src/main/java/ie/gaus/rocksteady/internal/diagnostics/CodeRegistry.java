package ie.gaus.rocksteady.internal.diagnostics;

import ie.gaus.rocksteady.JsFrame;
import ie.gaus.rocksteady.internal.ir.ClassBody;
import ie.gaus.rocksteady.internal.ir.ClassMethod;
import ie.gaus.rocksteady.internal.ir.Instructions.Binding;
import ie.gaus.rocksteady.internal.ir.Instructions.Code;
import ie.gaus.rocksteady.internal.ir.Instructions.Instruction;
import ie.gaus.rocksteady.internal.ir.NamedFunction;
import ie.gaus.rocksteady.internal.ir.SourceText;
import ie.gaus.rocksteady.internal.runtime.Functions.Closure;
import ie.gaus.rocksteady.internal.runtime.Limits;
import ie.gaus.rocksteady.internal.runtime.Values;
import java.util.ArrayDeque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/// The code that a realm ran, and the source ID of each source text. A report uses it to give a
/// [JsFrame] for a body and a pc, with the same tables as a stack trace.
///
/// Code compares by value, and the comparison lowers a pending body. Thus all the maps compare code
/// and source text by identity.
final class CodeRegistry {
  private record Source(String id, boolean wrapped) {}

  // A stack trace gives this ID to code that has no origin.
  private static final Source UNKNOWN = new Source("<script>", false);

  private final Map<SourceText, Source> sources = new IdentityHashMap<>();
  private final Map<Code, Boolean> roots = new IdentityHashMap<>();
  // The names of the callees that the hooks saw. A function can get its name at run time, so
  // this name is better than a name from the instructions.
  private final Map<Code, String> called = new IdentityHashMap<>();

  void root(Code code, String id, boolean wrapped) {
    if (roots.size() >= Limits.DIAGNOSTIC_SOURCES || roots.putIfAbsent(code, wrapped) != null)
      return;
    if (code.span() != null) sources.putIfAbsent(code.span().file(), new Source(id, wrapped));
  }

  void callee(Code code, Closure callee) {
    if (callee == null || called.containsKey(code)) return;
    if (called.size() < Limits.DIAGNOSTIC_FINDINGS) called.put(code, name(callee));
  }

  // The name that a stack trace gives the function.
  private static String name(Closure callee) {
    Object value = callee.properties.get("name");
    return Values.flat(value) instanceof String text && !text.isEmpty() ? text : "<anonymous>";
  }

  /// Each body that the realm ran or can run, with its name: the roots and the functions in them.
  /// The walk goes only into bodies with lowered instructions, because a read of a pending body
  /// would lower it.
  Map<Code, String> codes() {
    var names = new IdentityHashMap<Code, String>();
    var found = new IdentityHashMap<Code, String>();
    var queue = new ArrayDeque<Code>();
    for (Code root : roots.keySet()) {
      found.put(root, "");
      queue.add(root);
    }
    while (!queue.isEmpty()) {
      Code code = queue.poll();
      names.put(code, name(code, found.get(code)));
      List<Instruction> body = code.loweredInstructions();
      if (body == null) continue;
      for (Instruction i : body) nested(i.data(), found, queue);
    }
    return names;
  }

  /// The name of a body in a report.
  ///
  /// @param code the body
  /// @param walked the names that [#codes()] gave
  /// @return the name
  String name(Code code, Map<Code, String> walked) {
    String name = walked.get(code);
    if (name != null) return name;
    return called.getOrDefault(code, "<anonymous>");
  }

  private String name(Code code, String declared) {
    String seen = called.get(code);
    if (seen != null) return seen;
    return declared == null || declared.isEmpty() && !roots.containsKey(code)
        ? "<anonymous>"
        : declared;
  }

  private static void nested(Object data, Map<Code, String> found, ArrayDeque<Code> queue) {
    switch (data) {
      case Code code -> add(code, null, found, queue);
      case NamedFunction function -> add(function.code(), function.id(), found, queue);
      case ClassBody body -> {
        add(body.constructor(), body.name(), found, queue);
        for (ClassMethod method : body.methods())
          add(method.code(), method.name() instanceof String name ? name : null, found, queue);
      }
      case Map<?, ?> bindings -> {
        for (var entry : bindings.entrySet())
          if (entry.getValue() instanceof Binding binding && binding.function() != null)
            add(binding.function(), String.valueOf(entry.getKey()), found, queue);
      }
      case null, default -> {}
    }
  }

  private static void add(Code code, String name, Map<Code, String> found, ArrayDeque<Code> q) {
    if (code == null) return;
    if (!found.containsKey(code)) {
      found.put(code, name);
      q.add(code);
    } else if (found.get(code) == null) found.put(code, name);
  }

  /// The position of a function.
  ///
  /// @param code the body
  /// @param name the name of the function
  /// @return the position of the start of the body
  JsFrame function(Code code, String name) {
    return position(code, -1, name);
  }

  /// The position of an instruction.
  ///
  /// @param code the body
  /// @param pc the instruction, or -1 for the start of the body
  /// @param name the name of the function
  /// @return the position
  JsFrame position(Code code, int pc, String name) {
    var span = code.span();
    if (span == null) return new JsFrame(UNKNOWN.id(), name, 0, 0);
    var source = sources.getOrDefault(span.file(), UNKNOWN);
    List<Instruction> body = code.loweredInstructions();
    int offset =
        pc < 0 || body == null || body.isEmpty()
            ? span.start()
            : body.get(Math.min(pc, body.size() - 1)).offset();
    return span.file().location(source.id(), name, offset, source.wrapped());
  }
}
