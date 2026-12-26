package ie.gaus.rocksteady.internal.ir;

import ie.gaus.rocksteady.internal.ir.Instructions.Code;
import java.util.Set;

/// The compiled form of a CommonJS module, with the names that its top level declares.
public record CommonJSCode(Code code, Set<String> declaredNames) {}
