package ie.gaus.rocksteady.internal.binary;

import static ie.gaus.rocksteady.internal.runtime.Values.boxedNumber;
import static ie.gaus.rocksteady.internal.runtime.Values.number;
import static ie.gaus.rocksteady.internal.runtime.Values.numericPrimitive;

import ie.gaus.rocksteady.internal.builtins.BigInt;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

enum ElementType {
  Int8(1),
  Uint8(1),
  Uint8Clamped(1),
  Int16(2),
  Uint16(2),
  Int32(4),
  Uint32(4),
  Float16(2),
  Float32(4),
  Float64(8),
  BigInt64(8),
  BigUint64(8);
  final int bytes;

  ElementType(int bytes) {
    this.bytes = bytes;
  }

  // Views of the bytes in the native order, which ByteBuffer access uses for elements too.
  private static final VarHandle SHORT = view(short[].class),
      INT = view(int[].class),
      FLOAT = view(float[].class),
      DOUBLE = view(double[].class);

  private static VarHandle view(Class<?> type) {
    return MethodHandles.byteArrayViewVarHandle(type, ByteOrder.nativeOrder());
  }

  boolean big() {
    return this == BigInt64 || this == BigUint64;
  }

  Object load(ByteBuffer data, int i) {
    if (big()) {
      long x = data.getLong(i);
      BigInteger v = BigInteger.valueOf(x);
      return this == BigUint64 && x < 0 ? v.add(BigInteger.ONE.shiftLeft(64)) : v;
    }
    return boxedNumber(
        switch (this) {
          case Int8 -> data.get(i);
          case Uint8, Uint8Clamped -> Byte.toUnsignedInt(data.get(i));
          case Int16 -> data.getShort(i);
          case Uint16 -> Short.toUnsignedInt(data.getShort(i));
          case Int32 -> data.getInt(i);
          case Uint32 -> Integer.toUnsignedLong(data.getInt(i));
          case Float16 -> Float.float16ToFloat(data.getShort(i));
          case Float32 -> data.getFloat(i);
          case Float64 -> data.getDouble(i);
          default -> throw new AssertionError();
        });
  }

  // The number at a byte position that the caller checked, for a kind that is not big. Element
  // access in loops uses this, so it reads the array without a ByteBuffer.
  double element(byte[] data, int i) {
    return switch (this) {
      case Int8 -> data[i];
      case Uint8, Uint8Clamped -> data[i] & 0xff;
      case Int16 -> (short) SHORT.get(data, i);
      case Uint16 -> Short.toUnsignedInt((short) SHORT.get(data, i));
      case Int32 -> (int) INT.get(data, i);
      case Uint32 -> Integer.toUnsignedLong((int) INT.get(data, i));
      case Float16 -> Float.float16ToFloat((short) SHORT.get(data, i));
      case Float32 -> (float) FLOAT.get(data, i);
      case Float64 -> (double) DOUBLE.get(data, i);
      default -> throw new AssertionError(this);
    };
  }

  // Writes a number as encode and store do, for a kind that is not big.
  void element(byte[] data, int i, double n) {
    switch (this) {
      case Int8, Uint8 -> data[i] = (byte) RuntimeRealm.int32(n);
      case Uint8Clamped -> data[i] = (byte) (long) Math.rint(Math.clamp(n, 0, 255));
      case Int16, Uint16 -> SHORT.set(data, i, (short) RuntimeRealm.int32(n));
      case Int32, Uint32 -> INT.set(data, i, RuntimeRealm.int32(n));
      case Float16 -> SHORT.set(data, i, Float.floatToFloat16((float) RuntimeRealm.half(n)));
      case Float32 -> FLOAT.set(data, i, (float) n);
      case Float64 -> DOUBLE.set(data, i, n);
      default -> throw new AssertionError(this);
    }
  }

  long encode(Object v) {
    if (big()) return BigInt.from(numericPrimitive(v), false).longValue();
    double n = number(v);
    return switch (this) {
      case Uint8Clamped -> (long) Math.rint(Math.clamp(n, 0, 255));
      case Float16 -> Float.floatToFloat16((float) RuntimeRealm.half(n));
      case Float32 -> Float.floatToRawIntBits((float) n);
      case Float64 -> Double.doubleToRawLongBits(n);
      default -> RuntimeRealm.int32(n);
    };
  }

  void store(ByteBuffer data, int i, long bits) {
    switch (bytes) {
      case 1 -> data.put(i, (byte) bits);
      case 2 -> data.putShort(i, (short) bits);
      case 4 -> data.putInt(i, (int) bits);
      case 8 -> data.putLong(i, bits);
    }
  }
}
