package ie.gaus.rocksteady.internal.objects;

import ie.gaus.rocksteady.internal.binary.TypedArray;
import ie.gaus.rocksteady.internal.binary.TypedArrayBuiltins;
import ie.gaus.rocksteady.internal.builtins.JsProxy;
import ie.gaus.rocksteady.internal.diagnostics.Probes;
import ie.gaus.rocksteady.internal.modules.ModuleNamespace;
import ie.gaus.rocksteady.internal.runtime.Activation;
import ie.gaus.rocksteady.internal.runtime.BindingCell;
import ie.gaus.rocksteady.internal.runtime.Functions.Builtin;
import ie.gaus.rocksteady.internal.runtime.Rope;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import ie.gaus.rocksteady.internal.runtime.Steps;
import ie.gaus.rocksteady.internal.runtime.Values;

/// Element reads and writes at a number key. Optimized code links its sites here when the key is a
/// double in a JVM local, so the code does not box the key. A site takes the same step at the same
/// pc as the general path. If it cannot do that, it declines and does nothing. The sites keep no
/// cache, so they retain no object and no realm.
///
/// The first method of each pair is small, so HotSpot inlines it into the site. It does the common
/// case, an element that an ordinary array has. The second method does the other cases.
public final class ElementSites {
  private ElementSites() {}

  static Object read(RuntimeRealm realm, Activation f, Object receiver, double key, int pc) {
    int index = (int) key;
    if (receiver instanceof JsObject obj
        && obj.array
        && obj.getClass() == JsObject.class
        && obj.storage() instanceof ArrayMap elements
        && index == key) {
      // The item is null for a hole or for an index outside the dense part.
      Object item = elements.at(index);
      if (item != null
          ? !(item instanceof PropertyAccessor) && !(item instanceof BindingCell)
          : elements.present(index))
        return !realm.exact || Steps.payAt(realm, f, pc) ? item : RuntimeRealm.DECLINED;
    }
    return readOther(realm, f, receiver, key, pc);
  }

  // Reads from a string, a typed array or the elements of an arguments object. Also reads of an
  // index key that an ordinary array or a literal keeps in its table. A key that is not an index
  // needs opPROPERTY.
  static Object readOther(RuntimeRealm realm, Activation f, Object receiver, double key, int pc) {
    Object value = readRest(realm, f, receiver, key, pc);
    if (value == RuntimeRealm.DECLINED && realm.probe != null)
      Probes.elementDeclined(realm, f, pc, readDeclined(receiver, key));
    return value;
  }

  private static Object readRest(
      RuntimeRealm realm, Activation f, Object receiver, double key, int pc) {
    int index = (int) key;
    if (index != key || index < 0) return RuntimeRealm.DECLINED;
    if (receiver instanceof TypedArray typed) {
      if (index >= typed.count() || realm.exact && !Steps.payAt(realm, f, pc))
        return RuntimeRealm.DECLINED;
      return typed.readIndex(index);
    }
    if (receiver instanceof Rope rope) receiver = rope.toString();
    if (receiver instanceof String text) {
      if (index >= text.length() || realm.exact && !Steps.payAt(realm, f, pc))
        return RuntimeRealm.DECLINED;
      return PropertySites.character(text.charAt(index));
    }
    if (!(receiver instanceof JsObject obj)) return RuntimeRealm.DECLINED;
    Object item = null;
    // Whether the own property exists, as a null item can be a guest null.
    boolean own = false;
    if (PropertySites.elementsOf(obj) instanceof ArrayMap elements) {
      item = elements.at(index);
      own = item != null || elements.present(index);
    }
    if (!own
        && (obj.array && obj.getClass() == JsObject.class
            || obj instanceof ObjectLiterals.Literal)) {
      String name = Values.integerString(index);
      item = obj.ownGet(name);
      own = item != null || obj.ownHas(name);
    }
    if (!own || !PropertySites.plain(item) || realm.exact && !Steps.payAt(realm, f, pc))
      return RuntimeRealm.DECLINED;
    return item;
  }

