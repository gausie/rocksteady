package ie.gaus.rocksteady.internal.runtime;

/// A test for free JVM stack. The JVM does not tell how much stack a thread has left, so this class
/// uses a known amount and catches the error if the stack overflows.
///
/// The error can only come from descend, which allocates nothing and calls only itself.
/// RuntimeRealm runs the probe when it loads, so the JVM initializes and links the class before any
/// stack is short. Thus the error cannot occur in a class initializer or a bootstrap method. The
/// regexp matcher also catches the error, and its comment tells why that is safe.
public final class StackProbe {
  private StackProbe() {}

  // Each call keeps this many longs live across the next call, so that a compiled frame takes at
  // least 8 bytes for each. An interpreted frame takes more, which only makes the probe stricter.
  private static final int LIVE = 32;
  private static final int CALLS = Limits.STACK_HEADROOM / (LIVE * 8);

  /// Returns true if the thread has at least Limits.STACK_HEADROOM bytes of free stack.
  public static boolean room() {
    try {
      return descend(CALLS, 1) != 0;
    } catch (StackOverflowError e) {
      return false;
    }
  }

  // The result depends on every local, so the JIT keeps all of them in the frame.
  private static long descend(int n, long x) {
    if (n == 0) return x | 1;
    long a0 = x + 1, a1 = a0 * 3, a2 = a1 ^ a0, a3 = a2 + a1, a4 = a3 * 5, a5 = a4 ^ a3;
    long a6 = a5 + a4, a7 = a6 * 7, a8 = a7 ^ a6, a9 = a8 + a7, b0 = a9 * 11, b1 = b0 ^ a9;
    long b2 = b1 + b0, b3 = b2 * 13, b4 = b3 ^ b2, b5 = b4 + b3, b6 = b5 * 17, b7 = b6 ^ b5;
    long b8 = b7 + b6, b9 = b8 * 19, c0 = b9 ^ b8, c1 = c0 + b9, c2 = c1 * 23, c3 = c2 ^ c1;
    long c4 = c3 + c2, c5 = c4 * 29, c6 = c5 ^ c4, c7 = c6 + c5, c8 = c7 * 31, c9 = c8 ^ c7;
    long d0 = c9 + c8, d1 = d0 * 37;
    long r = descend(n - 1, d1);
    return r ^ a0 ^ a1 ^ a2 ^ a3 ^ a4 ^ a5 ^ a6 ^ a7 ^ a8 ^ a9 ^ b0 ^ b1 ^ b2 ^ b3 ^ b4 ^ b5 ^ b6
            ^ b7 ^ b8 ^ b9 ^ c0 ^ c1 ^ c2 ^ c3 ^ c4 ^ c5 ^ c6 ^ c7 ^ c8 ^ c9 ^ d0 ^ d1
        | 1;
  }
}
