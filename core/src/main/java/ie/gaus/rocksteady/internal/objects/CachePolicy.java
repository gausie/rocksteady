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

  // Distinct first keys of the objects of one root. The roots serve every realm of the process,
  // so their first keys grow with the number of object kinds in all loaded code. Esprima alone
  // needs more than 64, and with that limit its parser context became a dictionary. A weak
  // reference for each key costs little memory.
  static final int ROOT_TRANSITIONS = 4096;

  // Shapes a property site keeps. Splay and Richards read one key from 2 to 4 shapes at a site.
  // More entries make each miss slower to find, and a site with more shapes is rare.
  public static final int SITE_ENTRIES = 4;

  // Misses after which a full property site stops to learn entries. Esprima reads, and Acorn
  // writes, the type of syntax nodes of more than 4 shapes at a few sites. These sites missed
  // 43,000 and 26,000 times in each run, and each miss made 5 objects. A site that changes its
  // shapes only a few times, as code that starts a new phase does, stays below this count.
  static final int SITE_EVICTIONS = 64;

  // Entries by prototype that a property site keeps for one shape and key, as a table with one
  // entry in each place. It must be a power of 2. RayTrace makes the objects of 14 classes with
  // one constructor that reads a method from the prototype of each class. An entry whose place is
  // full goes in the next free place. With a limit of 4 places, 2 of 12 prototypes replaced each
  // other on each pass in some runs, when more than 4 prototypes had places next to each other.
  static final int SITE_PROTOTYPES = 32;

  // The largest method, in bytes of bytecode, that C2 copies into a hot call site. This is the
  // default of the HotSpot flag FreqInlineSize. The method of a site that C2 must copy is at most
  // this size. The method that does the other cases of a site is larger, so that C2 compiles it one
  // time and calls it. A test on the 4-core VM copied the full site code into each site. This gave
  // 2 to 3 times the C2 time and 2 to 4 times the instruction cache misses. If a host changes the
  // flag, the code stays correct and only the speed changes.
  static final int INLINE_BYTES = 325;

  // Times a read site selects a different site method for a different kind of receiver, and a
  // write site for a different kind of entry. Each selection makes C2 compile the callers of the
  // site again. A site that changes more often has mixed receivers, and it keeps its last method,
  // which sends the other kinds to the search.
  static final int SITE_SELECTIONS = 3;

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
