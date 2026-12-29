package ie.gaus.rocksteady.internal.bytecode;

import static ie.gaus.rocksteady.internal.bytecode.Body.*;
import static ie.gaus.rocksteady.internal.bytecode.BytecodeLinkage.*;
import static ie.gaus.rocksteady.internal.bytecode.BytecodeLinkage.Optimized.*;
import static java.lang.constant.ConstantDescs.*;

import ie.gaus.rocksteady.internal.ir.Instructions.Op;
import ie.gaus.rocksteady.internal.ir.Operator;
import ie.gaus.rocksteady.internal.objects.SiteKind;
import java.lang.classfile.*;
import java.lang.constant.*;
import java.util.*;

/**
 * Emits one JVM method of an optimized body. The framed and the frameless entries run the native
 * instructions with the same code. The subclasses supply what is different, such as where a
 * register lives when it is not in a JVM local and how the method returns.
 */
abstract sealed class OpEmitter permits FramedEmitter, FramelessEmitter {
  final Body body;
  final TypeFlow flow;
  final StoragePlan plan;
  final FramelessPlan frameless;
  CodeBuilder out;
  Label[] labels;
  // Where each register lives in this method, and the temporaries it uses.
  byte[] storage;
  int[] slot;
  int tempD, tempO, tempF;

  OpEmitter(Body body, TypeFlow flow, StoragePlan plan, FramelessPlan frameless) {
    this.body = body;
    this.flow = flow;
    this.plan = plan;
    this.frameless = frameless;
  }

  // Push the value of a register untouched since entry that is not in a JVM local.
  abstract void initialValue(int r);

  // Whether a register in an object local can be unset there, so its value is a constant.
  boolean unset(int r, int s) {
    return false;
  }

  abstract void setPc(int pc);

  abstract void returnOp(int pc, int a, int[] st);

  // After a call that always throws.
  abstract void thrown();

  // A speculated result of a binary operation is on the stack. Unbox it into its destination,
  // or leave the optimized code if it is not a number.
  abstract void speculatedResult(int pc);

  // Leave the realm, the caller and the call's position for a frameless call site.
  abstract void callContext(int pc);

  // Whether the call at pc is a tail call that returns this method's result.
  boolean tailCall(int pc) {
    return false;
  }

  // Marks the code of a call in tail position, before and after the call.
  void tailCallLine(int pc, boolean before) {}

  // The result of this method, for a tail call.
  ClassDesc entryResult() {
    return CD_Object;
  }

  // After a frameless call site that leaves a double, or the NaN that says the value is in the
  // realm.
  void numberReturned(int pc) {}

  void jump(int pc, int target) {
    branch(pc, target);
  }

  // At the coarse level some jumps to the same pc or before are a loop iteration. A loop
  // iteration takes a step with the position after the jump.
  boolean loopsBack(int pc, int target) {
    return !plan.exact && target <= pc && plan.loopHeads.get(target);
  }

  abstract void loopStep(int pc);

  // A native jump that is taken.
  void branch(int pc, int target) {
    if (loopsBack(pc, target)) loopStep(pc);
    out.goto_(labels[target]);
  }

  // Push the boxed value of an unboxed register in an exact state.
  void constantOrLocal(int r, int s) {
    switch (s) {
      case D -> BOX.emit(out.dload(slot[r]));
      case B ->
          out.iload(slot[r])
              .invokestatic(CD_Boolean, "valueOf", MethodTypeDesc.of(CD_Boolean, CD_boolean));
      case E -> out.getstatic(SUPPORT, "EMPTY", CD_Object);
      case U -> out.getstatic(SUPPORT, "UNDEFINED_VALUE", CD_Object);
      // Untouched since entry: a frameless call still has it as an argument, if anywhere.
      case INIT -> initialValue(r);
      default -> throw new AssertionError("Inexact state");
    }
  }

