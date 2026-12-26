package ie.gaus.rocksteady.internal.ir;

import ie.gaus.rocksteady.internal.ir.Instructions.Code;
import java.util.List;

/// The data of a CLASS instruction.
public record ClassBody(
    String name,
    Object inferredName,
    Code constructor,
    List<ClassMethod> methods,
    int base,
    boolean implicit,
    List<Decorator> decorators) {}
