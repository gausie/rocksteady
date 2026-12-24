package ie.gaus.rocksteady.internal.compiler;

import java.util.Arrays;

/**
 * The bracket groups that a lookahead scanned: the offset of the opening token maps to the end of
 * the closing token and to the nesting below the group. A map with open addressing, because a large
 * source has one entry for each group.
 */
final class GroupEnds {
  private int[] keys;
  private long[] values;
  private int size;

  GroupEnds(int sourceLength) {
    // A group has at least two characters, so most sources need no growth from this size.
    int capacity = Integer.highestOneBit(Math.max(16, sourceLength / 32)) * 2;
    keys = new int[capacity];
    values = new long[capacity];
    Arrays.fill(keys, -1);
  }

  static int end(long value) {
    return (int) value;
  }

  static int nesting(long value) {
    return (int) (value >>> 32);
  }

  /** The value for the offset, or -1 if the map has none. */
  long get(int offset) {
    int mask = keys.length - 1;
    for (int slot = mix(offset) & mask; ; slot = (slot + 1) & mask) {
      int key = keys[slot];
      if (key == offset) return values[slot];
      if (key < 0) return -1;
    }
  }

  void put(int offset, int end, int nesting) {
    if (2 * (size + 1) > keys.length) grow();
    long value = (long) nesting << 32 | end;
    int mask = keys.length - 1;
    for (int slot = mix(offset) & mask; ; slot = (slot + 1) & mask) {
      if (keys[slot] == offset) {
        values[slot] = value;
        return;
      }
      if (keys[slot] < 0) {
        keys[slot] = offset;
        values[slot] = value;
        size++;
        return;
      }
    }
  }

  private void grow() {
    int[] oldKeys = keys;
    long[] oldValues = values;
    keys = new int[oldKeys.length * 2];
    values = new long[oldKeys.length * 2];
    Arrays.fill(keys, -1);
    size = 0;
    for (int i = 0; i < oldKeys.length; i++)
      if (oldKeys[i] >= 0) put(oldKeys[i], end(oldValues[i]), nesting(oldValues[i]));
  }

  // Offsets of nearby groups differ in their low bits only.
  private static int mix(int offset) {
    int h = offset * 0x9E3779B1;
    return h ^ h >>> 16;
  }
}