  void loadObject(int r, int s) {
    if (storage[r] == 0) out.aload(2).loadConstant(r).aaload();
    else if (storage[r] == LOCAL && unset(r, s)) entryValue(r, s);
    else if (storage[r] == LOCAL) out.aload(slot[r]);
    else constantOrLocal(r, s);
  }

  // What a register holds if no path changed it since entry, or if it is known to be
  // uninitialized. This does not read a local that can be unset.
  void entryValue(int r, int s) {
    if (s == E || r >= body.base + body.arity && r < body.registers)
      out.getstatic(SUPPORT, "EMPTY", CD_Object);
    else out.aconst_null();
  }

  // A boxed register, from the frame or an object local.
  private void loadBoxed(int r) {
    if (storage[r] == LOCAL) out.aload(slot[r]);
    else out.aload(2).loadConstant(r).aaload();
  }

  void loadDouble(int r) {
    if (storage[r] == D) out.dload(slot[r]);
    else {
      loadBoxed(r);
      out.checkcast(CD_Double)
          .invokevirtual(CD_Double, "doubleValue", MethodTypeDesc.of(CD_double));
    }
  }

  private void loadBoolean(int r) {
    if (storage[r] == B) out.iload(slot[r]);
    else {
      loadBoxed(r);
      out.checkcast(CD_Boolean)
          .invokevirtual(CD_Boolean, "booleanValue", MethodTypeDesc.of(CD_boolean));
    }
  }

  void storeObject(int r) {
    if (storage[r] == LOCAL) out.astore(slot[r]);
    else if (storage[r] != 0) throw new AssertionError("Boxed value in unboxed register");
    else out.astore(tempO).aload(2).loadConstant(r).aload(tempO).aastore();
  }

  void storeDouble(int r) {
    if (storage[r] == D) out.dstore(slot[r]);
    else if (storage[r] == 0 || storage[r] == LOCAL) {
      BOX.emit(out);
      storeObject(r);
    } else throw new AssertionError("Number in boolean register");
  }

  private void storeBoolean(int r) {
    if (storage[r] == B) out.istore(slot[r]);
    else if (storage[r] == 0 || storage[r] == LOCAL) {
      out.invokestatic(CD_Boolean, "valueOf", MethodTypeDesc.of(CD_Boolean, CD_boolean));
      storeObject(r);
    } else throw new AssertionError("Boolean in number register");
  }

  // Record a constant write. Unboxed registers rematerialize it when the frame needs it.
  private void storeConstant(int r, int s) {
    if (storage[r] == LOCAL) {
      constantOrLocal(r, s);
      out.astore(slot[r]);
      return;
    }
    if (storage[r] != 0) return;
    out.aload(2).loadConstant(r);
    constantOrLocal(r, s);
    out.aastore();
  }

  // Copy a register in any exact or boxed state.
  private void copy(int from, int to, int s) {
    int v = Body.copy(s);
    if (storage[to] != 0 && storage[to] != LOCAL && (v == E || v == U)) return;
    if (storage[to] == D) {
      loadDouble(from);
      out.dstore(slot[to]);
    } else if (storage[to] == B) {
      loadBoolean(from);
      out.istore(slot[to]);
    } else {
      loadObject(from, s);
      storeObject(to);
    }
  }

  // A read through the property site. The realm and the activation are on the stack. Leaves the
  // value, or leaves DECLINED and takes no step.
  void readSite(int pc) {
    var i = body.ops.get(pc);
    int[] st = flow.state(pc);
    loadObject(i.left(), st[i.left()]);
    ClassDesc key = key(i.data(), st);
    out.loadConstant(pc)
        .invokedynamic(
            DynamicCallSiteDesc.of(
                LINK,
                (key == CD_String
                        ? body.methodRead(pc) ? SiteKind.METHOD : SiteKind.NAMED
                        : key == CD_double ? SiteKind.INDEX : SiteKind.COMPUTED)
                    .site(pc),
                MethodTypeDesc.of(CD_Object, REALM, ACTIVATION, CD_Object, key, CD_int)));
  }

