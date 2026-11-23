package scriptajav;

import static java.lang.constant.ConstantDescs.*;
import static scriptajav.Compiler.*;

import java.lang.classfile.*;
import java.lang.constant.*;
import java.lang.invoke.*;
import java.util.*;

/** Numeric leaf functions. Every guard runs before the first guest instruction. */
final class Jvm {
  private static final ClassDesc REALM = Engine.Realm.class.describeConstable().orElseThrow();
  private static final MethodTypeDesc ENTRY =
      MethodTypeDesc.of(CD_Object, REALM, CD_Object.arrayType());
  private final Code code;
  private final boolean[] bool;
  private final MethodHandle entry;

  static Jvm compile(Code code) {
    if (code.registers() > 256
        || code.instructions().size() > 512
        || code.instructions().getFirst().op() != Op.LOCALS) return null;
    if (code.instructions().stream().anyMatch(i -> i.op() == Op.OBJECT)) {
      code = scalarize(code);
      if (code == null) return null;
    }
    boolean[] bool = new boolean[code.registers()];
    if (!eligible(code, bool)) return null;
    return new Jvm(code, bool);
  }

  // Straight-line numeric literals can use one JVM double per own property.
  // Reject escapes, inherited reads, writes to absent keys and control-flow joins.
  // Keep each original instruction position so the execution cost stays exact.
  private static Code scalarize(Code code) {
    var ops = new ArrayList<>(code.instructions());
    int regs = code.registers();
    Map<Integer, Map<String, Integer>> aliases = new HashMap<>();
    for (int pc = 1; pc < ops.size(); pc++) {
      var i = ops.get(pc);
      int a = i.left(), b = i.right(), d = i.dest();
      var fields = aliases.get(a);
      int from = -1, to = -1;
      switch (i.op()) {
        case OBJECT -> aliases.put(d, new HashMap<>());
        case MOVE, READ_LOCAL, WRITE_LOCAL -> {
          if (aliases.containsKey(d)) return null;
          if (fields == null) continue;
          if (i.op() == Op.WRITE_LOCAL) return null;
          aliases.put(d, fields);
        }
        case DEFINE, PUT, PROPERTY -> {
          if (fields == null || !(i.data() instanceof String key)) return null;
          if (i.op() == Op.DEFINE && !fields.containsKey(key)) fields.put(key, regs++);
          if (!fields.containsKey(key)) return null;
          if (i.op() == Op.PROPERTY) {
            from = fields.get(key);
            to = d;
          } else {
            if (aliases.containsKey(b)) return null;
            from = b;
            to = fields.get(key);
          }
        }
        case ADD, LESS, BINARY -> {
          if (fields != null || aliases.containsKey(b)) return null;
          continue;
        }
        case RETURN -> {
          if (fields != null) return null;
          continue;
        }
        case VALUE -> {
          continue;
        }
        default -> {
          return null;
        }
      }
      ops.set(
          pc,
          from < 0
              ? new Compiler.Instruction(Op.LOCALS, 0, 0, 0, null, i.offset())
              : new Compiler.Instruction(Op.MOVE, to, from, 0, null, i.offset()));
    }
    return new Code(
        code.params(),
        code.strict(),
        false,
        false,
        false,
        code.arrow(),
        code.vars(),
        regs,
        List.copyOf(ops));
  }

  // Intersect defined slots at joins. Back edges only add definitions.
  // Comparison results are single-use temporaries, never numeric locals.
  private static boolean eligible(Code code, boolean[] bool) {
    var ops = code.instructions();
    BitSet[] incoming = new BitSet[ops.size() + 1];
    int base = ops.getFirst().left();
    incoming[0] = new BitSet();
    incoming[0].set(base, base + code.params().size());
    for (int pc = 0; pc < ops.size(); pc++) {
      if (incoming[pc] == null) return false;
      var live = (BitSet) incoming[pc].clone();
      var i = ops.get(pc);
      int a = i.left(), b = i.right(), d = i.dest();
      switch (i.op()) {
        case LOCALS -> {}
        case VALUE -> {
          if (!(i.data() instanceof Double)) return false;
          live.set(d);
        }
        case MOVE, READ_LOCAL, WRITE_LOCAL -> {
          if (!live.get(a)
              || bool[a]
              || bool[d]
              || i.op() == Op.WRITE_LOCAL && (b != 0 || !live.get(d))) return false;
          live.set(d);
        }
        case ADD, LESS, BINARY -> {
          if (!live.get(a) || !live.get(b) || bool[a] || bool[b]) return false;
          switch ((String) i.data()) {
            case "+", "-", "*", "/", "%" -> {}
            case "<", "<=", ">", ">=" -> {
              if (live.get(d) || d >= base) return false;
              bool[d] = true;
            }
            default -> {
              return false;
            }
          }
          live.set(d);
        }
        case TRUE, FALSE, JUMP -> {
          if (i.op() != Op.JUMP && (!live.get(a) || !bool[a])) return false;
          int target = (int) i.data();
          if (target <= pc) {
            var missing = (BitSet) incoming[target].clone();
            missing.andNot(live);
            if (!missing.isEmpty()) return false;
          } else merge(incoming, target, live);
          if (i.op() == Op.JUMP) continue;
        }
        case RETURN -> {
          if (!live.get(a)) return false;
          continue;
        }
        default -> {
          return false;
        }
      }
      merge(incoming, pc + 1, live);
    }
    return incoming[ops.size()] == null;
  }

