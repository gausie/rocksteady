package ie.gaus.rocksteady.internal.binary;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.binary.BinaryData.MAX;
import static ie.gaus.rocksteady.internal.binary.BinaryData.range;
import static ie.gaus.rocksteady.internal.binary.BinaryData.type;
import static ie.gaus.rocksteady.internal.runtime.Values.arg;
import static ie.gaus.rocksteady.internal.runtime.Values.truth;

import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.runtime.Functions.Builtin;
import ie.gaus.rocksteady.internal.runtime.GuestException;
import java.util.*;

final class ByteCodecs {
  private static GuestException malformed() {
    return new GuestException("SyntaxError", "Invalid encoded bytes");
  }

  private static boolean space64(char c) {
    return c == 32 || c == 9 || c == 10 || c == 12 || c == 13;
  }

  static void codecs(BinaryData binary, Builtin ctor, JsObject p) {
    for (String name :
        List.of("fromHex", "fromBase64", "toBase64", "toHex", "setFromHex", "setFromBase64")) {
      boolean hex = name.endsWith("Hex"),
          encode = name.startsWith("to"),
          create = name.startsWith("from");
      binary.r.method(
          create ? ctor : p,
          name,
          encode ? 0 : 1,
          (s, a) -> {
            TypedArray t = null;
            if (!create) {
              if (!(s instanceof TypedArray v) || v.kind != ElementType.Uint8) throw type();
              t = v;
              if (!encode && t.buffer.immutable) throw type();
            }
            if (!encode && !(arg(a, 0) instanceof String)) throw type();
            Object opts = hex ? UNDEFINED : arg(a, encode ? 0 : 1);
            Object alphabet =
                opts == UNDEFINED
                    ? UNDEFINED
                    : binary.r.read(binary.r.requireObject(opts), "alphabet");
            boolean url = "base64url".equals(alphabet);
            if (alphabet != UNDEFINED && !url && !"base64".equals(alphabet)) throw type();
            if (encode) {
              boolean omit =
                  opts != UNDEFINED && truth(binary.r.read((JsObject) opts, "omitPadding"));
              t.check();
              if (t.count() > MAX / 2) throw range();
              byte[] bytes = Arrays.copyOfRange(t.buffer.data(), t.offset, t.offset + t.count());
              if (hex) return HexFormat.of().formatHex(bytes);
              var encoder = url ? Base64.getUrlEncoder() : Base64.getEncoder();
              return (omit ? encoder.withoutPadding() : encoder).encodeToString(bytes);
            }
            Object mode =
                opts == UNDEFINED ? UNDEFINED : binary.r.read((JsObject) opts, "lastChunkHandling");
            if (mode != UNDEFINED
                && !"strict".equals(mode)
                && !"loose".equals(mode)
                && !"stop-before-partial".equals(mode)) throw type();
            if (t != null) t.check();
            String input = (String) a[0];
            if (input.length() > MAX * 2) throw range();
            int capacity = create ? MAX : t.count(), read = 0, written = 0;
            if (!create && t.buffer.immutable) throw type();
            byte[] bytes = create ? new byte[Math.min(input.length(), MAX)] : t.buffer.data();
            int start = create ? 0 : t.offset;
            if (hex) {
              if (input.length() % 2 != 0) throw malformed();
              while (read < input.length() && written < capacity) {
                binary.r.tick();
                char hi = input.charAt(read), lo = input.charAt(read + 1);
                if (!HexFormat.isHexDigit(hi) || !HexFormat.isHexDigit(lo)) throw malformed();
                bytes[start + written++] = (byte) HexFormat.fromHexDigits(input, read, read + 2);
                read += 2;
              }
            } else {
              int bits = 0, digits = 0;
              boolean stop = "stop-before-partial".equals(mode), strict = "strict".equals(mode);
              for (int i = 0; written < capacity; ) {
                binary.r.tick();
                while (i < input.length() && space64(input.charAt(i))) i++;
                boolean end = i == input.length();
                if (end && digits == 0) {
                  read = i;
                  break;
                }
                boolean padding = !end && input.charAt(i) == '=';
                if (padding || end) {
                  if (end && stop) break;
                  if (digits < 2 || end && strict) throw malformed();
                  if (padding) {
                    i++;
                    while (i < input.length() && space64(input.charAt(i))) i++;
                    if (digits == 2) {
                      if (i == input.length() && stop) break;
                      if (i >= input.length() || input.charAt(i++) != '=') throw malformed();
                      while (i < input.length() && space64(input.charAt(i))) i++;
                    }
                    if (i != input.length()) throw malformed();
                  }
                  int unused = digits == 2 ? 4 : 2;
                  if (strict && (bits & ((1 << unused) - 1)) != 0) throw malformed();
                  bits >>>= unused;
                  if (digits == 3) bytes[start + written++] = (byte) (bits >>> 8);
                  bytes[start + written++] = (byte) bits;
                  read = i;
                  break;
                }
                if (digits > capacity - written) break;
                char c = input.charAt(i++);
                int n =
                    c >= 'A' && c <= 'Z'
                        ? c - 'A'
                        : c >= 'a' && c <= 'z'
                            ? c - 'a' + 26
                            : c >= '0' && c <= '9'
                                ? c - '0' + 52
                                : c == (url ? '-' : '+') ? 62 : c == (url ? '_' : '/') ? 63 : -1;
                if (n < 0) throw malformed();
                bits = (bits << 6) | n;
                if (++digits == 4) {
                  bytes[start + written++] = (byte) (bits >>> 16);
                  bytes[start + written++] = (byte) (bits >>> 8);
                  bytes[start + written++] = (byte) bits;
                  bits = digits = 0;
                  read = i;
                }
              }
            }
            if (create) {
              TypedArray result = TypedArrayBuiltins.allocate(binary, ElementType.Uint8, written);
              System.arraycopy(bytes, 0, result.buffer.data(), 0, written);
              return result;
            }
            JsObject result = binary.proto();
            result.write("read", (double) read);
            result.write("written", (double) written);
            return result;
          });
    }
  }
}
