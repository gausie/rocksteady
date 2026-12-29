package ie.gaus.rocksteady.internal.compiler;

import static ie.gaus.rocksteady.internal.compiler.ScriptCompiler.SPECIALIZE;

import ie.gaus.rocksteady.Engine;
import ie.gaus.rocksteady.internal.bytecode.TierPolicy;
import ie.gaus.rocksteady.internal.ir.Instructions;
import ie.gaus.rocksteady.internal.ir.Instructions.Binding;
import ie.gaus.rocksteady.internal.ir.Instructions.Code;
import ie.gaus.rocksteady.internal.ir.Instructions.Handler;
import ie.gaus.rocksteady.internal.ir.Instructions.Instruction;
import ie.gaus.rocksteady.internal.ir.Instructions.Op;
import ie.gaus.rocksteady.internal.ir.Operator;
import ie.gaus.rocksteady.internal.ir.PendingBody;
import java.util.*;

/** Replaces eligible lexical bindings with frame registers after parsing a function. */
public final class LocalLowering {
  private LocalLowering() {}

  // Declared is true for a parameter, a var or a binding of the body, false for the local that
  // holds the arguments object.
  private record Local(int slot, Binding binding, boolean declared) {}

  // A catch parameter lives in the environment the runtime creates for the catch block, and hides
  // any register local of the same name there.
  private static final Local CAUGHT = new Local(-1, null, false);

  // Takes the place of a RESOLVE that compactLocals removes, so that it does not search the names
  // again. Compaction removes each RESULT.
  private static final Instruction REMOVED = new Instruction(Op.RESULT, 0, 0, 0, null, 0);

  // The operations that name a binding which a register local can replace. The data of other
  // operations is a property key or another constant.
  private static final Set<Op> NAMED =
      EnumSet.of(Op.RESOLVE, Op.GET, Op.TYPE_NAME, Op.GET_RESOLVED, Op.INIT, Op.SET);

  private static final class Scope {
    final Scope outer;
    // A scope with few names keeps them in arrays and finds a name by a linear search. The search
    // compares strings, which costs less than the hash of a name that the lexer made just now.
    private String[] names = new String[4];
    private Local[] locals = new Local[4];
    private int size;
    // All the names of a larger scope.
    private Map<String, Local> map;

    Scope(Scope outer) {
      this.outer = outer;
    }

    Local get(String name) {
      if (map != null) return map.get(name);
      for (int k = 0; k < size; k++) if (name.equals(names[k])) return locals[k];
      return null;
    }

    void put(String name, Local local) {
      if (map != null) {
        map.put(name, local);
        return;
      }
      for (int k = 0; k < size; k++)
        if (name.equals(names[k])) {
          locals[k] = local;
          return;
        }
      if (size == TierPolicy.SEARCHED_SCOPE) {
        map = new HashMap<>();
        for (int k = 0; k < size; k++) map.put(names[k], locals[k]);
        map.put(name, local);
        return;
      }
      if (size == names.length) {
        names = Arrays.copyOf(names, size * 2);
        locals = Arrays.copyOf(locals, size * 2);
      }
      names[size] = name;
      locals[size++] = local;
    }

    Local find(String name) {
      for (Scope scope = this; scope != null; scope = scope.outer) {
        Local slot = scope.get(name);
        if (slot == CAUGHT) return null;
        if (slot != null) return slot;
      }
      return null;
    }

    void allocate(InstructionBuilder builder, Map<String, Binding> bindings) {
      for (String name : ordered(bindings.keySet()))
        put(name, new Local(builder.alloc(), bindings.get(name), true));
    }
  }

  // The compiler keeps names in Set.copyOf and Map.copyOf, which have a different order in each
  // JVM. Registers in a fixed order give the same body in each JVM, so the disk cache finds the
  // classes of an earlier run.
  private static Collection<String> ordered(Set<String> names) {
    return names.size() < 2 ? names : new TreeSet<>(names);
  }

  // An inner callback can skip a parameter-only scope if it cannot observe any of the
  // parameters. Limit this to a leaf with register locals: no eval, dynamic scopes or
  // transitive closures. Name operands include reads, assignments and reference resolution.
  // A pending inner function answers from the instructions before its lowering. The lowering
  // keeps the name in each instruction that it changes, so the answer is the same.
  private static boolean ignoresParameters(Code inner, List<String> parameters) {
    if (inner.usesArguments()) return false;
    if (inner.pending() instanceof Pending pending)
      return pending.lowers() && !pending.mentions(parameters);
    var body = inner.instructions();
    return body.getFirst().op() == Op.LOCALS && !mentions(body, parameters);
  }

