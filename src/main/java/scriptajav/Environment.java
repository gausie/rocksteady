package scriptajav;

import static scriptajav.Values.EMPTY;

import java.util.*;

/** A lexical scope with a parent and shared binding cells. */
final class Environment {
  Set<String> imports = Set.of();
  final Environment parent;
  final Map<String, BindingCell> cells;

  Environment(Environment parent) {
    this(parent, new HashMap<>());
  }

  Environment(Environment parent, Map<String, BindingCell> cells) {
    this.parent = parent;
    this.cells = cells;
  }

  BindingCell writable(String id) {
    for (Environment e = this; e != null; e = e.parent) {
      BindingCell c = e.cells.get(id);
      if (c == null) continue;
      if (e.imports.contains(id)) throw new JsException("TypeError", "Cannot assign import");
      if (c.value == EMPTY)
        throw new JsException(
            "ReferenceError", "Uninitialized " + id, JsException.Origin.UNINITIALIZED);
      return c;
    }
    return null;
  }

  BindingCell resolve(String id) {
    BindingCell cell = find(id);
    if (cell == null) throw new JsException("ReferenceError", "Unknown " + id);
    return cell;
  }

  BindingCell find(String id) {
    for (Environment e = this; e != null; e = e.parent) {
      BindingCell c = e.cells.get(id);
      if (c != null) {
        if (c.value == EMPTY)
          throw new JsException(
              "ReferenceError", "Uninitialized " + id, JsException.Origin.UNINITIALIZED);
        return c;
      }
    }
    return null;
  }
}
