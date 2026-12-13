package scriptajav.internal.compiler;

import static scriptajav.internal.compiler.ScriptCompiler.SPECIALIZE;

import java.util.*;
import scriptajav.internal.compiler.Instructions.Binding;
import scriptajav.internal.compiler.Instructions.Instruction;
import scriptajav.internal.compiler.Instructions.Op;

/** Replaces eligible lexical bindings with frame registers after parsing a function. */
final class LocalLowering {
  // Keep addressable cells for captured and dynamic bindings. Otherwise the
  // function's parameters and top-level lexical bindings can live in its frame.
  @SuppressWarnings("unchecked")
  static void lowerLocals(ScriptCompiler parser, List<String> params) {
    if (!params.isEmpty()
        && (params.getFirst().startsWith("@") || params.getFirst().startsWith("..."))) return;
    if (parser.builder == parser.root
        || parser.builder.usesArguments && parser.builder.arrow
        || parser.builder.async
        || parser.builder.generator
        || !parser.builder.vars.isEmpty()) return;
    var code = parser.builder.instructions;
    var bindings = (Map<String, Binding>) code.getFirst().data();
    for (var binding : bindings.values()) if (binding.function() != null) return;
    for (int i = 1; i < code.size(); i++) {
      var ins = code.get(i);
      switch (ins.op()) {
        case ENTER -> {
          if (!((Map<?, ?>) ins.data()).isEmpty()) return;
        }
        case ITER, COERCE, EVAL, FUNCTION, CLASS, TRY, DELETE, TYPE_NAME, LEAVE -> {
          return;
        }
        default -> {}
      }
    }
    // Both backends execute the same control flow and pay the same instruction
    // budget. Generic mode retains its property lookups and environment cells.
    if (!SPECIALIZE) {
      compactLocals(parser, params, bindings);
      return;
    }
    Map<String, Integer> locals = new HashMap<>();
    int base = parser.builder.registers;
    for (String param : params) locals.put(param, parser.builder.alloc());
    if (parser.builder.usesArguments) locals.put("arguments", parser.builder.alloc());
    for (String name : bindings.keySet()) locals.put(name, parser.builder.alloc());
    code.set(0, new Instruction(Op.LOCALS, 0, base, 0, bindings, code.getFirst().offset()));
    for (int i = 1; i < code.size(); i++) {
      var ins = code.get(i);
      if (!(ins.data() instanceof String id)) continue;
      Integer slot = locals.get(id);
      if (slot == null) continue;
      var binding = bindings.get(id);
      Instruction replacement =
          switch (ins.op()) {
            case GET ->
                new Instruction(
                    binding == null ? Op.MOVE : Op.READ_LOCAL,
                    ins.dest(),
                    slot,
                    0,
                    id,
                    ins.offset());
            case INIT -> new Instruction(Op.MOVE, slot, ins.left(), 0, id, ins.offset());
            case SET ->
                new Instruction(
                    binding == null ? Op.MOVE : Op.WRITE_LOCAL,
                    slot,
                    ins.left(),
                    binding != null && binding.constant() ? 1 : 0,
                    id,
                    ins.offset());
            default -> ins;
          };
      code.set(i, replacement);
    }
    compactLocals(parser, params, bindings);
  }

  // These functions have one fixed lexical environment. Remap every branch
  // (including the end sentinel) when discarding scope and completion bookkeeping.
  static void compactLocals(
      ScriptCompiler parser, List<String> params, Map<String, Binding> bindings) {
    var original = parser.builder.instructions;
    int[] target = new int[original.size() + 1];
    List<Instruction> kept = new ArrayList<>(original.size());
    for (int pc = 0; pc < original.size(); pc++) {
      target[pc] = kept.size();
      var ins = original.get(pc);
      switch (ins.op()) {
        case ENTER -> {
          if (pc == 0) kept.add(ins);
        }
        case RESOLVE -> {
          // Local references always exist. Preserve TDZ and const errors at PutValue.
          if (!params.contains(ins.data()) && !bindings.containsKey(ins.data())) kept.add(ins);
        }
        case RESULT, SAVE_ENV -> {}
        case EXIT_LOOP -> kept.add(new Instruction(Op.JUMP, 0, 0, 0, ins.data(), ins.offset()));
        default -> kept.add(ins);
      }
    }
    target[original.size()] = kept.size();
    parser.builder.instructions = kept;
    for (int i = 0; i < kept.size(); i++) {
      var ins = kept.get(i);
      switch (ins.op()) {
        case FALSE, OPTIONAL, PRESENT, TRUE, JUMP, NEXT_KEY ->
            parser.patch(i, target[(int) ins.data()]);
        default -> {}
      }
    }
  }
}
