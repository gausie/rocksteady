package ie.gaus.rocksteady.internal.runtime;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.runtime.Values.EMPTY;
import static ie.gaus.rocksteady.internal.runtime.Values.number;
import static ie.gaus.rocksteady.internal.runtime.Values.numericPrimitive;
import static ie.gaus.rocksteady.internal.runtime.Values.string;
import static ie.gaus.rocksteady.internal.runtime.Values.truth;
import static ie.gaus.rocksteady.internal.runtime.Values.typeOf;

import ie.gaus.rocksteady.internal.ir.Instructions.Instruction;
import ie.gaus.rocksteady.internal.ir.Operator;
import java.math.BigInteger;
import java.util.Arrays;

/// The instructions that move and compute values in registers: constants, local variables, `typeof`
/// of a name and the operators that have no specialized helper.
///
/// Generated code calls the `opNAME` method of an instruction through the target that
/// `BytecodeLinkage.operation` gives. Baseline code calls it for each instruction, and optimized
/// code for each instruction that it does not specialize. Each method takes the step of its
/// instruction with [RuntimeRealm#next]. The methods are static and take the realm first, so that a
/// call has the same size as a call of a realm method, and the JIT inlines the same methods.
public final class ValueOps {
  private ValueOps() {}

  public static void opVALUE(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    var d = i.dest();
    var data = i.data();
    var r = f.regs;
    r[d] = data;
  }

  public static void opMOVE(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    var a = i.left();
    var d = i.dest();
    var r = f.regs;
    r[d] = r[a];
  }

  public static void opLOCALS(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    if (i.right() != 0) Arrays.fill(f.regs, i.dest(), i.right(), UNDEFINED);
  }

  public static void opRESET_LOCALS(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    Arrays.fill(f.regs, i.left(), i.right(), EMPTY);
  }

  public static void opREAD_LOCAL(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    f.regs[i.dest()] = localValue(f, i);
  }

  private static Object localValue(Frame f, Instruction i) {
    Object value = f.regs[i.left()];
    if (value == EMPTY)
      throw new GuestException(
          "ReferenceError", "Uninitialized " + i.data(), GuestException.Origin.UNINITIALIZED);
    return value;
  }

  public static void opWRITE_LOCAL(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    var a = i.left();
    var b = i.right();
    var d = i.dest();
    var data = i.data();
    var r = f.regs;

    if (r[d] == EMPTY)
      throw new GuestException(
          "ReferenceError", "Uninitialized " + data, GuestException.Origin.UNINITIALIZED);
    if (b != 0) throw new GuestException("TypeError", "Assignment to constant " + data);
    r[d] = r[a];
  }

  public static void opTYPE_NAME(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    var d = i.dest();
    var data = i.data();
    var r = f.regs;

    if (i.right() != 0) {
      r[d] = typeOf(localValue(f, i));
      return;
    }
    BindingCell cell = f.env.find((String) data);
    r[d] = typeOf(cell == null ? realm.read(realm.globalObject, data) : cell.get());
  }

  public static void opADD(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    var a = i.left();
    var b = i.right();
    var d = i.dest();
    var r = f.regs;

    if (r[a] instanceof Double left && r[b] instanceof Double right)
      r[d] = Values.boxedNumber(left + right);
    else r[d] = Operators.add(r[a], r[b]);
  }

  public static void opLESS(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    var a = i.left();
    var b = i.right();
    var d = i.dest();
    var r = f.regs;

    if (r[a] instanceof Double left && r[b] instanceof Double right) r[d] = left < right;
    else r[d] = Operators.less(r[a], r[b]);
  }

  public static void opBINARY(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    var a = i.left();
    var b = i.right();
    var d = i.dest();
    var data = i.data();
    var r = f.regs;
    r[d] = Operators.binary((Operator) data, r[a], r[b]);
  }

  public static void opUPDATE(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    var a = i.left();
    var b = i.right();
    var d = i.dest();
    var data = i.data();
    var r = f.regs;

    Object primitive = numericPrimitive(r[a]);
    boolean increment = data == Operator.INCREMENT;
    if (primitive instanceof BigInteger n) {
      r[b] = n;
      r[d] = increment ? n.add(BigInteger.ONE) : n.subtract(BigInteger.ONE);
    } else {
      double n = number(primitive);
      r[b] = primitive instanceof Double ? primitive : Values.boxedNumber(n);
      r[d] = Values.boxedNumber(increment ? n + 1 : n - 1);
    }
  }

  public static void opUNARY(RuntimeRealm realm, Frame f) {
    var i = realm.next(f);
    var a = i.left();
    var d = i.dest();
    var data = i.data();
    var r = f.regs;
    r[d] =
        switch ((Operator) data) {
          case BIT_NOT -> Values.bitNot(numericPrimitive(r[a]));
          case NOT -> !truth(r[a]);
          case NEGATE -> Values.negate(numericPrimitive(r[a]));
          case STRING -> string(r[a]);
          case TYPEOF -> typeOf(r[a]);
          case VOID -> UNDEFINED;
          default -> number(r[a]);
        };
  }
}