  // An assignment through the property site. The realm and the activation are on the stack.
  // Leaves true, or leaves false and takes no step.
  void writeSite(int pc) {
    var i = body.ops.get(pc);
    int[] st = flow.state(pc);
    loadObject(i.left(), st[i.left()]);
    ClassDesc key = key(i.data(), st);
    loadObject(i.right(), st[i.right()]);
    out.loadConstant(pc)
        .invokedynamic(
            DynamicCallSiteDesc.of(
                LINK,
                (key == CD_String
                        ? SiteKind.ASSIGN
                        : key == CD_double ? SiteKind.PUT_INDEX : SiteKind.ASSIGN_AT)
                    .site(pc),
                MethodTypeDesc.of(
                    CD_boolean, REALM, ACTIVATION, CD_Object, key, CD_Object, CD_int)));
  }

  void nativeOp(int pc) {
    var i = body.ops.get(pc);
    int[] st = flow.state(pc);
    int a = i.left(), b = i.right(), d = i.dest();
    int kind = flow.virtual(pc);
    if (kind != 0) {
      if (kind == Virtualization.V_FIELD_DEFINE) copy(b, flow.field(pc), st[b]);
      else if (kind == Virtualization.V_FIELD_READ) copy(flow.field(pc), d, st[flow.field(pc)]);
      return;
    }
    // A loose equality records its position only on the path that can run guest code.
    if (flow.impure(pc) && !flow.looseEquality(pc, st)) setPc(pc + 1);
    switch (i.op()) {
      case LOCALS -> {
        if (b != 0) for (int r = d; r < b; r++) storeConstant(r, U);
      }
      case RESET_LOCALS -> {
        for (int r = a; r < b; r++) storeConstant(r, E);
      }
      case VALUE -> {
        switch (i.data()) {
          case Double x -> {
            out.loadConstant(x);
            storeDouble(d);
          }
          case String s -> {
            out.ldc(s);
            storeObject(d);
          }
          case Boolean x -> {
            out.getstatic(CD_Boolean, x ? "TRUE" : "FALSE", CD_Boolean);
            storeObject(d);
          }
          case null -> {
            out.aconst_null();
            storeObject(d);
          }
          default -> storeConstant(d, U);
        }
      }
      case MOVE -> copy(a, d, st[a]);
      case READ_LOCAL -> {
        if (maybeEmpty(st[a])) {
          Label ok = out.newLabel();
          loadObject(a, st[a]);
          out.getstatic(SUPPORT, "EMPTY", CD_Object).if_acmpne(ok).ldc(String.valueOf(i.data()));
          UNINITIALIZED.emit(out);
          out.labelBinding(ok);
          if (st[a] == E) {
            thrown();
            return;
          }
        }
        copy(a, d, st[a] & ~E);
      }
      case WRITE_LOCAL -> {
        if (maybeEmpty(st[d])) {
          Label ok = out.newLabel();
          loadObject(d, st[d]);
          out.getstatic(SUPPORT, "EMPTY", CD_Object).if_acmpne(ok).ldc(String.valueOf(i.data()));
          UNINITIALIZED.emit(out);
          out.labelBinding(ok);
        }
        if (b != 0 || st[d] == E) {
          out.ldc(String.valueOf(i.data()));
          CONSTANT.emit(out);
          thrown();
          return;
        }
        copy(a, d, st[a]);
      }
      case ADD, LESS, BINARY -> binary(pc);
      case UPDATE -> {
        loadDouble(a);
        out.dup2().dstore(tempD);
        storeDouble(b);
        out.dload(tempD).dconst_1();
        if (i.data() == Operator.INCREMENT) out.dadd();
        else out.dsub();
        storeDouble(d);
      }
      case UNARY -> {
        if (i.data() == Operator.NEGATE) {
          loadDouble(a);
          out.dneg();
          storeDouble(d);
        } else if (i.data() == Operator.TYPEOF) {
          loadObject(a, st[a]);
          TYPE_OF.emit(out);
          storeObject(d);
        } else {
          truth(a, st[a]);
          out.iconst_1().ixor();
          storeBoolean(d);
        }
      }
      case TRUE, FALSE -> {
        truth(a, st[a]);
        if (loopsBack(pc, target(i))) {
          Label stay = out.newLabel();
          if (i.op() == Op.TRUE) out.ifeq(stay);
          else out.ifne(stay);
          branch(pc, target(i));
          out.labelBinding(stay);
        } else if (i.op() == Op.TRUE) out.ifne(labels[target(i)]);
        else out.ifeq(labels[target(i)]);
      }
      case JUMP -> jump(pc, target(i));
      case OPTIONAL, PRESENT -> {
        Label nullish = out.newLabel();
        loadObject(a, st[a]);
        out.astore(tempO).aload(tempO).ifnull(nullish);
        out.aload(tempO).getstatic(SUPPORT, "UNDEFINED_VALUE", CD_Object).if_acmpeq(nullish);
        if (i.op() == Op.OPTIONAL) {
          out.goto_(labels[pc + 1]).labelBinding(nullish);
          if (b == 1) out.getstatic(CD_Boolean, "TRUE", CD_Boolean);
          else out.getstatic(SUPPORT, "UNDEFINED_VALUE", CD_Object);
          storeObject(d);
          branch(pc, target(i));
        } else {
          branch(pc, target(i));
          out.labelBinding(nullish);
        }
      }
      case RETURN -> returnOp(pc, a, st);
      case SAVE_ENV -> {
        out.aload(1);
        ENVIRONMENT.emit(out);
        storeObject(d);
      }
      case LEAVE -> LEAVE_SCOPE.emit(out.aload(1));
      case ENTER -> {}
      case EXIT_LOOP -> {
        out.aload(1);
        loadObject(a, st[a]);
        EXIT_SCOPE.emit(out);
        branch(pc, target(i));
      }
      default -> throw new AssertionError(i);
    }
  }

