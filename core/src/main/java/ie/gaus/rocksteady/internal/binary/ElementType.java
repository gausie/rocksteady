package ie.gaus.rocksteady.internal.binary;

import static ie.gaus.rocksteady.internal.runtime.Values.boxedNumber;
import static ie.gaus.rocksteady.internal.runtime.Values.number;
import static ie.gaus.rocksteady.internal.runtime.Values.numericPrimitive;

import ie.gaus.rocksteady.internal.builtins.BigInt;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import java.math.BigInteger;
import java.nio.ByteBuffer;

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
