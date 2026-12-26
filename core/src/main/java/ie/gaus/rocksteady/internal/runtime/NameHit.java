package ie.gaus.rocksteady.internal.runtime;

/// A cached name lookup of one site: the cell that a search from env found while the binding epoch
/// was epoch. Frameless code at the coarse level reads the public fields directly, so that each
/// generated class has its own branch profile for the test of a hit.
public final class NameHit {
  /// The environment that the search started from.
  public Environment env;

  /// The cell that the search found.
  public BindingCell cell;

  // The environment that holds the cell, as resolve gives it. Only sites without a frame read it.
  Environment holder;

  /// The binding epoch of the realm at the search.
  public long epoch;

  /// The misses of the site since its last hit.
  public int misses;
}
