package scriptajav.internal.compiler;

import java.util.*;
import scriptajav.internal.compiler.Instructions.Instruction;
import scriptajav.internal.compiler.ScriptCompiler.Loop;

/** Mutable instruction and scope state for a single script or function under construction. */
class InstructionBuilder {
  boolean classInitializer, method, derivedConstructor, nonSimple, formal, noIn;
  Map<String, Loop> labels;
  List<String> pendingLabels;
  Loop iteration;

  List<Instruction> instructions = new ArrayList<>();
  int registers;
  Loop loop;
  int tryDepth;
  boolean generator, async, usesArguments, arrow, topArrow, awaitRestricted;
  final Deque<Set<String>> varScopes = new ArrayDeque<>();
  final Set<String> vars = new HashSet<>();
  boolean exportingVars;

  int alloc() {
    return registers++;
  }
}
