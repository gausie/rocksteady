package ie.gaus.rocksteady.internal.compiler;

import ie.gaus.rocksteady.internal.ir.Instructions.Instruction;
import ie.gaus.rocksteady.internal.ir.Instructions.Op;
import java.util.*;
import java.util.function.Predicate;

/**
 * Decides which function declarations in blocks of sloppy code also get a var binding (Annex
 * B.3.3). A declaration qualifies when a var of the same name in its place would not be an early
 * error. Thus no scope between its block and the function or script body declares the name
 * lexically. The compiler knows this only when the body ends, because a later let in an enclosing
 * block also counts. Each declaration that qualifies keeps a HOIST instruction at its position,
 * which copies the block binding to the var binding. The others become no-ops.
 */
final class BlockFunctionHoisting {
  private record Candidate(String name, int pc, List<Predicate<String>> enclosing) {}

  // The innermost scope first. Each entry tells if that scope declares a name lexically.
  private final Deque<Predicate<String>> scopes = new ArrayDeque<>();
  private List<Candidate> candidates;

  void enter(Predicate<String> declares) {
    scopes.push(declares);
  }

  void exit() {
    scopes.pop();
  }

  /** Whether a function declared now is in a block rather than directly in the body. */
  boolean inBlock() {
    return scopes.size() > 1;
  }

  /** Records the HOIST instruction at pc for a function declaration in the current block. */
  void declare(String name, int pc) {
    if (candidates == null) candidates = new ArrayList<>();
    var enclosing = new ArrayList<>(scopes);
    enclosing.removeFirst();
    candidates.add(new Candidate(name, pc, enclosing));
  }

  /**
   * Returns the names of the declarations that qualify, except those that name a parameter. Turns
   * the HOIST instructions of the others into no-ops.
   */
  Set<String> resolve(List<Instruction> code, Collection<String> params) {
    if (candidates == null) return Set.of();
    Set<String> hoisted = new LinkedHashSet<>();
    for (Candidate c : candidates) {
      boolean blocked = params.contains(c.name);
      for (var scope : c.enclosing) blocked |= scope.test(c.name);
      if (!blocked) {
        hoisted.add(c.name);
        continue;
      }
      // Keep the step charge, jump targets and source position.
      var copy = code.get(c.pc);
      code.set(c.pc, new Instruction(Op.LOCALS, 0, 0, 0, null, copy.offset()));
    }
    return hoisted;
  }
}