  // Whether the body makes a closure or names one of the parameters.
  private static boolean mentions(List<Instruction> body, List<String> parameters) {
    for (var instruction : body) {
      if (instruction.op() == Op.FUNCTION
          || instruction.data() instanceof String id && parameters.contains(id)) return true;
    }
    return false;
  }

  /// The body of a function, which gets its register lowering when the engine first reads it. Most
  /// functions of a large script never run, and the lowering of all of them costs about a fifth of
  /// the parse time. The lowering only changes the instructions and the registers, so a body that
  /// waits for it does the same thing.
  static final class Pending extends PendingBody {
    // The state of the function at the end of its parse. Null after the lowering.
    private InstructionBuilder builder;
    private final List<String> params;
    private final boolean strict;
    // The result of the first pass, computed once. See plan.
    private Plan plan;
    private boolean planned;
    private Lowered done;

    Pending(InstructionBuilder builder, Set<String> vars, List<String> params, boolean strict) {
      this.builder = new InstructionBuilder(builder, vars);
      this.params = params;
      this.strict = strict;
    }

    @Override
    public Lowered lowered() {
      var result = done;
      return result != null ? result : lower();
    }

    private synchronized Lowered lower() {
      if (done == null) {
        Plan result = plan();
        if (result != null) LocalLowering.lower(builder, params, result);
        ScriptCompiler.markStrict(builder, strict);
        // An array-backed copy, because each step of baseline code reads its instruction from it.
        done = new Lowered(List.copyOf(builder.instructions), builder.registers);
        builder = null;
      }
      return done;
    }

    private Plan plan() {
      if (!planned) {
        plan = LocalLowering.plan(builder, params);
        planned = true;
      }
      return plan;
    }

    // Whether the lowering gives the body register locals.
    synchronized boolean lowers() {
      if (done != null) return done.body().getFirst().op() == Op.LOCALS;
      return SPECIALIZE && plan() != null;
    }

    synchronized boolean mentions(List<String> parameters) {
      return LocalLowering.mentions(done != null ? done.body() : builder.instructions, parameters);
    }
  }

  // What the first pass found about a function that gets register locals.
  private record Plan(boolean nested, boolean hasTry, Map<String, Binding> bindings) {}

  /// Why a function keeps its bindings in a scope on the heap and does not get register locals.
  ///
  /// @param reason the cause, for a person
  /// @param pc the instruction that causes it, or -1 if the whole function causes it
  public record Kept(String reason, int pc) {}

  /// Tells why a function keeps its bindings in a scope on the heap. This follows the decision of
  /// the register lowering. The instructions of a function that keeps its bindings do not change in
  /// the lowering, so the decision is the same after it.
  ///
  /// @param code a body
  /// @return the reason, or null if the body gets register locals
  public static Kept keptReason(Code code) {
    var body = code.instructions();
    if (!body.isEmpty() && body.getFirst().op() == Op.LOCALS) return null;
    if (code.pending() == null)
      return new Kept("only the body of a function can keep its variables in fast storage", -1);
    return keptReason(
        body,
        code.params(),
        !code.shape().simple(),
        code.usesArguments(),
        code.arrow(),
        code.vars());
  }

