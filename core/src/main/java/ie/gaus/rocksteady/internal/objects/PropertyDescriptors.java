package ie.gaus.rocksteady.internal.objects;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.runtime.Values.EMPTY;
import static ie.gaus.rocksteady.internal.runtime.Values.truth;
import static ie.gaus.rocksteady.internal.runtime.Values.typeOf;

import ie.gaus.rocksteady.internal.binary.TypedArray;
import ie.gaus.rocksteady.internal.builtins.JsProxy;
import ie.gaus.rocksteady.internal.modules.ModuleNamespace;
import ie.gaus.rocksteady.internal.runtime.BindingCell;
import ie.gaus.rocksteady.internal.runtime.GuestException;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import ie.gaus.rocksteady.internal.runtime.Scopes;
import ie.gaus.rocksteady.internal.runtime.Values;
import java.util.*;

public final class PropertyDescriptors {
  public static JsObject descriptor(RuntimeRealm realm, JsObject target, Object key) {
    var desc = new JsObject(realm, realm.objectPrototype);
    Object value = target.properties.get(key);
    PropertyAttributes flags = target.attributes(key);
    if (value instanceof PropertyAccessor a) {
      desc.properties.put("get", a.read() == null ? UNDEFINED : a.read());
      desc.properties.put("set", a.write() == null ? UNDEFINED : a.write());
    } else {
      desc.properties.put("value", value instanceof BindingCell c ? c.get() : value);
      desc.properties.put("writable", flags.writable());
    }
    desc.properties.put("enumerable", flags.enumerable());
    desc.properties.put("configurable", flags.configurable());
    return desc;
  }

  static Object accessor(RuntimeRealm realm, Object value) {
    if (value == UNDEFINED) return null;
    if (typeOf(value).equals("function")) return value;
    throw new GuestException("TypeError", "Expected accessor function");
  }

  public record Description(
      Object value,
      Object getter,
      Object setter,
      Boolean writable,
      Boolean enumerable,
      Boolean configurable) {}

  public static JsObject copyDescriptor(RuntimeRealm realm, JsObject input) {
    Description d = description(realm, input);
    JsObject copy = new JsObject(realm, realm.objectPrototype);
    if (d.value() != EMPTY) copy.write("value", d.value());
    if (d.writable() != null) copy.write("writable", d.writable());
    if (d.getter() != EMPTY) copy.write("get", d.getter() == null ? UNDEFINED : d.getter());
    if (d.setter() != EMPTY) copy.write("set", d.setter() == null ? UNDEFINED : d.setter());
    if (d.enumerable() != null) copy.write("enumerable", d.enumerable());
    if (d.configurable() != null) copy.write("configurable", d.configurable());
    return copy;
  }

  public static Description description(RuntimeRealm realm, JsObject obj) {
    Boolean enumerable = obj.has("enumerable") ? truth(realm.read(obj, "enumerable")) : null;
    Boolean configurable = obj.has("configurable") ? truth(realm.read(obj, "configurable")) : null;
    Object value = obj.has("value") ? realm.read(obj, "value") : EMPTY;
    Boolean writable = obj.has("writable") ? truth(realm.read(obj, "writable")) : null;
    Object getter = obj.has("get") ? accessor(realm, realm.read(obj, "get")) : EMPTY;
    Object setter = obj.has("set") ? accessor(realm, realm.read(obj, "set")) : EMPTY;
    if ((getter != EMPTY || setter != EMPTY) && (value != EMPTY || writable != null))
      throw new GuestException("TypeError", "Mixed descriptor");
    return new Description(value, getter, setter, writable, enumerable, configurable);
  }

  public static void define(RuntimeRealm realm, JsObject target, Object key, JsObject desc) {
    if (target instanceof JsProxy proxy) {
      if (!proxy.defineKey(realm, key, desc))
        throw new GuestException("TypeError", "Proxy rejected definition");
      return;
    }
    applyDescription(realm, target, key, description(realm, desc));
  }

  public static void describeNumber(RuntimeRealm realm, JsObject desc, Object value) {
    desc.write("value", value);
    desc.write("enumerable", true);
    desc.write("configurable", true);
    desc.write("writable", true);
  }