  // Leave 1 on the stack if the register's value is truthy.
  private void truth(int r, int s) {
    if (s == B) loadBoolean(r);
    else if (s == D) {
      loadDouble(r);
      TRUTH_NUMBER.emit(out);
    } else {
      loadObject(r, s);
      TRUTH.emit(out);
    }
  }

  private void binary(int pc) {
    var i = body.ops.get(pc);
    int[] st = flow.state(pc);
    int a = i.left(), b = i.right(), d = i.dest();
    var op = (Operator) i.data();
    if (flow.nativeBinary(pc, st)) {
      loadDouble(a);
      loadDouble(b);
      if (COMPARISON.contains(op)) {
        Opcode branch =
            switch (op) {
              case LESS -> {
                out.dcmpg();
                yield Opcode.IFLT;
              }
              case LESS_EQUAL -> {
                out.dcmpg();
                yield Opcode.IFLE;
              }
              case GREATER -> {
                out.dcmpl();
                yield Opcode.IFGT;
              }
              case GREATER_EQUAL -> {
                out.dcmpl();
                yield Opcode.IFGE;
              }
              case LOOSE_EQUALS, STRICT_EQUALS -> {
                out.dcmpl();
                yield Opcode.IFEQ;
              }
              default -> {
                out.dcmpl();
                yield Opcode.IFNE;
              }
            };
        out.ifThenElse(branch, t -> t.iconst_1(), f -> f.iconst_0());
        storeBoolean(d);
        return;
      }
      switch (op) {
        case ADD -> out.dadd();
        case SUBTRACT -> out.dsub();
        case MULTIPLY -> out.dmul();
        case DIVIDE -> out.ddiv();
        case REMAINDER -> REMAINDER.emit(out);
        default -> {
          Target target =
              switch (op) {
                case POWER -> POW;
                case AND -> AND;
                case OR -> OR;
                case XOR -> XOR;
                case SHIFT_LEFT -> SHL;
                case SHIFT_RIGHT -> SAR;
                default -> SHR;
              };
          target.emit(out);
        }
      }
      storeDouble(d);
      return;
    }
    if (flow.looseEquality(pc, st)) {
      looseEquality(pc, st);
      if (op == Operator.LOOSE_NOT_EQUALS) out.iconst_1().ixor();
      storeBoolean(d);
      return;
    }
    loadObject(a, st[a]);
    loadObject(b, st[b]);
    if (flow.strictEquality(pc, st)) {
      STRICT_EQUALS.emit(out);
      if (op == Operator.STRICT_NOT_EQUALS) out.iconst_1().ixor();
      storeBoolean(d);
      return;
    }
    operator(op).emit(out);
    if (!flow.speculated(pc, st)) {
      storeObject(d);
      return;
    }
    speculatedResult(pc);
  }

