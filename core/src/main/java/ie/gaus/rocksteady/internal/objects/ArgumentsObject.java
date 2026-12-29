package ie.gaus.rocksteady.internal.objects;

import static ie.gaus.rocksteady.internal.runtime.RuntimeRealm.iteratorKey;

import ie.gaus.rocksteady.internal.builtins.ArrayBuiltins;
import ie.gaus.rocksteady.internal.ir.Instructions.Code;
import ie.gaus.rocksteady.internal.runtime.BindingCell;
import ie.gaus.rocksteady.internal.runtime.Functions.Closure;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import java.util.List;
import java.util.Map;

/**
 * The arguments object of a function call.
 *
 * <p>In sloppy code with simple parameters the object is mapped (ECMA-262 10.4.4). Each index below
 * both the parameter count and the argument count then holds the parameter's binding cell, not a
 * value. A read or a write through the index or through the parameter name thus sees the same
 * value. The general property paths already read and write through a cell, as they do for the
 * global object. This class only ends the mapping of an index when its property becomes read-only.
 * A delete, or a definition as an accessor, replaces the cell and so ends it too.
 *
 * <p>The elements live in an {@link ArrayMap}, as an array's do, so a call makes one table.
 */
public final class ArgumentsObject extends JsObject {
  // The properties every call adds that still have the attributes they started with. Attributes
  // stay implicit until something changes them, so a call does not need a table for them.
  private static final int LENGTH = 1, ITERATOR = 2, CALLEE = 4;
  private int initial = LENGTH | ITERATOR | CALLEE;
  // Whether callee is the accessor that throws, as in strict code, not the function itself.
  private final boolean restricted;

  private ArgumentsObject(RuntimeRealm owner, ArrayMap properties, boolean restricted) {
    super(owner, owner.objectPrototype, properties);
    this.restricted = restricted;
  }

  /**
   * Creates the arguments object of a call. The parameters are the cells in params, or, if params
   * is null, the registers from base in regs. Host calls import each extra argument.
   */
  public static ArgumentsObject create(
      RuntimeRealm realm,
      Closure callee,
      Object[] args,
      boolean host,
      Object[] regs,
      int base,
      Map<String, BindingCell> params) {
    ArrayBuiltins.arrays(realm);
    Code code = callee.code;
    boolean mapped = code.mappedArguments();
    List<String> names = code.params();
    int mapping = mapped ? Math.min(args.length, names.size()) : 0;
    Object[] values = new Object[args.length];
    for (int i = 0; i < args.length; i++) {
      // The parser renames all but the last of a repeated name, and only that last one maps.
      if (i < mapping && !names.get(i).startsWith("#"))
        values[i] = params != null ? params.get(names.get(i)) : new RegisterCell(regs, base + i);
      else values[i] = host ? realm.importValue(args[i]) : args[i];
    }
    var elements = new ArrayMap(values, values.length);
    // With an explicit length, the length of the table does not follow its elements as an
    // array's length would.
    elements.put("length", (double) args.length);
    elements.put(iteratorKey, realm.arrayValues);
    elements.put("callee", mapped ? callee : realm.restrictedCallee);
    return new ArgumentsObject(realm, elements, !mapped);
  }

  /** An unmapped copy of the arguments of a call, for the legacy fn.arguments. */
  public static ArgumentsObject copy(RuntimeRealm realm, Closure callee, Object[] args) {
    ArrayBuiltins.arrays(realm);
    var elements = new ArrayMap(args.clone(), args.length);
    elements.put("length", (double) args.length);
    elements.put(iteratorKey, realm.arrayValues);
    elements.put("callee", callee);
    return new ArgumentsObject(realm, elements, false);
  }

  private static int initialKey(Object key) {
    return "length".equals(key)
        ? LENGTH
        : key == iteratorKey ? ITERATOR : "callee".equals(key) ? CALLEE : 0;
  }

  @Override
  public PropertyAttributes attributes(Object key) {
    int bit = initial == 0 ? 0 : initialKey(key) & initial;
    if (bit == 0) return super.attributes(key);
    return bit == CALLEE && restricted ? PropertyAttributes.FIXED : PropertyAttributes.METHOD;
  }

  @Override
  public void remove(Object key) {
    initial &= ~initialKey(key);
    super.remove(key);
  }

  // A write to a mapped index goes to the parameter. A new accessor or cell replaces the mapping.
  @Override
  public void putOwn(Object key, Object value) {
    if (!(value instanceof PropertyAccessor || value instanceof BindingCell)
        && properties.get(key) instanceof BindingCell cell) cell.set(value, true);
    else super.putOwn(key, value);
  }

  // A read-only index keeps the value it has now, but no longer follows the parameter.
  @Override
  public void setAttributes(Object key, PropertyAttributes attr) {
    initial &= ~initialKey(key);
    super.setAttributes(key, attr);
    if (!attr.writable() && properties.get(key) instanceof BindingCell cell)
      properties.put(key, cell.get());
  }

  /** A parameter that lives in a frame register, for an index of a mapped arguments object. */
  static final class RegisterCell extends BindingCell {
    private final Object[] regs;
    private final int slot;

    RegisterCell(Object[] regs, int slot) {
      super(false, null);
      this.regs = regs;
      this.slot = slot;
    }

    @Override
    public Object get() {
      return regs[slot];
    }

    @Override
    public void set(Object next, boolean strict) {
      regs[slot] = next;
    }
  }
}
