package scriptajav;

import static scriptajav.Engine.UNDEFINED;
import static scriptajav.Values.EMPTY;
import static scriptajav.Values.arg;
import static scriptajav.Values.number;

import java.util.*;
import java.util.function.*;
import scriptajav.Instructions.Code;
import scriptajav.Instructions.Op;

final class Functions {
  static final class NumericHost implements HostFunction {
    private final DoubleUnaryOperator body;

    NumericHost(DoubleUnaryOperator body) {
      this.body = Objects.requireNonNull(body);
    }

    public Object invoke(Object... args) {
      return apply(number(args.length == 0 ? UNDEFINED : args[0]));
    }

    double apply(double value) {
      try {
        return body.applyAsDouble(value);
      } catch (JsException e) {
        throw e;
      } catch (RuntimeException ex) {
        throw new JsException("HostError", ex.toString());
      }
    }
  }

  @FunctionalInterface
  interface NativeBody {
    Object apply(Object receiver, Object[] args);
  }

  record NumericUnary(java.util.function.DoubleUnaryOperator operation) implements NativeBody {
    @Override
    public Object apply(Object receiver, Object[] args) {
      return operation.applyAsDouble(number(arg(args, 0)));
    }
  }

  static final class Bound extends Builtin {
    final Object target;
    final java.util.function.Function<Object[], Object[]> combine;

    Bound(
        Realm r,
        Object target,
        java.util.function.Function<Object[], Object[]> combine,
        NativeBody body) {
      super(r, "bound", 0, body);
      this.target = target;
      this.combine = combine;
    }
  }

  // These constructors need the derived prototype before they process arguments.
  interface TargetConstructor extends NativeBody {}

  static sealed class Builtin extends JsObject permits Bound {
    final String initialName;
    final NativeBody body;
    NativeBody construct;

    Builtin(Realm realm, String name, int length, NativeBody body) {
      super(
          realm, realm.functionPrototype == null ? realm.objectPrototype : realm.functionPrototype);
      this.initialName = name;
      this.body = body;
      properties.put("length", (double) length);
      properties.put("name", name);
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

  static final class Closure extends JsObject {
    final Code code;
    final Environment outer;
    BaselineCompiler program;
    NumericCompiler compiled;
    boolean attempted;
    int calls;

    Object lexicalThis;
    Object lexicalTarget;
    boolean classConstructor, method, derived, implicit;
    JsObject home;
    List<Element> initializers;

    Closure(Realm owner, Code code, Environment outer) {
      super(
          owner,
          code.async()
              ? GeneratorBuiltins.asyncPrototype(owner, code.generator())
              : code.generator()
                  ? GeneratorBuiltins.generatorFunctionPrototype(owner)
                  : owner.functionPrototype);
      this.code = code;
      this.outer = outer;
      if (code.generator()) {
        GeneratorBuiltins.generatorPrototypes(owner, code.async());
        properties.put(
            "prototype",
            new JsObject(
                owner, code.async() ? owner.generatorPrototype : owner.syncGeneratorPrototype));
        setAttributes("prototype", PropertyAttributes.LENGTH);
      }
      int arity = 0;
      for (String param : code.params()) {
        if (param.startsWith("@=") || param.startsWith("...")) break;
        arity++;
      }
      properties.put("length", (double) arity);
      properties.put("name", "");
    }

    @Override
    Object get(Object key) {
      // Function.prototype restricts both reading and writing these legacy properties.
      // PUT performs the same lookup before dispatching a setter.
      if ((key.equals("caller") || key.equals("arguments")) && !properties.containsKey(key))
        throw new JsException("TypeError", "Restricted function property");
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
