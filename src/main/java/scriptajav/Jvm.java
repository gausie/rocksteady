package scriptajav;

import static java.lang.constant.ConstantDescs.*;
import static scriptajav.Compiler.*;

import java.lang.classfile.*;
import java.lang.constant.*;
import java.lang.invoke.*;
import java.util.*;

/**
 * Numeric functions with guarded numeric callees. Every guard runs before the first guest
 * instruction.
 */
final class Jvm {
  private static final ClassDesc REALM = Engine.Realm.class.describeConstable().orElseThrow();
  private static final MethodTypeDesc ENTRY =
      MethodTypeDesc.of(CD_Object, REALM, CD_Object.arrayType());
  private static final ClassDesc HOST = Engine.Host.class.describeConstable().orElseThrow();
  private static final MethodTypeDesc DIRECT =
      MethodTypeDesc.of(CD_double, REALM, CD_Object, CD_double, CD_double);

  record Link(Jvm target, java.util.function.BooleanSupplier valid) {}

  private static final ClassDesc JVM = Jvm.class.describeConstable().orElseThrow();
  private final Object host;

  boolean linked() {
    return host instanceof Link;
  }

  boolean valid() {
    return !(host instanceof Link link) || link.valid.getAsBoolean();
  }

  boolean leaf() {
    return host == null;
  }

  private final int dynamicUse;
  private static final ClassDesc NUMERIC =
      Engine.NumericHost.class.describeConstable().orElseThrow();
  final boolean primitive;
  final int arity;
  private final Code code;
  private final boolean[] bool;
  private final MethodHandle entry;