  public static void applyDescription(
      RuntimeRealm realm, JsObject target, Object key, Description desc) {
    if (target instanceof ModuleNamespace ns && key instanceof String) {
      if (!ns.owns(key)
          || desc.getter() != EMPTY
          || desc.setter() != EMPTY
          || Boolean.TRUE.equals(desc.configurable())
          || Boolean.FALSE.equals(desc.enumerable())
          || Boolean.FALSE.equals(desc.writable())
          || desc.value() != EMPTY && !Values.sameValue(desc.value(), realm.read(ns, key)))
        throw new GuestException("TypeError", "Cannot redefine module export");
      return;
    }
    if (target instanceof TypedArray t && t.indexed(key)) {
      if (t.buffer.immutable) {
        if (!t.validIndex(key)
            || desc.getter() != EMPTY
            || desc.setter() != EMPTY
            || Boolean.FALSE.equals(desc.enumerable())
            || Boolean.TRUE.equals(desc.configurable())
            || Boolean.TRUE.equals(desc.writable())
            || desc.value() != EMPTY && !Values.sameValue(desc.value(), t.get(key)))
          throw new GuestException("TypeError", "Invalid numeric property");
        return;
      }
      if (!t.validIndex(key)
          || desc.getter() != EMPTY
          || desc.setter() != EMPTY
          || Boolean.FALSE.equals(desc.enumerable())
          || Boolean.FALSE.equals(desc.configurable())
          || Boolean.FALSE.equals(desc.writable()))
        throw new GuestException("TypeError", "Invalid numeric property");
      if (desc.value() != EMPTY) t.write(key, desc.value());
      return;
    }
    if (target.array && key.equals("length") && desc.value() != EMPTY)
      desc =
          new Description(
              JsObject.arrayLength(desc.value()),
              desc.getter(),
              desc.setter(),
              desc.writable(),
              desc.enumerable(),
              desc.configurable());
    // Function prototypes are lazy. A partial descriptor must preserve the existing value
    // even if this definition is the first operation to observe it.
    target.materializePrototype(key);
    boolean exists = target.properties.containsKey(key);
    if (!exists && !target.extensible)
      throw new GuestException("TypeError", "Non-extensible object");
    Object previous = target.properties.get(key);
    PropertyAttributes old = exists ? target.attributes(key) : PropertyAttributes.FIXED;
    boolean enumerable = desc.enumerable() == null ? old.enumerable() : desc.enumerable();
    boolean configurable = desc.configurable() == null ? old.configurable() : desc.configurable();
    boolean writable = desc.writable() == null ? old.writable() : desc.writable();
    boolean access = desc.getter() != EMPTY || desc.setter() != EMPTY;
    boolean data = desc.value() != EMPTY || desc.writable() != null;
    Object value;
    if (access || !data && previous instanceof PropertyAccessor) {
      PropertyAccessor prior =
          previous instanceof PropertyAccessor ac ? ac : new PropertyAccessor(null, null);
      value =
          new PropertyAccessor(
              desc.getter() == EMPTY ? prior.read() : desc.getter(),
              desc.setter() == EMPTY ? prior.write() : desc.setter());
      writable = false;
    } else
      value =
          desc.value() != EMPTY
              ? desc.value()
              : exists && !(previous instanceof PropertyAccessor) ? previous : UNDEFINED;
    if (exists
        && !old.configurable()
        && (configurable
            || enumerable != old.enumerable()
            || (previous instanceof PropertyAccessor) != (value instanceof PropertyAccessor)
            || !old.writable() && (writable || !Values.sameValue(previous, value))))
      throw new GuestException("TypeError", "Cannot redefine property");
    if (target.array
        && JsObject.index(key) >= (double) target.properties.get("length")
        && !target.attributes("length").writable())
      throw new GuestException("TypeError", "Read-only array length");
    // A global var or implicit global keeps its cell while it stays a writable data property.
    // Otherwise the name must resolve through the property, so the cell goes.
    if (previous instanceof BindingCell cell && target == target.owner.globalObject) {
      Object next = value == previous ? cell.get() : value;
      if (writable && !(next instanceof PropertyAccessor)) {
        cell.value = next;
        value = cell;
      } else {
        Scopes.globalRemoved(target.owner, key, cell);
        value = next;
      }
    }
    if (target.array && key.equals("length")) target.setLength(value, true, !writable);
    else target.write(key, value);
    target.setAttributes(key, new PropertyAttributes(writable, enumerable, configurable));
  }
}
