package ie.gaus.rocksteady.internal.runtime;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.runtime.Values.EMPTY;
import static ie.gaus.rocksteady.internal.runtime.Values.arg;
import static ie.gaus.rocksteady.internal.runtime.Values.number;

import ie.gaus.rocksteady.internal.builtins.GeneratorBuiltins;
import ie.gaus.rocksteady.internal.bytecode.NumericCompiler;
import ie.gaus.rocksteady.internal.compiler.Instructions.Code;
import ie.gaus.rocksteady.internal.compiler.Instructions.Op;
import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.objects.PropertyAttributes;
import ie.gaus.rocksteady.internal.objects.PropertyCache;
import java.util.*;
import java.util.function.*;

public final class Functions {
  /** Lets numeric code call a native module function with one argument. */
  public record NativeHost(NativeDefinition.ModuleFunction body) implements HostFunction {
    @Override
    public Object invoke(Object... args) {
      return body.invokeOne(args.length == 0 ? UNDEFINED : args[0]);
    }
  }

  public static final class NumericHost implements HostFunction, NativeBody {
    private final DoubleUnaryOperator body;

    NumericHost(DoubleUnaryOperator body) {
      this.body = Objects.requireNonNull(body);
    }

    public Object invoke(Object... args) {
      return apply(number(args.length == 0 ? UNDEFINED : args[0]));
    }

    @Override
    public Object apply(Object receiver, Object[] args) {
      return invoke(args);
    }

    public double apply(double value) {
      try {
        return body.applyAsDouble(value);
      } catch (GuestException | HostAbort e) {
        throw e;
      } catch (RuntimeException ex) {
        throw GuestException.callbackFailure(ex);
      }
    }
  }

  @FunctionalInterface
  public interface NativeBody {
    public Object apply(Object receiver, Object[] args);
  }

  public record NumericUnary(java.util.function.DoubleUnaryOperator operation)
      implements NativeBody {
    @Override
    public Object apply(Object receiver, Object[] args) {
      return operation.applyAsDouble(number(arg(args, 0)));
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

    public Builtin(RuntimeRealm realm, String name, int length, NativeBody body) {
      super(
          realm,
          realm.functionPrototype == null ? realm.objectPrototype : realm.functionPrototype,
          PropertyCache.functionFields(length, name));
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
    final Environment outer;
    NumericCompiler compiled;
    Frame idleCall;
    // Name lookups from optimized code, by site. See RuntimeRealm.cachedGet.
    Object[] names;
    boolean attempted;
    int calls;

    Object lexicalThis;
    Object lexicalTarget;
    boolean classConstructor, method, derived, implicit;
    JsObject home;
    List<Element> initializers;

    Closure(RuntimeRealm owner, Code code, Environment outer) {
      super(
          owner,
          code.async()
              ? GeneratorBuiltins.asyncPrototype(owner, code.generator())
              : code.generator()
                  ? GeneratorBuiltins.generatorFunctionPrototype(owner)
                  : owner.functionPrototype,
          code.generator() ? new LinkedHashMap<>() : PropertyCache.functionFields(arity(code), ""));
      this.code = code;
      this.outer = outer;
      if (code.generator()) {
        GeneratorBuiltins.generatorPrototypes(owner, code.async());
        properties.put(
            "prototype",
            new JsObject(
                owner, code.async() ? owner.generatorPrototype : owner.syncGeneratorPrototype));
        setAttributes("prototype", PropertyAttributes.LENGTH);
        properties.put("length", Values.boxedNumber(arity(code)));
        properties.put("name", "");
      }
    }

    private static int arity(Code code) {
      var params = code.params();
      for (int i = 0; i < params.size(); i++) {
        String param = params.get(i);
        if (param.startsWith("@=") || param.startsWith("...")) return i;
      }
      return params.size();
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
        JsObject proto =
            new JsObject(owner, generator ? owner.syncGeneratorPrototype : owner.objectPrototype);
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
