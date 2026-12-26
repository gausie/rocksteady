package ie.gaus.rocksteady.internal.ir;

import ie.gaus.rocksteady.internal.ir.Instructions.Code;
import ie.gaus.rocksteady.internal.ir.Instructions.Op;
import java.util.List;

/// A method, accessor or field of a class body.
public record ClassMethod(
    Object name,
    boolean isStatic,
    Op kind,
    Code code,
    List<Decorator> decorators,
    boolean accessor) {}
