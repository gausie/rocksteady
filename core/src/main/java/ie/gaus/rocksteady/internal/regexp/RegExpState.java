package ie.gaus.rocksteady.internal.regexp;

import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.runtime.Limits;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import java.util.*;

/// The regular expression state of one realm: the compiled patterns, and the original built-ins
/// that the fast paths of the built-ins compare against.
public final class RegExpState {
  private final RuntimeRealm realm;

  /// Compiled patterns, the most recently used last.
  final Map<RegExp.Literal, RegExp.Program> programs =
      new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<RegExp.Literal, RegExp.Program> eldest) {
          return size() > Limits.REGEXP_PROGRAMS;
        }
      };

  // The original values of the properties of RegExp.prototype and RegExp that the built-ins
  // read.
  private final List<Object> keys = new ArrayList<>();
  private final List<Object> values = new ArrayList<>();
  private Object species;

  RegExpState(RuntimeRealm realm) {
    this.realm = realm;
  }

  // Keeps the current values as the originals.
  void original(JsObject prototype, List<?> names, Object speciesAccessor) {
    for (Object key : names) {
      keys.add(key);
      values.add(prototype.properties.get(key));
    }
    species = speciesAccessor;
  }

  /// The RegExp when rx is one that the built-ins can match without the observable protocol. Such a
  /// RegExp has only a writable number in lastIndex, and RegExp.prototype has its original exec,
  /// flags and flag getters. Then no user code can see the steps that the fast paths skip.
  RegExp plain(JsObject rx) {
    if (!(rx instanceof RegExp re)
        || re.prototype != realm.regexPrototype
        || re.properties.size() != 1
        || !(re.properties.get("lastIndex") instanceof Double)
        || !re.flags.get("lastIndex").writable()) return null;
    Map<Object, Object> own = realm.regexPrototype.properties;
    for (int i = 0; i < keys.size(); i++) if (own.get(keys.get(i)) != values.get(i)) return null;
    return re;
  }

  /// Whether RegExp is still the constructor that split uses for its copy.
  boolean plainSpecies() {
    return realm.regexPrototype.properties.get("constructor") == realm.regexpConstructor
        && realm.regexpConstructor.properties.get(realm.speciesKey) == species;
  }
}
