package ie.gaus.rocksteady.internal.objects;

/**
 * How far the object and name caches go before they give up on a case that will not pay off. The
 * callback shortcuts keep their thresholds in {@code CallbackShortcuts}, beside the measurements
 * that justify each one.
 */
public final class CachePolicy {
  private CachePolicy() {}

  // Own keys a shape may hold. An object with more is being used as a dictionary and keeps its
  // properties in a hash table, which also bounds the depth of the shape tree.
  static final int SHAPE_KEYS = 48;

  // Distinct keys added to objects of one shape. Beyond this the next object stops sharing
  // shapes, so arbitrary keys cannot grow the tree without bound.
  static final int SHAPE_TRANSITIONS = 64;

  // Misses in a row before a global name site stops caching. A scope made afresh on every pass
  // through a loop never hits, while a function's own scope, new on every call, then hits for the
  // rest of the call.
  public static final int NAME_MISSES = 8;
}
