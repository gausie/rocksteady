package rocksteady.internal.bytecode;

import static java.lang.constant.ConstantDescs.*;
import static rocksteady.internal.bytecode.BytecodeLinkage.*;
import static rocksteady.internal.bytecode.BytecodeLinkage.Numeric.*;

import java.lang.classfile.*;
import java.lang.constant.*;
import java.lang.invoke.*;
import java.util.*;
import rocksteady.internal.compiler.Instructions.Code;
import rocksteady.internal.compiler.Instructions.Op;
import rocksteady.internal.runtime.RuntimeRealm;

/** Emits a stateless numeric method. Host targets and binding guards are arguments at run time. */
record NumericEmitter(
    Code code,
    boolean[] bool,
    int dynamicUse,
    boolean linked,
    boolean primitive,
    int start,
    int[] inputs) {
  NumericEmitter(Code code, boolean[] bool, int dynamicUse, boolean linked, boolean primitive) {
    this(code, bool, dynamicUse, linked, primitive, 0, null);
  }

  private static final SequencedMap<String, MethodHandle> methods =
      new LinkedHashMap<>(32, .75f, true);
  private static final MethodTypeDesc ENTRY =
      MethodTypeDesc.of(CD_Object, REALM, CD_Object.arrayType());
  private static final MethodTypeDesc DIRECT =
      MethodTypeDesc.of(CD_double, REALM, CD_Object, CD_double, CD_double);

  MethodHandle method() {
    String key = cacheKey();
    synchronized (methods) {
      MethodHandle method = methods.get(key);
      if (method != null) return method;
    }
    // Other realms can generate unrelated methods or read their own disk cache concurrently.
    MethodHandle generated = generate(key);
    synchronized (methods) {
      MethodHandle prior = methods.putIfAbsent(key, generated);
      if (methods.size() > 256) methods.pollFirstEntry();
      return prior == null ? generated : prior;
    }
  }

  private MethodHandle generate(String key) {
    var bytes =
        DiskCodeCache.load(
            () -> key,
            () ->
                ClassFile.of()
                    .build(
                        LEAF,
                        c ->
                            c.withMethodBody(
                                ENTRY_NAME,
                                primitive ? DIRECT : ENTRY,
                                ClassFile.ACC_STATIC,
                                this::emit)));
    try {
      var lookup = MethodHandles.lookup().defineHiddenClass(bytes, true);
      return lookup.findStatic(
          lookup.lookupClass(),
          ENTRY_NAME,
          primitive
              ? MethodType.methodType(
                  double.class, RuntimeRealm.class, Object.class, double.class, double.class)
              : MethodType.methodType(Object.class, RuntimeRealm.class, Object[].class));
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
    if (inputs != null) {
      key.append("/tail/").append(start);
      for (int input : inputs) key.append(bool[input] ? 'b' : 'd').append(input);
    }
    for (var i : code.instructions().subList(start, code.instructions().size())) {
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

  private static int slot(int r) {
    return 6 + 2 * r;
  }

  private void emit(CodeBuilder out) {
    var ops = code.instructions();
    // A whole numeric method pays for frame exit here. A specialized suffix returns to
    // executeFrames, which charges the exit itself.
    BitSet starts = new BitSet();
    starts.set(start);
    starts.set(ops.size());
    if (dynamicUse >= 0) starts.set(dynamicUse + 1);
    for (int pc = start; pc < ops.size(); pc++) {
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
    if (inputs != null) {
      for (int input : inputs) {
        out.aload(1).loadConstant(input).aaload();
        if (bool[input])
          out.checkcast(CD_Boolean)
              .invokevirtual(CD_Boolean, "booleanValue", MethodTypeDesc.of(CD_boolean))
              .istore(slot(input));
        else
          out.checkcast(CD_Double)
              .invokevirtual(CD_Double, "doubleValue", MethodTypeDesc.of(CD_double))
              .dstore(slot(input));
      }
    } else
      for (int k = 0; k < code.params().size(); k++)
        if (primitive) out.dload(2 + 2 * k).dstore(slot(ops.getFirst().left() + k));
        else
          out.aload(1)
              .loadConstant(k)
              .aaload()
              .checkcast(CD_Number)
              .invokevirtual(CD_Number, "doubleValue", MethodTypeDesc.of(CD_double))
              .dstore(slot(ops.getFirst().left() + k));
    for (int pc = start; pc < ops.size(); pc++) {
      out.labelBinding(labels[pc]);
      if (starts.get(pc)) {
        int end = starts.nextSetBit(pc + 1);
        int count = end - pc + (inputs == null && ops.get(end - 1).op() == Op.RETURN ? 1 : 0);
        CHARGE.emit(out.aload(0).loadConstant(count));
      }
      var i = ops.get(pc);
      int a = slot(i.left()), b = slot(i.right()), d = slot(i.dest());
      switch (i.op()) {
        case LOCALS, GET -> {}
        case CALL -> {
          var args = (List<?>) i.data();
          if (linked()) {
            out.aload(1).checkcast(COMPILER).aload(0);
            for (int k = 0; k < 2; k++) {
              if (k < args.size()) out.dload(slot((int) args.get(k)));
              else out.dconst_0();
            }
            DIRECT_CALL.emit(out).dstore(d);
            break;
          }
          int arg = (int) args.getFirst();
          if (dynamicUse >= 0)
            UNARY.emit(out.aload(0).aload(1).checkcast(HOST).dload(slot(arg))).astore(d);
          else APPLY.emit(out.aload(1).checkcast(NUMERIC_HOST).dload(slot(arg))).dstore(d);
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
            ARITHMETIC.emit(out.aload(a).dload(b).ldc(op)).dstore(d);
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