  static boolean write(
      RuntimeRealm realm, Activation f, Object receiver, double key, Object value, int pc) {
    int index = (int) key;
    if (receiver instanceof JsObject obj
        && obj.array
        && obj.getClass() == JsObject.class
        && obj.flags == null
        && obj.storage() instanceof ArrayMap elements
        && index == key) {
      Object item = elements.at(index);
      if (item != null
          ? !(item instanceof PropertyAccessor) && !(item instanceof BindingCell)
          : elements.present(index)) {
        if (realm.exact && !Steps.payAt(realm, f, pc)) return false;
        elements.set(index, value);
        return true;
      }
    }
    return writeOther(realm, f, receiver, key, value, pc);
  }

  static boolean writeOther(
      RuntimeRealm realm, Activation f, Object receiver, double key, Object value, int pc) {
    Object target = target(receiver, key, value);
    if (target == null) {
      if (realm.probe != null)
        Probes.elementDeclined(realm, f, pc, writeDeclined(receiver, key, value));
      return false;
    }
    if (realm.exact && !Steps.payAt(realm, f, pc)) return false;
    store(target, (int) key, value);
    return true;
  }

  // Why readOther declines a read, for the diagnostic mode. Null if it declines only because the
  // step budget stops the step. This follows readOther.
  private static String readDeclined(Object receiver, double key) {
    int index = (int) key;
    if (index != key || index < 0) return "the index is not a whole number of 0 or more.";
    if (receiver instanceof TypedArray typed)
      return index >= typed.count() ? "the index is past the end of the typed array." : null;
    if (receiver instanceof Rope rope) receiver = rope.toString();
    if (receiver instanceof String text)
      return index >= text.length() ? "the index is past the end of the string." : null;
    if (!(receiver instanceof JsObject obj)) return "the value is " + type(receiver) + ".";
    Object item = null;
    boolean own = false;
    if (PropertySites.elementsOf(obj) instanceof ArrayMap elements) {
      item = elements.at(index);
      own = item != null || elements.present(index);
    }
    boolean ordinary = obj.array && obj.getClass() == JsObject.class;
    if (!own && (ordinary || obj instanceof ObjectLiterals.Literal)) {
      String name = Values.integerString(index);
      item = obj.ownGet(name);
      own = item != null || obj.ownHas(name);
    }
    if (!own)
      return ordinary || obj instanceof ArgumentsObject || obj instanceof ObjectLiterals.Literal
          ? obj.array
              ? "the index is past the end of the array, or the array has a hole there. Keep"
                  + " arrays without holes and stay within `length`."
              : "the object has no element at the index."
          : "the object is not a plain array.";
    return PropertySites.plain(item) ? null : "the element has a getter or a setter.";
  }

  // Why target gives null, for the diagnostic mode. This follows target.
  private static String writeDeclined(Object receiver, double key, Object value) {
    int index = (int) key;
    if (index != key || index < 0) return "the index is not a whole number of 0 or more.";
    if (receiver instanceof TypedArray typed) {
      if (!(value instanceof Double)) return "the value for the typed array is not a number.";
      if (!typed.numeric()) return "the typed array holds BigInt values.";
      if (index >= typed.count()) return "the index is past the end of the typed array.";
      return "the typed array cannot change.";
    }
    if (!(receiver instanceof JsObject obj)) return "the value is " + type(receiver) + ".";
    if (obj.flags != null)
      return "a property of the array has special attributes, for example from"
          + " `Object.defineProperty` or `Object.freeze`.";
    if (!obj.array
        || obj.getClass() != JsObject.class
        || !(obj.storage() instanceof ArrayMap elements)) return "the object is not a plain array.";
    if (elements.at(index) != null) return "the element has a getter or a setter.";
    if (index < elements.count()) return "the write fills a hole in the array.";
    if (index != elements.count())
      return "the write makes a hole in the array. Add elements in order, without gaps.";
    if (!elements.packed()) return "the array has holes. Keep arrays without holes.";
    if (!obj.extensible)
      return "the array cannot get new elements, for example after `Object.freeze`.";
    return "a prototype of the array has the index or a setter for it.";
  }

