package ie.gaus.rocksteady.internal.ir;

import ie.gaus.rocksteady.internal.ir.Instructions.Instruction;
import java.util.AbstractList;
import java.util.List;
import java.util.RandomAccess;

/// A function body that gets its register lowering when code first reads it (see
/// [Instructions.Code]). The compiler makes the lowering. This package does not know the compiler,
/// so the compiler extends this class.
public abstract class PendingBody extends AbstractList<Instruction> implements RandomAccess {
  /// The lowered body. Its fields are final, so a thread that reads it without a lock sees all of
  /// them.
  ///
  /// @param body the instructions after the lowering
  /// @param registers the number of registers that a frame of the body has
  public record Lowered(List<Instruction> body, int registers) {}

  /// Lowers the body once and gives the result of the lowering.
  ///
  /// @return the lowered body
  public abstract Lowered lowered();

  @Override
  public final Instruction get(int index) {
    return lowered().body().get(index);
  }

  @Override
  public final int size() {
    return lowered().body().size();
  }
}
