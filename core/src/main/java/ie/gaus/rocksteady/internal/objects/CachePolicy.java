package ie.gaus.rocksteady.internal.objects;

/**
 * How far the object and name caches go before they give up on a case that will not pay off. The
 * callback shortcuts keep their thresholds in {@code CallbackShortcuts}, beside the measurements
 * that justify each one.
 */
public final class CachePolicy {
  private CachePolicy() {}

  // Own keys a shape may hold. An object with more is a dictionary and keeps its properties in a
  // hash table, which also bounds the depth of the shape tree. Real programs make objects with
  // nearly 300 fields (the Gameboy emulator) and prototypes with more than 200 methods (Acorn).
  // Shapes share their key arrays and index, so a deep shape costs one key for each add.
  static final int SHAPE_KEYS = 512;

  // Keys a shape finds with a linear scan. A larger shape finds a key through a hash index. A
  // scan of 8 identical references is faster than a hash and an equals call.
  static final int LINEAR_KEYS = 8;

  // Distinct keys added to objects of one shape. Beyond this the next object stops sharing
  // shapes, so arbitrary keys cannot grow the tree without bound.
  static final int SHAPE_TRANSITIONS = 64;

  // Shapes a property site keeps. Splay and Richards read one key from 2 to 4 shapes at a site.
  // More entries make each miss slower to find, and a site with more shapes is rare.
  static final int SITE_ENTRIES = 4;

  // Prototypes a site entry checks on the way to the holder, or to the end of the chain. An
  // instance of a class 2 levels below Object reaches Object.prototype in 3 steps.
  static final int PROTOTYPE_HOPS = 4;

  // Prototype chains that the realm proves to have no enumerable key, for for-in loops. Acorn and
  // Esprima walk syntax trees whose nodes and arrays have 2 or 3 different chains.
  public static final int QUIET_CHAINS = 4;

  // Misses in a row before a global name site stops caching. A scope made afresh on every pass
  // through a loop never hits, while a function's own scope, new on every call, then hits for the
  // rest of the call.
  public static final int NAME_MISSES = 8;
}