  private static void merge(BitSet[] incoming, int pc, BitSet live) {
    if (incoming[pc] == null) incoming[pc] = (BitSet) live.clone();
    else incoming[pc].and(live);
  }

  private Jvm(Code code, boolean[] bool) {
    this.code = code;
    this.bool = bool;
    var bytes =
        ClassFile.of()
            .build(
                ClassDesc.of("scriptajav.Leaf"),
                c -> c.withMethodBody("run", ENTRY, ClassFile.ACC_STATIC, this::emit));
    try {
      var lookup = MethodHandles.lookup().defineHiddenClass(bytes, true);
      entry =
          lookup.findStatic(
              lookup.lookupClass(),
              "run",
              MethodType.methodType(Object.class, Engine.Realm.class, Object[].class));
    } catch (ReflectiveOperationException e) {
      throw new AssertionError(e);
    }
  }

  boolean accepts(Object[] args) {
    if (args.length != code.params().size()) return false;
    for (Object v : args) if (!(v instanceof Double || v instanceof Integer)) return false;
    return true;
  }

  Object run(Engine.Realm realm, Object[] args) {
    try {
      return entry.invokeExact(realm, args);
    } catch (RuntimeException | Error e) {
      throw e;
    } catch (Throwable e) {
      throw new AssertionError(e);
    }
  }

  private static int slot(int r) {
    return 2 + 2 * r;
  }

  private void emit(CodeBuilder out) {
    var ops = code.instructions();
    // Charge only executed blocks. Each return also consumes the frame-exit step.
    BitSet starts = new BitSet();
    starts.set(0);
    starts.set(ops.size());
    for (int pc = 0; pc < ops.size(); pc++) {
      var ins = ops.get(pc);
      switch (ins.op()) {
        case JUMP, TRUE, FALSE -> {
          starts.set((int) ins.data());
          starts.set(pc + 1);
        }
        case RETURN -> starts.set(pc + 1);
        default -> {}
      }
    }
    Label[] labels = new Label[ops.size()];
    Arrays.setAll(labels, k -> out.newLabel());
    for (int k = 0; k < code.params().size(); k++)
      out.aload(1)
          .loadConstant(k)
          .aaload()
          .checkcast(CD_Number)
          .invokevirtual(CD_Number, "doubleValue", MethodTypeDesc.of(CD_double))
          .dstore(slot(ops.getFirst().left() + k));
    for (int pc = 0; pc < ops.size(); pc++) {
      out.labelBinding(labels[pc]);
      if (starts.get(pc)) {
        int end = starts.nextSetBit(pc + 1);
        int count = end - pc + (ops.get(end - 1).op() == Op.RETURN ? 1 : 0);
        out.aload(0)
            .loadConstant(count)
            .invokevirtual(REALM, "charge", MethodTypeDesc.of(CD_void, CD_int));
      }
      var i = ops.get(pc);
      int a = slot(i.left()), b = slot(i.right()), d = slot(i.dest());
      switch (i.op()) {
        case LOCALS -> {}
        case VALUE -> out.ldc((Double) i.data()).dstore(d);
        case MOVE, READ_LOCAL, WRITE_LOCAL -> out.dload(a).dstore(d);
        case TRUE -> out.iload(a).ifne(labels[(int) i.data()]);
        case FALSE -> out.iload(a).ifeq(labels[(int) i.data()]);
        case JUMP -> out.goto_(labels[(int) i.data()]);
        case RETURN -> {
          if (bool[i.left()])
            out.iload(a)
                .invokestatic(CD_Boolean, "valueOf", MethodTypeDesc.of(CD_Boolean, CD_boolean));
          else
            out.dload(a)
                .invokestatic(CD_Double, "valueOf", MethodTypeDesc.of(CD_Double, CD_double));
          out.areturn();
        }
        case ADD, LESS, BINARY -> {
          out.dload(a).dload(b);
          String op = (String) i.data();
          if (bool[i.dest()]) {
            if (op.startsWith("<")) out.dcmpg();
            else out.dcmpl();
            Opcode branch =
                switch (op) {
                  case "<" -> Opcode.IFLT;
                  case "<=" -> Opcode.IFLE;
                  case ">" -> Opcode.IFGT;
                  default -> Opcode.IFGE;
                };
            out.ifThenElse(branch, t -> t.iconst_1(), f -> f.iconst_0()).istore(d);
          } else {
            switch (op) {
              case "+" -> out.dadd();
              case "-" -> out.dsub();
              case "*" -> out.dmul();
              case "/" -> out.ddiv();
              default -> out.drem();
            }
            out.dstore(d);
          }
        }
        default -> throw new AssertionError(i);
      }
    }
  }
}
