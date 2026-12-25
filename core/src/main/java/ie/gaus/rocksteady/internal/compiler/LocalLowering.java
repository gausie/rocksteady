package ie.gaus.rocksteady.internal.compiler;

import static ie.gaus.rocksteady.internal.compiler.ScriptCompiler.SPECIALIZE;

import ie.gaus.rocksteady.Engine;
import ie.gaus.rocksteady.internal.compiler.Instructions.Binding;
import ie.gaus.rocksteady.internal.compiler.Instructions.Code;
import ie.gaus.rocksteady.internal.compiler.Instructions.Handler;
import ie.gaus.rocksteady.internal.compiler.Instructions.Instruction;
import ie.gaus.rocksteady.internal.compiler.Instructions.Op;
import java.util.*;

/** Replaces eligible lexical bindings with frame registers after parsing a function. */
final class LocalLowering {
  private record Local(int slot, Binding binding) {}

  // A catch parameter lives in the environment the runtime creates for the catch block, and hides
  // any register local of the same name there.
  private static final Local CAUGHT = new Local(-1, null);

  // The operations that name a binding which a register local can replace. The data of other
  // operations is a property key or another constant.
  private static final Set<Op> NAMED =
      EnumSet.of(Op.RESOLVE, Op.GET, Op.TYPE_NAME, Op.GET_RESOLVED, Op.INIT, Op.SET);

  private static final class Scope {
    final Scope outer;
    final Map<String, Local> locals = new HashMap<>();

    Scope(Scope outer) {
      this.outer = outer;
    }

    Local find(String name) {
      for (Scope scope = this; scope != null; scope = scope.outer) {
        Local slot = scope.locals.get(name);
        if (slot == CAUGHT) return null;
        if (slot != null) return slot;
      }
      return null;
    }

    void allocate(InstructionBuilder builder, Map<String, Binding> bindings) {
      for (var entry : bindings.entrySet())
        locals.put(entry.getKey(), new Local(builder.alloc(), entry.getValue()));
    }
  }

  // An inner callback can skip a parameter-only scope if it cannot observe any of the
  // parameters. Limit this to a leaf with register locals: no eval, dynamic scopes or
  // transitive closures. Name operands include reads, assignments and reference resolution.
  private static boolean ignoresParameters(Code inner, List<String> parameters) {
    var body = inner.instructions();
    if (inner.usesArguments() || body.getFirst().op() != Op.LOCALS) return false;
    for (var instruction : body) {
      if (instruction.op() == Op.FUNCTION
          || instruction.data() instanceof String id && parameters.contains(id)) return false;
    }
    return true;
  }

