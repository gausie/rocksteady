package ie.gaus.rocksteady.internal.ir;

import ie.gaus.rocksteady.internal.ir.Instructions.Code;
import ie.gaus.rocksteady.internal.ir.Instructions.Op;
import java.util.List;
import java.util.Map;

/// The compiled form of a module: its code, the modules that it depends on and its exports.
public record ModuleCode(
    Code code, List<Dependency> dependencies, Map<String, String> exports, boolean topLevelAwait) {
  public ModuleCode(Code code, List<Dependency> dependencies, Map<String, String> exports) {
    this(
        code,
        List.copyOf(dependencies),
        Map.copyOf(exports),
        code.instructions().stream().anyMatch(i -> i.op() == Op.YIELD));
  }
}
