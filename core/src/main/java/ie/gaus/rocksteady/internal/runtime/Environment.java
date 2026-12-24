package ie.gaus.rocksteady.internal.runtime;

import static ie.gaus.rocksteady.internal.runtime.Values.EMPTY;

import java.util.*;

/** A lexical scope with a parent and shared binding cells. */
public final class Environment {
  public Set<String> imports = Set.of();
  final Environment parent;
  public final Map<String, BindingCell> cells;
  // The object of a with statement, or null. The bindings of a with scope come from the object.
  // They can change when no environment changes. Its cells are always empty. Thus every cells map
  // is a HashMap and a lookup sees only one map class.
  final WithScope with;
  // The scope of a catch parameter, which sloppy eval code can redeclare with var (Annex B.3.4).
  boolean catchClause;

  public Environment(Environment parent) {
    this(parent, new HashMap<>());
  }

  public Environment(Environment parent, Map<String, BindingCell> cells) {
    this.parent = parent;
    this.cells = cells;
    this.with = null;
  }

  Environment(Environment parent, WithScope with) {
    this.parent = parent;
    this.cells = new HashMap<>();
    this.with = with;
  }

  BindingCell writable(String id) {
    for (Environment e = this; e != null; e = e.parent) {
      BindingCell c = e.with == null ? e.cells.get(id) : e.with.binding(id);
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
      BindingCell c = e.with == null ? e.cells.get(id) : e.with.binding(id);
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
