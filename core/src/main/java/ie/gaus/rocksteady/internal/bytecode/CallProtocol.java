package ie.gaus.rocksteady.internal.bytecode;

import static ie.gaus.rocksteady.internal.bytecode.BytecodeLinkage.Optimized.ACTIVATION;
import static ie.gaus.rocksteady.internal.bytecode.BytecodeLinkage.Optimized.CLOSURE;
import static ie.gaus.rocksteady.internal.bytecode.BytecodeLinkage.Optimized.CODE;
import static ie.gaus.rocksteady.internal.bytecode.BytecodeLinkage.REALM;
import static java.lang.constant.ConstantDescs.CD_Object;
import static java.lang.constant.ConstantDescs.CD_double;
import static java.lang.constant.ConstantDescs.CD_int;

import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collections;
import java.util.List;

/// The protocol of a call without a frame. The emitter of the entries, the call sites and the code
/// cache must agree on it. Thus it is in one place: the parameters in front of the arguments, the
/// names and types of the entries, and the header of a cached optimized class.
final class CallProtocol {
  private CallProtocol() {}

  // The call site passes the depth and nesting this call has as its own. What the hot path uses
  // most comes first, where a load of it takes one byte. After the entry reads the caller's pc,
  // the call's Activation replaces it.
  static final int F_CALLEE = 0,
      F_REALM = 1,
      F_CALLER = 2,
      F_PC = 3,
      F_DEPTH = 4,
      F_NESTING = 5,
      F_RECEIVER = 6;

  // Parameters of a frameless call site before the arguments: the function, the realm, the
  // caller, its pc, depth and nesting, and the receiver.
  static final int PREFIX = 7;

  // An entry takes its code after the prefix of the site, and then the arguments.
  static final int F_CODE = PREFIX, F_ARGS = PREFIX + 1;

  static final String FRAMELESS_NAME = "call";
  static final String TYPED_NAME = "callTyped";
  // Each part of an entry after the first is a method with this after the name of the entry.
  static final String PART_MARK = "$part";
  // A method that holds cold paths of a frameless entry has this in its name. The names of the
  // cold paths of the typed entry also start with TYPED_STUB.
  static final String COLD_MARK = "$cold";
  // The cold paths of the typed entry are methods whose names start with this.
  static final String TYPED_STUB = "typed$";

  // The types of the parameters of an entry before the arguments.
  private static final List<ClassDesc> ENTRY_PREFIX =
      List.of(CLOSURE, REALM, ACTIVATION, CD_int, CD_int, CD_int, CD_Object, CODE);

  static MethodTypeDesc framelessType(int arity) {
    var types = new ArrayList<>(ENTRY_PREFIX);
    types.addAll(Collections.nCopies(arity, CD_Object));
    return MethodTypeDesc.of(CD_Object, types);
  }

  // The frameless entry of a body that collects its arguments takes them in one array.
  static MethodTypeDesc collectingType() {
    var types = new ArrayList<>(ENTRY_PREFIX);
    types.add(CD_Object.arrayType());
    return MethodTypeDesc.of(CD_Object, types);
  }

  // The typed entry takes the parameters in doubles as doubles, and returns a double if number is
  // set.
  static MethodTypeDesc typedType(int arity, int doubles, boolean number) {
    var types = new ArrayList<>(ENTRY_PREFIX);
    for (int k = 0; k < arity; k++) types.add((doubles & 1 << k) != 0 ? CD_double : CD_Object);
    return MethodTypeDesc.of(number ? CD_double : CD_Object, types);
  }

  static String partName(boolean typed, int k) {
    return (typed ? TYPED_NAME : FRAMELESS_NAME) + PART_MARK + k;
  }

  /// What the code cache keeps with an optimized class, so that a hit can find the entries of the
  /// class without the analysis.
  ///
  /// @param arity the number of parameters of the frameless entry, or -1 if there is none
  /// @param typed 0 if there is no typed entry, 1 if it returns an object, 2 if it returns a double
  /// @param returnsFrameless whether the frameless entry can return without a frame
  /// @param split whether the framed entry is split
  /// @param typedDoubles the parameters of the typed entry that are doubles
  /// @param collects whether the frameless entry collects its arguments
  /// @param resumes the instructions where the framed entry can resume
  record ClassHeader(
      int arity,
      int typed,
      boolean returnsFrameless,
      boolean split,
      int typedDoubles,
      boolean collects,
      BitSet resumes) {
    // The header holds, in this sequence: one more than the arity (or 0); the typed byte; the flags
    // (1 if the entry can return without a frame, 2 if the framed entry is split); the length of
    // the resumes; the doubles of the typed entry; whether the frameless entry collects its
    // arguments; the resumes. Then the class follows.
    private static final int SIZE = 12;

    MethodTypeDesc framelessType() {
      return collects ? collectingType() : CallProtocol.framelessType(arity);
    }

    MethodTypeDesc typedType() {
      return CallProtocol.typedType(arity, typedDoubles, typed == 2);
    }

    byte[] encode(byte[] classBytes) {
      byte[] entries = resumes.toByteArray();
      return ByteBuffer.allocate(SIZE + entries.length + classBytes.length)
          .put((byte) (arity + 1))
          .put((byte) typed)
          .put((byte) ((returnsFrameless ? 1 : 0) | (split ? 2 : 0)))
          .putInt(entries.length)
          .putInt(typedDoubles)
          .put((byte) (collects ? 1 : 0))
          .put(entries)
          .put(classBytes)
          .array();
    }

    static ClassHeader decode(byte[] payload) {
      var data = ByteBuffer.wrap(payload);
      int end = SIZE + data.getInt(3);
      return new ClassHeader(
          payload[0] - 1,
          payload[1],
          (payload[2] & 1) != 0,
          (payload[2] & 2) != 0,
          data.getInt(7),
          payload[11] != 0,
          BitSet.valueOf(Arrays.copyOfRange(payload, SIZE, end)));
    }

    // The class that follows the header in a payload.
    static byte[] classBytes(byte[] payload) {
      int end = SIZE + ByteBuffer.wrap(payload).getInt(3);
      return Arrays.copyOfRange(payload, end, payload.length);
    }
  }
}