  // Each lexical block has a fixed range of slots. When a closure or direct eval can
  // observe an environment we leave the entire function on the binding-cell path.
  @SuppressWarnings("unchecked")
  static void lowerLocals(ScriptCompiler parser, List<String> params) {
    var builder = parser.builder;
    if (builder.nonSimple
        || builder == parser.root
        || builder.usesArguments && builder.arrow
        || !builder.vars.isEmpty() && !SPECIALIZE) return;
    var code = builder.instructions;
    var bindings = (Map<String, Binding>) code.getFirst().data();
    for (var binding : bindings.values()) if (binding.function() != null) return;
    int depth = 0;
    boolean nested = false, hasFunction = false, hasTry = false;
    for (int i = 1; i < code.size(); i++) {
      var ins = code.get(i);
      switch (ins.op()) {
        case ENTER -> {
          if (ins.left() != 0 || ins.right() != 0) return;
          var block = (Map<String, Binding>) ins.data();
          if (!block.isEmpty()) {
            if (!SPECIALIZE) return;
            for (var binding : block.values()) if (binding.function() != null) return;
            nested = true;
            depth++;
          }
        }
        case LEAVE -> {
          if (--depth < 0) return;
        }
        case FUNCTION -> {
          if (!SPECIALIZE
              || builder.usesArguments
              || !builder.vars.isEmpty()
              || !bindings.isEmpty()
              || !(ins.data() instanceof Code inner)
              || !ignoresParameters(inner, params)) return;
          hasFunction = true;
        }
        case TRY -> hasTry = true;
        case COERCE, EVAL, CLASS -> {
          return;
        }
        // A delete of a name searches the scope, so it must find the bindings there. A delete of
        // a property does not read the scope.
        case DELETE -> {
          if (ins.left() < 0) return;
        }
        default -> {}
      }
    }
    // A for-in body can exit its environment by jumping instead of a matching LEAVE.
    if (depth != 0 || hasFunction && nested) return;
    // Compaction would have to remap every handler, and leaves no completion to unwind.
    if (!SPECIALIZE) {
      if (!hasTry) compactLocals(parser, params, bindings);
      return;
    }
    // Where each catch block with a named parameter starts and ends.
    Map<Integer, String> catchStarts = new HashMap<>();
    Map<Integer, Integer> catchEnds = new HashMap<>();
    if (hasTry)
      for (var ins : code)
        if (ins.op() == Op.TRY && ins.data() instanceof Handler h && h.name() != null) {
          catchStarts.put(h.catcher(), h.name());
          int end = h.cleanup() >= 0 ? h.cleanup() : h.end();
          catchEnds.merge(end, 1, Integer::sum);
        }
    Scope scope = new Scope(null);
    int base = builder.registers;
    for (String param : params) scope.locals.put(param, new Local(builder.alloc(), null));
    if (builder.usesArguments) scope.locals.put("arguments", new Local(builder.alloc(), null));
    // A var redeclaration shares its parameter slot. Only new names start as undefined.
    int fromVar = 0, toVar = 0;
    if (!builder.vars.isEmpty()) {
      fromVar = builder.registers;
      for (String id : builder.vars)
        scope.locals.computeIfAbsent(id, ignored -> new Local(builder.alloc(), null));
      toVar = builder.registers;
    }
    scope.allocate(builder, bindings);
    code.set(
        0, new Instruction(Op.LOCALS, fromVar, base, toVar, bindings, code.getFirst().offset()));
    for (int i = 1; i < code.size(); i++) {
      var ins = code.get(i);
      if (!catchStarts.isEmpty()) {
        for (int k = catchEnds.getOrDefault(i, 0); k > 0; k--) scope = scope.outer;
        if (catchStarts.containsKey(i)) {
          scope = new Scope(scope);
          scope.locals.put(catchStarts.get(i), CAUGHT);
        }
      }
      if (nested && ins.op() == Op.ENTER) {
        var block = (Map<String, Binding>) ins.data();
        if (!block.isEmpty()) {
          scope = new Scope(scope);
          int from = builder.registers;
          scope.allocate(builder, block);
          code.set(
              i, new Instruction(Op.RESET_LOCALS, 0, from, builder.registers, null, ins.offset()));
        }
        continue;
      }
      // Keep one instruction at every original PC, including the iteration boundary.
      // This preserves budgets, jumps, break/continue and source positions.
      if (ins.op() == Op.LEAVE || ins.op() == Op.REBIND) {
        if (ins.op() == Op.LEAVE) scope = scope.outer;
        code.set(i, new Instruction(Op.LOCALS, 0, 0, 0, null, ins.offset()));
        continue;
      }
      if (!(ins.data() instanceof String id) || !NAMED.contains(ins.op())) continue;
      Local local = scope.find(id);
      if (local == null) continue;
      int slot = local.slot();
      var binding = local.binding();
      Instruction replacement =
          switch (ins.op()) {
            case RESOLVE -> nested ? new Instruction(Op.LOCALS, 0, 0, 0, null, ins.offset()) : ins;
            case GET ->
                new Instruction(
                    binding == null ? Op.MOVE : Op.READ_LOCAL,
                    ins.dest(),
                    slot,
                    0,
                    id,
                    ins.offset());
            case TYPE_NAME -> typeOf(ins, slot, binding == null);
            // A register local is the nearest binding, so its reference needs no search.
            case GET_RESOLVED ->
                switch (ins.right()) {
                  case Instructions.RESOLVED_TYPE -> typeOf(ins, slot, binding == null);
                  case Instructions.RESOLVED_THIS ->
                      new Instruction(Op.VALUE, ins.dest(), 0, 0, Engine.UNDEFINED, ins.offset());
                  default ->
                      new Instruction(
                          binding == null ? Op.MOVE : Op.READ_LOCAL,
                          ins.dest(),
                          slot,
                          0,
                          id,
                          ins.offset());
                };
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
    if (!nested && !hasTry) compactLocals(parser, params, bindings);
  }

  // typeof of a register local. Only a binding with a temporal dead zone can throw, so the others
  // become the UNARY form, which optimized code does without a helper or a frame.
  private static Instruction typeOf(Instruction ins, int slot, boolean initialized) {
    return initialized
        ? new Instruction(Op.UNARY, ins.dest(), slot, 0, "typeof", ins.offset())
        : new Instruction(Op.TYPE_NAME, ins.dest(), slot, 1, ins.data(), ins.offset());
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
          if (!params.contains(ins.data())
              && !bindings.containsKey(ins.data())
              && !parser.builder.vars.contains(ins.data())) kept.add(ins);
        }
        case RESULT, SAVE_ENV -> {}
        case EXIT_LOOP -> kept.add(new Instruction(Op.JUMP, 0, 0, 0, ins.data(), ins.offset()));
        default -> kept.add(ins);
      }
    }
    target[original.size()] = kept.size();
    parser.builder.instructions = kept;
    var strict = parser.builder.strictPcs;
    if (strict != null) {
      var moved = new BitSet();
      for (int pc = strict.nextSetBit(0);
          pc >= 0 && pc < original.size();
          pc = strict.nextSetBit(pc + 1)) if (target[pc + 1] > target[pc]) moved.set(target[pc]);
      parser.builder.strictPcs = moved;
    }
    for (int i = 0; i < kept.size(); i++) {
      var ins = kept.get(i);
      switch (ins.op()) {
        case FALSE, OPTIONAL, PRESENT, TRUE, JUMP, NEXT ->
            parser.patch(i, target[(int) ins.data()]);
        default -> {}
      }
    }
  }
}
