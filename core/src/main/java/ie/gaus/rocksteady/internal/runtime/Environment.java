package ie.gaus.rocksteady.internal.runtime;

import static ie.gaus.rocksteady.internal.runtime.Values.EMPTY;

import java.util.*;

/** A lexical scope with a parent and shared binding cells. */
public final class Environment {
  public Set<String> imports = Set.of();
  final Environment parent;
  public final Map<String, BindingCell> cells;
  // Bindings come from an object, so they can change without any environment changing.
  boolean dynamic;
  // The scope of a catch parameter, which sloppy eval code can redeclare with var (Annex B.3.4).
  boolean catchClause;

  public Environment(Environment parent) {
    this(parent, new HashMap<>());
  }

  public Environment(Environment parent, Map<String, BindingCell> cells) {
    this.parent = parent;
    this.cells = cells;
  }

  BindingCell writable(String id) {
    for (Environment e = this; e != null; e = e.parent) {
      BindingCell c = e.cells.get(id);
      if (c == null) continue;
      if (!e.imports.isEmpty() && e.imports.contains(id))
        throw new GuestException("TypeError", "Cannot assign import");
      if (c.value == EMPTY)
        throw new GuestException(
            "ReferenceError", "Uninitialized " + id, GuestException.Origin.UNINITIALIZED);
      return c;
    }
    return null;
  }

  BindingCell resolve(String id) {
    BindingCell cell = find(id);
    if (cell == null) throw new GuestException("ReferenceError", "Unknown " + id);
    return cell;
  }

  BindingCell find(String id) {
    for (Environment e = this; e != null; e = e.parent) {
      BindingCell c = e.cells.get(id);
      if (c != null) {
        if (c.value == EMPTY)
          throw new GuestException(
              "ReferenceError", "Uninitialized " + id, GuestException.Origin.UNINITIALIZED);
        return c;
      }
    }
    return null;
  }
}