  static Jvm compile(Code code, java.util.function.Function<String, Object> resolve) {
    if (code.usesArguments()
        || code.registers() > 256
        || code.instructions().size() > 512
        || code.instructions().getFirst().op() != Op.LOCALS) return null;
    if (code.instructions().stream().anyMatch(i -> i.op() == Op.OBJECT)) {
      code = scalarize(code);
      if (code == null) return null;
    }
    boolean[] bool = new boolean[code.registers()];

    Object host = null;
    boolean primitive = code.params().size() <= 2;
    for (var i : code.instructions()) {
      if (i.op() == Op.GET) {
        host = resolve.apply((String) i.data());
        if (host == null) return null;
      }
    }
    int dynamicUse = -1;
    if (host instanceof Engine.Host && !(host instanceof Engine.NumericHost)) {
      dynamicUse = consumer(code);
      if (dynamicUse < 0) return null;
    }
    if (!eligible(
        code, bool, dynamicUse, host instanceof Link link ? link.target.code.params().size() : 1))
      return null;
    for (var i : code.instructions()) if (i.op() == Op.RETURN && bool[i.left()]) primitive = false;
    if (host != null && !primitive) return null;
    return new Jvm(code, bool, host, primitive, dynamicUse);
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
        false,
        false,
        false,
        code.arrow(),
        code.classInitializer(),
        code.legacyForTests(),
        code.vars(),
        regs,
        List.copyOf(ops),
        code.span());
  }

  // Keep the untyped result boxed until its sole use. The block between
  // call and coercion must be straight-line and cannot observe the result.
  private static int consumer(Code code) {
    int result = -1;
    var ops = code.instructions();
    for (int pc = 0; pc < ops.size(); pc++) {
      var i = ops.get(pc);
      if (i.op() == Op.CALL) {
        result = i.dest();
        continue;
      }
      if (result < 0 || i.op() == Op.MOVE || i.op() == Op.READ_LOCAL || i.op() == Op.VALUE)
        continue;
      if (i.op() == Op.BINARY
          && i.left() == result
          && Set.of("-", "*", "/", "%").contains(i.data())) return pc;
      return -1;
    }
    return -1;
  }

  // Intersect defined slots at joins. Back edges only add definitions.
  // Comparison results are single-use temporaries, never numeric locals.
  private static boolean eligible(Code code, boolean[] bool, int dynamicUse, int arity) {
    var ops = code.instructions();
    BitSet[] incoming = new BitSet[ops.size() + 1];
    int base = ops.getFirst().left();
    int hostSlot = -1;
    boolean called = false;
    boolean branch = false;
    incoming[0] = new BitSet();
    incoming[0].set(base, base + code.params().size());
    for (int pc = 0; pc < ops.size(); pc++) {
      if (incoming[pc] == null) return false;
      var live = (BitSet) incoming[pc].clone();
      var i = ops.get(pc);
      int a = i.left(), b = i.right(), d = i.dest();
      switch (i.op()) {
        case GET -> {
          if (branch || hostSlot != -1 || d >= base) return false;
          hostSlot = d;
        }
        case CALL -> {
          if (hostSlot < 0 || called || a != hostSlot || b != -1) return false;
          var args = (List<?>) i.data();
          if (args.size() != arity) return false;
          for (Object index : args) {
            int arg = (int) index;
            if (!live.get(arg) || bool[arg]) return false;
          }
          called = true;
          if (dynamicUse < 0) live.set(d);
        }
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
          if ((pc != dynamicUse && !live.get(a)) || !live.get(b) || bool[a] || bool[b])
            return false;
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
          branch = true;
          if (hostSlot >= 0 && !called) return false;
          if (i.op() != Op.JUMP && (!live.get(a) || !bool[a])) return false;
          int target = (int) i.data();
          if (target <= pc) {
            if (dynamicUse >= 0) return false;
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
    return (hostSlot < 0 || called) && incoming[ops.size()] == null;
  }

  private static void merge(BitSet[] incoming, int pc, BitSet live) {
    if (incoming[pc] == null) incoming[pc] = (BitSet) live.clone();
    else incoming[pc].and(live);
  }

  private Jvm(Code code, boolean[] bool, Object host, boolean primitive, int dynamicUse) {
    this.dynamicUse = dynamicUse;
    this.host = host;
    this.primitive = primitive;
    this.arity = code.params().size();
    this.code = code;
    this.bool = bool;
    var bytes =
        ClassCache.load(
            this::cacheKey,
            () ->
                ClassFile.of()
                    .build(
                        ClassDesc.of("scriptajav.Leaf"),
                        c ->
                            c.withMethodBody(
                                "run",
                                primitive ? DIRECT : ENTRY,
                                ClassFile.ACC_STATIC,
                                this::emit)));
    try {
      var lookup = MethodHandles.lookup().defineHiddenClass(bytes, true);
      entry =
          lookup.findStatic(
              lookup.lookupClass(),
              "run",
              primitive
                  ? MethodType.methodType(
                      double.class, Engine.Realm.class, Object.class, double.class, double.class)
                  : MethodType.methodType(Object.class, Engine.Realm.class, Object[].class));
    } catch (ReflectiveOperationException e) {
      throw new AssertionError(e);
    }
  }

  // Only embed the operands consumed by emit. Binding names and realm values
  // are deliberately absent so a hit cannot capture another script's globals.
  private String cacheKey() {
    StringBuilder key =
        new StringBuilder("numeric/")
            .append(primitive)
            .append('/')
            .append(linked())
            .append('/')
            .append(dynamicUse)
            .append('/')
            .append(code.params().size());
    for (var i : code.instructions()) {
      key.append(';')
          .append(i.op())
          .append(':')
          .append(i.dest())
          .append(':')
          .append(i.left())
          .append(':')
          .append(i.right());
      switch (i.op()) {
        case VALUE, ADD, LESS, BINARY, TRUE, FALSE, JUMP, CALL -> key.append(':').append(i.data());
        default -> {}
      }
    }
    return key.toString();
  }

  boolean accepts(Object[] args) {
    if (args.length != arity) return false;
    for (Object v : args) if (!(v instanceof Double || v instanceof Integer)) return false;
    return true;
  }

  double direct(Engine.Realm realm, double x, double y) {
    try {
      return (double)
          entry.invokeExact(realm, host instanceof Link link ? (Object) link.target : host, x, y);
    } catch (RuntimeException | Error e) {
      throw e;
    } catch (Throwable e) {
      throw new AssertionError(e);
    }
  }

  Object run(Engine.Realm realm, Object[] args) {
    if (primitive)
      return direct(
          realm,
          args.length > 0 ? ((Number) args[0]).doubleValue() : 0,
          args.length > 1 ? ((Number) args[1]).doubleValue() : 0);
    try {
      return entry.invokeExact(realm, args);
    } catch (RuntimeException | Error e) {
      throw e;
    } catch (Throwable e) {
      throw new AssertionError(e);
    }
  }

  private static int slot(int r) {
    return 6 + 2 * r;
  }

  private void emit(CodeBuilder out) {
    var ops = code.instructions();
    // Charge only executed blocks. Each return also consumes the frame-exit step.
    BitSet starts = new BitSet();
    starts.set(0);
    starts.set(ops.size());
    if (dynamicUse >= 0) starts.set(dynamicUse + 1);
    for (int pc = 0; pc < ops.size(); pc++) {
      var ins = ops.get(pc);
      switch (ins.op()) {
        case JUMP, TRUE, FALSE -> {
          starts.set((int) ins.data());
          starts.set(pc + 1);
        }
        case RETURN, CALL -> starts.set(pc + 1);
        default -> {}
      }
    }
    Label[] labels = new Label[ops.size()];
    Arrays.setAll(labels, k -> out.newLabel());
    for (int k = 0; k < code.params().size(); k++)
      if (primitive) out.dload(2 + 2 * k).dstore(slot(ops.getFirst().left() + k));
      else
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
        case LOCALS, GET -> {}
        case CALL -> {
          var args = (List<?>) i.data();
          if (linked()) {
            out.aload(1).checkcast(JVM).aload(0);
            for (int k = 0; k < 2; k++) {
              if (k < args.size()) out.dload(slot((int) args.get(k)));
              else out.dconst_0();
            }
            out.invokevirtual(
                    JVM, "direct", MethodTypeDesc.of(CD_double, REALM, CD_double, CD_double))
                .dstore(d);
            break;
          }
          int arg = (int) args.getFirst();
          if (dynamicUse >= 0)
            out.aload(0)
                .aload(1)
                .checkcast(HOST)
                .dload(slot(arg))
                .invokevirtual(REALM, "invokeUnary", MethodTypeDesc.of(CD_Object, HOST, CD_double))
                .astore(d);
          else
            out.aload(1)
                .checkcast(NUMERIC)
                .dload(slot(arg))
                .invokevirtual(NUMERIC, "apply", MethodTypeDesc.of(CD_double, CD_double))
                .dstore(d);
        }
        case VALUE -> out.ldc((Double) i.data()).dstore(d);
        case MOVE, READ_LOCAL, WRITE_LOCAL -> out.dload(a).dstore(d);
        case TRUE -> out.iload(a).ifne(labels[(int) i.data()]);
        case FALSE -> out.iload(a).ifeq(labels[(int) i.data()]);
        case JUMP -> out.goto_(labels[(int) i.data()]);
        case RETURN -> {
          if (primitive) {
            out.dload(a).dreturn();
            break;
          }
          if (bool[i.left()])
            out.iload(a)
                .invokestatic(CD_Boolean, "valueOf", MethodTypeDesc.of(CD_Boolean, CD_boolean));
          else
            out.dload(a)
                .invokestatic(CD_Double, "valueOf", MethodTypeDesc.of(CD_Double, CD_double));
          out.areturn();
        }
        case ADD, LESS, BINARY -> {
          String op = (String) i.data();
          if (pc == dynamicUse) {
            out.aload(a)
                .dload(b)
                .ldc(op)
                .invokestatic(
                    Engine.class.describeConstable().orElseThrow(),
                    "hostArithmetic",
                    MethodTypeDesc.of(CD_double, CD_Object, CD_double, CD_String))
                .dstore(d);
            break;
          }
          out.dload(a).dload(b);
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