  // The reason that a body keeps its bindings, or null if it gets register locals. Each lexical
  // block has a fixed range of slots. When a closure or direct eval can observe an environment,
  // the whole function stays on the binding-cell path.
  @SuppressWarnings("unchecked")
  private static Kept keptReason(
      List<Instruction> code,
      List<String> params,
      boolean nonSimple,
      boolean usesArguments,
      boolean arrow,
      Set<String> vars) {
    if (nonSimple)
      return new Kept("the parameters have default values or destructuring patterns", -1);
    if (usesArguments && arrow) return new Kept("the arrow function uses `arguments`", -1);
    if (!vars.isEmpty() && !SPECIALIZE)
      return new Kept("the engine does not optimize for the types of values", -1);
    var bindings = (Map<String, Binding>) code.getFirst().data();
    for (var binding : bindings.values())
      if (binding.function() != null)
        return new Kept("a function declaration in the function can see its variables", -1);
    int depth = 0, function = -1;
    boolean nested = false;
    for (int i = 1; i < code.size(); i++) {
      var ins = code.get(i);
      switch (ins.op()) {
        case ENTER -> {
          if (ins.left() != 0 || ins.right() != 0)
            return new Kept(
                ins.left() < 0
                    ? "the function has a `with` statement"
                    : "the parameters have default values",
                i);
          var block = (Map<String, Binding>) ins.data();
          if (!block.isEmpty()) {
            if (!SPECIALIZE)
              return new Kept("the engine does not optimize for the types of values", i);
            for (var binding : block.values())
              if (binding.function() != null)
                return new Kept("a function declaration in a block can see the variables", i);
            nested = true;
            depth++;
          }
        }
        case LEAVE -> {
          if (--depth < 0)
            return new Kept("the blocks of the function have an unusual structure", i);
        }
        case FUNCTION -> {
          if (!SPECIALIZE
              || usesArguments
              || !vars.isEmpty()
              || !bindings.isEmpty()
              || !(ins.data() instanceof Code inner)
              || !ignoresParameters(inner, params))
            return new Kept("a closure can see the variables of the function", i);
          if (function < 0) function = i;
        }
        case COERCE -> {
          return new Kept("a destructuring pattern reads its value from the variables", i);
        }
        case EVAL -> {
          return new Kept("a direct `eval` can see the variables of the function", i);
        }
        case CLASS -> {
          return new Kept("a class in the function can see its variables", i);
        }
        // A delete of a name searches the scope, so it must find the bindings there. A delete of
        // a property does not read the scope.
        case DELETE -> {
          if (ins.left() < 0)
            return new Kept("a `delete` of a variable name searches the variables", i);
        }
        default -> {}
      }
    }
    // A for-in body can exit its environment by jumping instead of a matching LEAVE.
    if (depth != 0) return new Kept("a `for`-`in` loop leaves a block early", -1);
    if (function >= 0 && nested)
      return new Kept(
          "the function has a closure and a block with `let` or `const` variables", function);
    return null;
  }

  // The plan for the lowering of the body, or null if it keeps its bindings.
  @SuppressWarnings("unchecked")
  private static Plan plan(InstructionBuilder builder, List<String> params) {
    var code = builder.instructions;
    if (keptReason(
            code, params, builder.nonSimple, builder.usesArguments, builder.arrow, builder.vars)
        != null) return null;
    boolean nested = false, hasTry = false;
    for (int i = 1; i < code.size(); i++) {
      var ins = code.get(i);
      if (ins.op() == Op.ENTER && !((Map<String, Binding>) ins.data()).isEmpty()) nested = true;
      if (ins.op() == Op.TRY) hasTry = true;
    }
    return new Plan(nested, hasTry, (Map<String, Binding>) code.getFirst().data());
  }