  // Leaves 1 on the stack if the operands are loosely equal. Most comparisons cannot run guest
  // code, so the Activation and the position are only made when one must convert an object.
  private void looseEquality(int pc, int[] st) {
    var i = body.ops.get(pc);
    int a = i.left(), b = i.right();
    int other = flow.nullishComparand(pc, st);
    if (other >= 0) {
      int s = st[other];
      if (s == U) out.iconst_1();
      else if ((s & ~(D | B)) == 0) out.iconst_0();
      else {
        loadObject(other, s);
        NULLISH.emit(out);
      }
      return;
    }
    loadObject(a, st[a]);
    loadObject(b, st[b]);
    LOOSE_EQUALITY.emit(out);
    Label done = out.newLabel();
    out.dup().iconst_2().if_icmpne(done).pop();
    setPc(pc + 1);
    loadObject(a, st[a]);
    loadObject(b, st[b]);
    LOOSE_EQUALS.emit(out);
    out.labelBinding(done);
  }

  // Pushes the key of a property site and returns its type. A number key goes as a double, so
  // the site does not box it.
  ClassDesc key(Object data, int[] st) {
    if (data instanceof String name) {
      out.ldc(name);
      return CD_String;
    }
    int r = (Integer) data;
    if (st[r] == D) {
      loadDouble(r);
      return CD_double;
    }
    loadObject(r, st[r]);
    return CD_Object;
  }

  // Leaves the callee's result on the stack, or SUSPENDED, or DECLINED before anything happened.
  // A call that wants a number gets a double instead, which a frameless caller checks itself.
  @SuppressWarnings("unchecked")
  void framelessCall(int pc) {
    var i = body.ops.get(pc);
    int[] st = flow.state(pc);
    var args = (List<Integer>) i.data();
    loadObject(i.left(), st[i.left()]);
    callContext(pc);
    if (i.right() >= 0) loadObject(i.right(), st[i.right()]);
    else out.getstatic(SUPPORT, "UNDEFINED_VALUE", CD_Object);
    var types =
        new ArrayList<>(List.of(CD_Object, REALM, ACTIVATION, CD_int, CD_int, CD_int, CD_Object));
    // Numbers go as they are. The site boxes them for a callee that wants them boxed.
    for (int r : args) {
      if (st[r] == D) loadDouble(r);
      else loadObject(r, st[r]);
      types.add(st[r] == D ? CD_double : CD_Object);
    }
    int d = i.dest();
    boolean tail = tailCall(pc);
    boolean number = tail ? entryResult() == CD_double : flow.speculated(pc, st) && storage[d] == D;
    if (tail) tailCallLine(pc, true);
    out.invokedynamic(
        DynamicCallSiteDesc.of(
            LINK_FRAMELESS,
            tail ? "tail" : i.op() == Op.CONSTRUCT ? "construct" : "call",
            MethodTypeDesc.of(number ? CD_double : CD_Object, types)));
    if (tail) tailCallLine(pc, false);
    if (number) numberReturned(pc);
  }
}