  private static String type(Object value) {
    if (value == null) return "null";
    String type = Values.typeOf(value);
    return type.equals("undefined") ? type : type.equals("object") ? "an object" : "a " + type;
  }

  /// Finds what an assignment of the value at the key can write without opPUT, before the step of
  /// the assignment. This is the elements of an ordinary array that has the element or appends it,
  /// or a typed array. The result is null if opPUT must do the assignment.
  ///
  /// @param receiver the object of the assignment
  /// @param key the key, a number
  /// @param value the value to assign
  /// @return the target for [#store], or null
  public static Object target(Object receiver, double key, Object value) {
    int index = (int) key;
    if (index != key || index < 0) return null;
    // A number needs no conversion, so the write cannot run guest code or throw.
    if (receiver instanceof TypedArray typed)
      return value instanceof Double
              && typed.numeric()
              && index < typed.count()
              && !typed.buffer.immutable
          ? typed
          : null;
    if (!(receiver instanceof JsObject obj)
        || obj.flags != null
        || !obj.array
        || obj.getClass() != JsObject.class
        || !(obj.storage() instanceof ArrayMap elements)) return null;
    if (elements.at(index) instanceof Object item)
      return PropertySites.plain(item) ? elements : null;
    if (elements.present(index)) return elements;
    // An element past the end, which opPUT adds when no prototype has the index.
    if (index != elements.count() || !elements.packed() || !obj.extensible) return null;
    // A prototype whose map has no index key needs no search. Arrays mostly grow at the end, and
    // the search made the key string and searched each prototype for each element.
    String name = null;
    for (JsObject proto = obj.prototype; proto != null; proto = proto.prototype) {
      if (proto instanceof JsProxy
          || proto instanceof TypedArray
          || proto instanceof ModuleNamespace) return null;
      if (proto.getClass() == JsObject.class
          && (proto.storage() instanceof ArrayMap array
              ? !array.indexed()
              : proto.storage() instanceof ShapedMap map && !map.indexed())) continue;
      if (name == null) name = Values.integerString(index);
      if (proto.ownHas(name)) return null;
    }
    return elements;
  }

  /// Does the assignment that [#target] found.
  ///
  /// @param target what target returned, not null
  /// @param index the key, as an int
  /// @param value the value to assign
  public static void store(Object target, int index, Object value) {
    if (target instanceof ArrayMap elements) {
      if (index < elements.count()) elements.set(index, value);
      else elements.appendAt(index, value);
    } else ((TypedArray) target).storeIndex(index, (Double) value);
  }

  /// Gives the length of a typed array if a read of `length` finds the built-in getter. That getter
  /// calls nothing and cannot throw.
  ///
  /// @param typed the receiver of the read
  /// @return the length, or null if the read needs the general path
  public static Double typedLength(TypedArray typed) {
    for (JsObject current = typed; current != null; current = current.prototype) {
      if (current instanceof JsProxy || current instanceof ModuleNamespace) return null;
      Object value = current.ownGet("length");
      if (value == null) {
        if (current.ownHas("length")) return null;
        continue;
      }
      return lengthGetter(value) ? Values.boxedNumber(typed.count()) : null;
    }
    return null;
  }

  /// Tells if a value is the built-in getter of `length` of typed arrays.
  ///
  /// @param value the value of a property
  /// @return true for the built-in getter
  static boolean lengthGetter(Object value) {
    return value instanceof PropertyAccessor accessor
        && accessor.read() instanceof Builtin getter
        && getter.body == TypedArrayBuiltins.LENGTH;
  }
}