  @SuppressWarnings("unchecked")
  private static void lower(InstructionBuilder builder, List<String> params, Plan plan) {
    var code = builder.instructions;
    var bindings = plan.bindings();
    boolean nested = plan.nested(), hasTry = plan.hasTry();
    // Compaction would have to remap every handler, and leaves no completion to unwind.
    if (!SPECIALIZE) {
      if (!hasTry) compactLocals(builder, params, bindings);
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
    for (String param : params) scope.put(param, new Local(builder.alloc(), null, true));
    if (builder.usesArguments) scope.put("arguments", new Local(builder.alloc(), null, false));
    // A var redeclaration shares its parameter slot. Only new names start as undefined.
    int fromVar = 0, toVar = 0;
    if (!builder.vars.isEmpty()) {
      fromVar = builder.registers;
      for (String id : ordered(builder.vars)) {
        Local prior = scope.get(id);
        scope.put(
            id,
            prior == null
                ? new Local(builder.alloc(), null, true)
                : new Local(prior.slot(), prior.binding(), true));
      }
      toVar = builder.registers;
    }
    scope.allocate(builder, bindings);
    code.set(
        0, new Instruction(Op.LOCALS, fromVar, base, toVar, bindings, code.getFirst().offset()));
    // A compact body has one fixed lexical environment. The loop writes its kept instructions to a
    // new list at once, and target maps each old pc to its new pc.
    boolean compact = !nested && !hasTry;
    int size = code.size();
    List<Instruction> kept = compact ? new ArrayList<>(size) : null;
    int[] target = compact ? new int[size + 1] : null;
    if (compact) kept.add(code.getFirst());
    for (int i = 1; i < size; i++) {
      var ins = code.get(i);
      if (!catchStarts.isEmpty()) {
        for (int k = catchEnds.getOrDefault(i, 0); k > 0; k--) scope = scope.outer;
        if (catchStarts.containsKey(i)) {
          scope = new Scope(scope);
          scope.put(catchStarts.get(i), CAUGHT);
        }
      }
      Instruction replacement = ins;
      if (nested && ins.op() == Op.ENTER) {
        var block = (Map<String, Binding>) ins.data();
        if (!block.isEmpty()) {
          scope = new Scope(scope);
          int from = builder.registers;
          scope.allocate(builder, block);
          replacement =
              new Instruction(Op.RESET_LOCALS, 0, from, builder.registers, null, ins.offset());
        }
      } else if (ins.op() == Op.LEAVE || ins.op() == Op.REBIND) {
        // Keep one instruction at every original PC, including the iteration boundary.
        // This keeps the steps that the code charges, jumps, break/continue and source positions.
        if (ins.op() == Op.LEAVE) scope = scope.outer;
        replacement = new Instruction(Op.LOCALS, 0, 0, 0, null, ins.offset());
      } else if (ins.data() instanceof String id
          && NAMED.contains(ins.op())
          && scope.find(id) instanceof Local local)
        replacement = lowered(ins, id, local, nested, compact);
      if (compact) {
        target[i] = kept.size();
        keep(kept, replacement);
      } else if (replacement != ins) code.set(i, replacement);
    }
    if (compact) compacted(builder, size, target, kept);
  }

  // The instruction that uses the register local in the place of the named binding.
  private static Instruction lowered(
      Instruction ins, String id, Local local, boolean nested, boolean compact) {
    int slot = local.slot();
    var binding = local.binding();
    return switch (ins.op()) {
      case RESOLVE ->
          nested
              ? new Instruction(Op.LOCALS, 0, 0, 0, null, ins.offset())
              : compact && local.declared() ? REMOVED : ins;
      case GET ->
          new Instruction(
              binding == null ? Op.MOVE : Op.READ_LOCAL, ins.dest(), slot, 0, id, ins.offset());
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
  }

  // typeof of a register local. Only a binding with a temporal dead zone can throw, so the others
  // become the UNARY form. Optimized code does that form without a helper or a frame.
  private static Instruction typeOf(Instruction ins, int slot, boolean initialized) {
    return initialized
        ? new Instruction(Op.UNARY, ins.dest(), slot, 0, Operator.TYPEOF, ins.offset())
        : new Instruction(Op.TYPE_NAME, ins.dest(), slot, 1, ins.data(), ins.offset());
  }

  // These functions have one fixed lexical environment. Remap every branch
  // (including the end sentinel) when discarding scope and completion bookkeeping.
  static void compactLocals(
      InstructionBuilder builder, List<String> params, Map<String, Binding> bindings) {
    var original = builder.instructions;
    int[] target = new int[original.size() + 1];
    List<Instruction> kept = new ArrayList<>(original.size());
    for (int pc = 0; pc < original.size(); pc++) {
      target[pc] = kept.size();
      var ins = original.get(pc);
      if (pc == 0) kept.add(ins);
      // Local references always exist. Preserve TDZ and const errors at PutValue.
      else if (ins.op() != Op.RESOLVE
          || !params.contains(ins.data())
              && !bindings.containsKey(ins.data())
              && !builder.vars.contains(ins.data())) keep(kept, ins);
    }
    compacted(builder, original.size(), target, kept);
  }

  // Adds the instruction to a compact body, without the records of scopes and completions.
  private static void keep(List<Instruction> kept, Instruction ins) {
    switch (ins.op()) {
      case ENTER, RESULT, SAVE_ENV -> {}
      case EXIT_LOOP -> kept.add(new Instruction(Op.JUMP, 0, 0, 0, ins.data(), ins.offset()));
      default -> kept.add(ins);
    }
  }

  // Makes the kept instructions the body, and moves each branch target and strict pc to its new
  // pc. The end sentinel moves too.
  private static void compacted(
      InstructionBuilder builder, int size, int[] target, List<Instruction> kept) {
    target[size] = kept.size();
    builder.instructions = kept;
    var strict = builder.strictPcs;
    if (strict != null) {
      var moved = new BitSet();
      for (int pc = strict.nextSetBit(0); pc >= 0 && pc < size; pc = strict.nextSetBit(pc + 1))
        if (target[pc + 1] > target[pc]) moved.set(target[pc]);
      builder.strictPcs = moved;
    }
    for (int i = 0; i < kept.size(); i++) {
      var ins = kept.get(i);
      switch (ins.op()) {
        case FALSE, OPTIONAL, PRESENT, TRUE, JUMP, NEXT ->
            kept.set(
                i,
                new Instruction(
                    ins.op(),
                    ins.dest(),
                    ins.left(),
                    ins.right(),
                    target[(int) ins.data()],
                    ins.offset()));
        default -> {}
      }
    }
  }
}
