package ie.gaus.rocksteady.internal.runtime;

import static ie.gaus.rocksteady.internal.runtime.Values.EMPTY;
import static ie.gaus.rocksteady.internal.runtime.Values.arg;
import static ie.gaus.rocksteady.internal.runtime.Values.number;

import ie.gaus.rocksteady.internal.builtins.GeneratorBuiltins;
import ie.gaus.rocksteady.internal.ir.Instructions.Code;
import ie.gaus.rocksteady.internal.ir.Instructions.Op;
import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.objects.ObjectLiterals;
import ie.gaus.rocksteady.internal.objects.PropertyAttributes;
import ie.gaus.rocksteady.internal.objects.ShapedMap;
import java.util.*;
import java.util.function.*;

public final class Functions {
  @FunctionalInterface
  public interface NativeBody {
    public Object apply(Object receiver, Object[] args);
  }

  /**
   * A function of one number: a Math method or a host numericFunction. Compiled code calls {@link
   * #apply(double)} with the number unboxed; everything else converts the argument first.
   */
  public record NumericUnary(DoubleUnaryOperator operation) implements HostFunction, NativeBody {
    public NumericUnary {
      Objects.requireNonNull(operation);
    }

    @Override
    public Object invoke(Object... args) {
      return apply(number(arg(args, 0)));
    }

    @Override
    public Object apply(Object receiver, Object[] args) {
      return invoke(args);
    }

    public double apply(double value) {
      return apply(operation, value);
    }

    static double apply(DoubleUnaryOperator operation, double value) {
      try {
        return operation.applyAsDouble(value);
      } catch (GuestException | HostAbort e) {
        throw e;
      } catch (RuntimeException ex) {
        throw GuestException.callbackFailure(ex);
      }
    }
  }

  public static final class Bound extends Builtin {
    final Object target;
    final java.util.function.Function<Object[], Object[]> combine;

    public Bound(
        RuntimeRealm r,
        Object target,
        java.util.function.Function<Object[], Object[]> combine,
        NativeBody body) {
      super(r, "bound", 0, body);
      this.target = target;
      this.combine = combine;
    }
  }

  // These constructors need the derived prototype before they process arguments.
  public interface TargetConstructor extends NativeBody {}

  public static sealed class Builtin extends JsObject permits Bound {
    public final String initialName;
    public final NativeBody body;
    public NativeBody construct;
    // Function.prototype.call and apply and Reflect.apply, which guest code calls through.
    public static final byte CALL = 1, APPLY = 2, REFLECT_APPLY = 3;
    public byte callsThrough;
    // String.prototype.charCodeAt, Array.prototype.push and pop, String.prototype.slice,
    // substring and substr, and String.fromCharCode, which a frameless call site can run itself
    // without an argument array. The value is the same in each realm.
    public static final byte CHAR_CODE_AT = 1,
        PUSH = 2,
        POP = 3,
        SLICE = 4,
        SUBSTRING = 5,
        SUBSTR = 6,
        FROM_CHAR_CODE = 7;
    public byte shortcut;

    public Builtin(RuntimeRealm realm, String name, int length, NativeBody body) {
      super(
          realm,
          realm.functionPrototype == null ? realm.objectPrototype : realm.functionPrototype,
          ObjectLiterals.functionFields(length, name));
      this.initialName = name;
      this.body = body;
    }
  }

  static final class Brand {}

  static final class DerivedThis {
    final Closure constructor;
    final JsObject target;
    Object value = EMPTY;

    DerivedThis(Closure constructor, JsObject target) {
      this.constructor = constructor;
      this.target = target;
    }
  }

  record Element(Object key, Op kind, Object fn, List<Object> transforms) {
    Element(Object key, Op kind, Object fn) {
      this(key, kind, fn, List.of());
    }
  }

  public static final class Closure extends JsObject {
    public final Code code;
    public final Environment outer;
    // Name lookups from optimized code, by site. See Scopes.
    public Object[] names;

    Object lexicalThis;
    Object lexicalTarget;
    boolean classConstructor, method, derived, implicit;
    JsObject home;
    List<Element> initializers;
    // The most string keys that an object this function constructed had at the end of the
    // constructor. The next objects start with that many slots. A shape holds at most
    // CachePolicy.SHAPE_KEYS keys, which bounds this.
    int constructedSize;

    // Called after a construction ends. A larger size is rare, so most calls write nothing.
    void constructed(JsObject object) {
      int size = object.shapedCount();
      if (size > constructedSize) constructedSize = size;
    }

    Closure(RuntimeRealm owner, Code code, Environment outer) {
      super(
          owner,
          code.async()
              ? GeneratorBuiltins.asyncPrototype(owner, code.generator())
              : code.generator()
                  ? GeneratorBuiltins.generatorFunctionPrototype(owner)
                  : owner.functionPrototype,
          code.generator()
              ? new LinkedHashMap<>()
              : ObjectLiterals.functionFields(code.shape().length(), ""));
      this.code = code;
      this.outer = outer;
      if (code.generator()) {
        GeneratorBuiltins.generatorPrototypes(owner, code.async());
        properties.put(
            "prototype",
            new JsObject(
                owner, code.async() ? owner.generatorPrototype : owner.syncGeneratorPrototype));
        setAttributes("prototype", PropertyAttributes.LENGTH);
        properties.put("length", Values.boxedNumber(code.shape().length()));
        properties.put("name", "");
      }
    }

    @Override
    public Object get(Object key) {
      // Function.prototype restricts both reading and writing these legacy properties.
      // PUT performs the same lookup before dispatching a setter.
      if ((key.equals("caller") || key.equals("arguments")) && !properties.containsKey(key))
        throw new GuestException("TypeError", "Restricted function property");
      if (!method
          && !code.arrow()
          && !code.async()
          && key.equals("prototype")
          && !properties.containsKey(key)) {
        boolean generator = code.generator() && !code.async();
        // Shaped, so that a property site can find a method on it with shapes alone.
        JsObject proto =
            new JsObject(
                owner,
                generator ? owner.syncGeneratorPrototype : owner.objectPrototype,
                new ShapedMap());
        if (!generator) {
          proto.properties.put("constructor", this);
          proto.setAttributes("constructor", PropertyAttributes.METHOD);
        }
        properties.put(key, proto);
        setAttributes(key, PropertyAttributes.LENGTH);
      }

      return super.get(key);
    }
  }
}
