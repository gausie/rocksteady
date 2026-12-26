package ie.gaus.rocksteady.internal.compiler;

import ie.gaus.rocksteady.internal.compiler.ScriptCompiler.Loop;
import ie.gaus.rocksteady.internal.ir.Instructions;
import ie.gaus.rocksteady.internal.ir.Instructions.Instruction;
import ie.gaus.rocksteady.internal.ir.Instructions.Op;
import ie.gaus.rocksteady.internal.objects.ObjectLiterals.Elements;
import ie.gaus.rocksteady.internal.objects.ObjectLiterals.Layout;
import java.util.*;

/** Mutable instruction and scope state for a single script or function under construction. */
class InstructionBuilder {
  boolean classInitializer, method, derivedConstructor, nonSimple, formal, noIn;
  // Set from the parent when created and by a "use strict" directive.
  boolean strict, yieldRestricted;
  // In sloppy code, the instructions a class makes strict.
  BitSet strictPcs;
  // Set by parameters() when they are not simple.
  Instructions.ParameterShape shape;
  Map<String, Loop> labels;
  List<String> pendingLabels;
  Loop iteration;

  List<Instruction> instructions = new ArrayList<>();
  int registers;
  Loop loop;
  int tryDepth;
  boolean generator, async, usesArguments, arrow, topArrow, awaitRestricted;
  final Deque<Set<String>> varScopes;
  final Set<String> vars;
  boolean exportingVars;
  final BlockFunctionHoisting blockFunctions;
  // Name resolution that a with statement or a sloppy direct eval can change (DynamicNames).
  int start, withDepth;
  boolean inWith, hasWith, evalNames, directEval, staticReferences;
  Set<String> params = Set.of();
  InstructionBuilder parent;

  private List<String> lastKeys = List.of();

  InstructionBuilder() {
    varScopes = new ArrayDeque<>();
    vars = new HashSet<>();
    blockFunctions = new BlockFunctionHoisting();
  }

  // A copy with only the state that the register lowering of a finished function reads (see
  // LocalLowering.Pending). Most functions never run, and their bodies wait for the lowering for as
  // long as the program keeps them. Thus the copy does not keep the parser state.
  InstructionBuilder(InstructionBuilder finished, Set<String> vars) {
    varScopes = null;
    blockFunctions = null;
    this.vars = vars;
    instructions = new ArrayList<>(finished.instructions);
    registers = finished.registers;
    strictPcs = finished.strictPcs;
    nonSimple = finished.nonSimple;
    usesArguments = finished.usesArguments;
    arrow = finished.arrow;
  }

  // The parser has already ruled out spreads. Holes and non-literal expressions
  // keep their normal instructions, including any side effects between elements.
  void arrayLiteral(int start, int array, int length) {
    if (length < 8
        || instructions.size() - start - 1 != 2 * length
        || registers != array + 1 + length) return;
    var values = new Object[length];
    for (int j = 0; j < length; j++) {
      var value = instructions.get(start + 1 + 2 * j);
      var property = instructions.get(start + 2 + 2 * j);
      if (!(value.op() == Op.VALUE || value.op() == Op.OBJECT && value.data() instanceof Layout)
          || value.dest() != array + 1 + j
          || property.op() != Op.DEFINE
          || property.left() != array
          || property.right() != value.dest()
          || !(property.data() instanceof Double)) return;
      values[j] = value.data();
    }
    replaceLiteral(start, array, Op.ARRAY, new Elements(values));
  }

  // A contiguous sequence of name/primitive pairs has no side effects, jumps, computed
  // keys or escaping temporaries. Preserve all original instruction charges at execution.
  void literal(int start, int object) {
    int width = instructions.size() - start - 1;
    if (width < 2 || width > 32 || width % 2 != 0) return;
    int n = width / 2;
    if (registers != object + 1 + n) return;
    boolean match = lastKeys.size() == n;
    for (int j = 0; j < n; j++) {
      var value = instructions.get(start + 1 + 2 * j);
      var property = instructions.get(start + 2 + 2 * j);
      if (value.op() != Op.VALUE
          || value.dest() != object + 1 + j
          || property.op() != Op.DEFINE
          || property.left() != object
          || property.right() != value.dest()
          || !(property.data() instanceof String key)
          || key.length() > 128) return;
      match = match && lastKeys.get(j).equals(key);
    }
    if (!match) {
      var keys = new ArrayList<String>(n);
      for (int j = 0; j < n; j++) {
        String key = (String) instructions.get(start + 2 + 2 * j).data();
        if (keys.contains(key)) return;
        keys.add(key);
      }
      lastKeys = List.copyOf(keys);
    }
    var values = new Object[n];
    for (int j = 0; j < n; j++) values[j] = instructions.get(start + 1 + 2 * j).data();
    replaceLiteral(start, object, Op.OBJECT, new Layout(lastKeys, values));
  }

  private void replaceLiteral(int start, int object, Op op, Object layout) {
    int offset = instructions.get(start).offset();
    instructions.subList(start + 1, instructions.size()).clear();
    instructions.set(start, new Instruction(op, object, 0, 0, layout, offset));
    registers = object + 1;
  }

  int alloc() {
    return registers++;
  }
}
