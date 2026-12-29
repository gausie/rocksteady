package ie.gaus.rocksteady.internal.runtime;

/// A JavaScript string that `+` made and that no code has read as a [String] yet.
///
/// A loop such as `s += c` copies all of `s` at each step if each result is a [String]. A rope
/// keeps the characters in a [StringBuilder] that the next `+` can extend, so a loop copies each
/// character a small number of times. The first use that needs a [String] makes one and keeps it.
///
/// A rope has one of two forms:
///
/// - Two parts, `left` and `right`. Each part is a [String] or a rope in the buffer form. `+` makes
///   this form when no buffer exists, so that a single concatenation copies each character one
///   time, as [String#concat(String)] does.
/// - A buffer: the first `length` characters of `buffer`. The engine only appends to a buffer, so
///   these characters never change. Many ropes can share one buffer. Only the rope whose length is
///   the length of the buffer can append to it.
///
/// A part is never a rope in the two-part form. Thus [#toString()] needs no recursion and no stack,
/// for all ropes.
///
/// Ropes are values of one realm, and a realm runs on one thread at a time, so a rope has no locks.
public final class Rope implements CharSequence {
  private final int length;
  // The buffer form. Null in the two-part form.
  private final StringBuilder buffer;
  // The two-part form. Null in the buffer form, and null after toString keeps the flat value.
  private Object left, right;
  private String flat;

  private Rope(Object left, Object right, int length) {
    this.left = left;
    this.right = right;
    this.length = length;
    this.buffer = null;
  }

  private Rope(StringBuilder buffer) {
    this.buffer = buffer;
    this.length = buffer.length();
  }

  /// The concatenation of two strings. Each operand is a [String] or a rope. The result is a
  /// [String] if it is shorter than [Limits#ROPE_LENGTH].
  ///
  /// @param x the left string
  /// @param y the right string
  /// @return the result of `x + y`
  public static Object concat(Object x, Object y) {
    long sum = (long) ((CharSequence) x).length() + ((CharSequence) y).length();
    // A rope makes a long string cheap to make, so the script can catch a result that is too long.
    if (sum > Integer.MAX_VALUE - 16)
      throw new GuestException("RangeError", "Invalid string length");
    int total = (int) sum;
    if (x instanceof Rope rope) {
      StringBuilder b = rope.buffer;
      // Only the newest rope on a buffer can append to it. Other ropes on the same buffer keep
      // their characters, because the characters before their length do not change.
      if (b != null && b.length() == rope.length) return new Rope(append(b, y));
      // Here x is a two-part rope, or a rope that does not own the end of its buffer. This
      // second concatenation makes a new buffer with space to append more.
      return new Rope(append(append(new StringBuilder(capacity(total)), x), y));
    }
    if (y instanceof Rope rope) {
      // A rope on the right is part of a prepend. A copy of it costs the same as a String
      // concatenation does, so keep it flat.
      if (rope.buffer == null) y = rope.toString();
      return new Rope(x, y, total);
    }
    if (total < Limits.ROPE_LENGTH) return ((String) x).concat((String) y);
    return new Rope(x, y, total);
  }

  private static int capacity(int length) {
    // Space for one more half again keeps the number of buffer copies small in a loop, and keeps
    // the unused space small for one concatenation.
    long size = length + (length >> 1) + 16L;
    return (int) Math.min(size, Integer.MAX_VALUE - 16);
  }

  private static StringBuilder append(StringBuilder b, Object part) {
    if (part instanceof String s) return b.append(s);
    Rope rope = (Rope) part;
    if (rope.flat != null) return b.append(rope.flat);
    if (rope.buffer != null) {
      if (rope.buffer == b) return b.append(rope.toString());
      return b.append(rope.buffer, 0, rope.length);
    }
    append(b, rope.left);
    return append(b, rope.right);
  }

  /// The characters of this string as a [String]. The rope keeps the result.
  ///
  /// @return the flat string
  @Override
  public String toString() {
    String s = flat;
    if (s != null) return s;
    if (buffer != null) {
      s = buffer.length() == length ? buffer.toString() : buffer.substring(0, length);
    } else {
      if (left instanceof String a && right instanceof String b) s = a.concat(b);
      else s = append(new StringBuilder(length), this).toString();
      left = right = null;
    }
    flat = s;
    return s;
  }

  /// The number of UTF-16 code units. It does not make a flat string.
  ///
  /// @return the length
  @Override
  public int length() {
    return length;
  }

  @Override
  public char charAt(int index) {
    return toString().charAt(index);
  }

  @Override
  public CharSequence subSequence(int start, int end) {
    return toString().substring(start, end);
  }

  /// True if the other object is a string value with the same characters.
  ///
  /// @param other the other object
  /// @return true for the same characters
  @Override
  public boolean equals(Object other) {
    return other instanceof CharSequence c
        && (other instanceof String || other instanceof Rope)
        && c.length() == length
        && toString().equals(c.toString());
  }

  @Override
  public int hashCode() {
    return toString().hashCode();
  }
}
