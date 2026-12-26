package ie.gaus.rocksteady.internal.ir;

import ie.gaus.rocksteady.internal.ir.Instructions.Code;

/// The data of a FUNCTION instruction for a function that binds its own name.
public record NamedFunction(String id, Code code) {}
