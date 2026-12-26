package ie.gaus.rocksteady.internal.ir;

import java.util.List;

/// The strings of a template literal, for a TEMPLATE instruction.
public record Template(List<Object> cooked, List<String> raw, boolean module) {}
