package ie.gaus.rocksteady.internal.runtime;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.runtime.Values.arg;
import static ie.gaus.rocksteady.internal.runtime.Values.propertyKey;
import static ie.gaus.rocksteady.internal.runtime.Values.typeOf;

import ie.gaus.rocksteady.internal.builtins.JsProxy;
import ie.gaus.rocksteady.internal.builtins.ObjectBuiltins;
import ie.gaus.rocksteady.internal.compiler.Instructions.Op;
import ie.gaus.rocksteady.internal.compiler.ScriptCompiler.ClassBody;
import ie.gaus.rocksteady.internal.compiler.ScriptCompiler.ClassMethod;
import ie.gaus.rocksteady.internal.compiler.ScriptCompiler.Decorator;
import ie.gaus.rocksteady.internal.compiler.ScriptCompiler.InferredName;
import ie.gaus.rocksteady.internal.compiler.ScriptCompiler.PrivateName;
import ie.gaus.rocksteady.internal.modules.ModuleNamespace;
import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.objects.PropertyAccessor;
import ie.gaus.rocksteady.internal.objects.PropertyAttributes;
import ie.gaus.rocksteady.internal.objects.PropertyDescriptors;
import ie.gaus.rocksteady.internal.runtime.Functions.Brand;
import ie.gaus.rocksteady.internal.runtime.Functions.Closure;
import ie.gaus.rocksteady.internal.runtime.Functions.Element;
import java.util.*;

final class ClassDefinition {
  static void installMethod(RuntimeRealm realm, JsObject target, Element member) {
    Object key = member.key();
    Object fn = member.fn();
    if (key instanceof Brand) {
      Object old = target.properties.get(key);
      if (!target.extensible
          || old != null
              && !(old instanceof PropertyAccessor a
                  && (member.kind() == Op.GETTER && a.read() == null
                      || member.kind() == Op.SETTER && a.write() == null)))
        throw new GuestException("TypeError", "Cannot install private member");
    }
    if (member.kind() == Op.DEFINE) target.putOwn(key, fn);
    else {
      PropertyAccessor prior =
          target.properties.get(key) instanceof PropertyAccessor acc
              ? acc
              : new PropertyAccessor(null, null);
      target.putOwn(
          key,
          member.kind() == Op.GETTER
              ? new PropertyAccessor(fn, prior.write())
              : new PropertyAccessor(prior.read(), fn));
    }
    target.setAttributes(
        key,
        key instanceof Brand && member.kind() == Op.DEFINE
            ? PropertyAttributes.FIXED
            : PropertyAttributes.METHOD);
  }

  static void initialize(RuntimeRealm realm, JsObject target, List<Element> fields) {
    if (fields == null) return;
    if (target instanceof ModuleNamespace
        && fields.stream().anyMatch(e -> e.key() instanceof Brand))
      throw new GuestException(
          "TypeError", "Cannot install private elements on a module namespace");
    for (Element e : fields)
      if (e.kind() != Op.INIT && e.kind() != Op.ENTER) installMethod(realm, target, e);
    for (Element e : fields) {
      if (e.kind() == Op.ENTER) realm.invokeCallback(e.fn(), target);
      if (e.kind() == Op.INIT) {
        Object v = e.fn() == null ? UNDEFINED : realm.invokeCallback(e.fn(), target);
        for (Object transform : e.transforms()) v = realm.invokeCallback(transform, target, v);
        if (e.key() instanceof Brand) {
          if (!target.extensible || target.properties.containsKey(e.key()))
            throw new GuestException("TypeError", "Cannot install private field");
          target.putOwn(e.key(), v);
          target.setAttributes(e.key(), new PropertyAttributes(true, false, false));
        } else if (target instanceof JsProxy
            || target instanceof ModuleNamespace
            || target.properties.containsKey(e.key())) {
          JsObject descriptor = new JsObject(realm, null);
          PropertyDescriptors.describeNumber(realm, descriptor, v);
          PropertyDescriptors.define(realm, target, e.key(), descriptor);
        } else {
          if (!target.extensible) throw new GuestException("TypeError", "Cannot add field");
          target.putOwn(e.key(), v);
        }
      }
    }
  }

  static Object nameKey(RuntimeRealm realm, Frame frame, Object key) {
    if (key == InferredName.FIELD) return frame.callee.properties.get("name");
    return key instanceof Integer slot ? propertyKey(frame.regs[slot]) : key;
  }

  static Object checkedDecoratorFunction(RuntimeRealm realm, Object value) {
    if (!typeOf(value).equals("function"))
      throw new GuestException("TypeError", "Expected decorator function");
    return value;
  }

  static Object decorate(
      RuntimeRealm realm,
      Decorator decorator,
      Object[] registers,
      Object value,
      String kind,
      Object name,
      ClassMethod member,
      Object key,
      List<Element> extra) {
    JsObject context = new JsObject(realm, realm.objectPrototype);
    context.write("kind", kind);
    context.write("name", name);
    if (member != null) {
      context.write("static", member.isStatic());
      boolean hidden = key instanceof Brand;
      context.write("private", hidden);
      JsObject access = new JsObject(realm, realm.objectPrototype);
      context.write("access", access);
      realm.method(
          access,
          "has",
          1,
          (self, args) -> {
            JsObject o = realm.requireObject(arg(args, 0));
            return hidden ? o.properties.containsKey(key) : o.has(key);
          });
      if (!kind.equals("setter"))
        realm.method(
            access,
            "get",
            1,
            (self, args) -> {
              JsObject o = realm.requireObject(arg(args, 0));
              if (!hidden) return realm.read(o, key);
              if (!o.properties.containsKey(key))
                throw new GuestException("TypeError", "Invalid private receiver");
              Object v = o.properties.get(key);
              return v instanceof PropertyAccessor a ? realm.invokeCallback(a.read(), o) : v;
            });
      if (!kind.equals("method") && !kind.equals("getter"))
        realm.method(
            access,
            "set",
            2,
            (self, args) -> {
              JsObject o = realm.requireObject(arg(args, 0));
              Object v = arg(args, 1);
              if (!hidden) ObjectBuiltins.assign(realm, o, key, v);
              else if (!o.properties.containsKey(key))
                throw new GuestException("TypeError", "Invalid private receiver");
              else if (o.properties.get(key) instanceof PropertyAccessor a)
                realm.invokeCallback(a.write(), o, v);
              else o.properties.put(key, v);
              return UNDEFINED;
            });
    }
    boolean[] open = {true};
    realm.method(
        context,
        "addInitializer",
        1,
        (self, args) -> {
          if (!open[0]) throw new GuestException("TypeError", "Decorator has returned");
          extra.add(new Element(null, Op.ENTER, checkedDecoratorFunction(realm, arg(args, 0))));
          return UNDEFINED;
        });
    try {
      return realm.invokeCallback(
          registers[decorator.function()],
          decorator.receiver() < 0 ? UNDEFINED : registers[decorator.receiver()],
          value,
          context);
    } finally {
      open[0] = false;
    }
  }

  static void decoratedMember(
      RuntimeRealm realm,
      ClassMethod spec,
      Object[] registers,
      Object key,
      String name,
      Closure fn,
      JsObject home,
      List<Element> fields,
      List<Element> leading) {
    boolean field = spec.kind() == Op.INIT;
    String kind =
        spec.accessor()
            ? "accessor"
            : switch (spec.kind()) {
              case GETTER -> "getter";
              case SETTER -> "setter";
              case INIT -> "field";
              default -> "method";
            };
    List<Element> extra = field ? new ArrayList<>() : leading;
    List<Object> transforms = new ArrayList<>();
    Object current = field ? UNDEFINED : fn;
    Object storage = key;
    JsObject pair = null;
    if (spec.accessor()) {
      Brand slot = new Brand();
      storage = slot;
      pair = new JsObject(realm, realm.objectPrototype);
      realm.method(
          pair,
          "get",
          0,
          (self, args) -> {
            JsObject o = realm.requireObject(self);
            if (!o.properties.containsKey(slot))
              throw new GuestException("TypeError", "Invalid accessor receiver");
            return o.properties.get(slot);
          });
      realm.method(
          pair,
          "set",
          1,
          (self, args) -> {
            JsObject o = realm.requireObject(self);
            if (!o.properties.containsKey(slot))
              throw new GuestException("TypeError", "Invalid accessor receiver");
            o.properties.put(slot, arg(args, 0));
            return UNDEFINED;
          });
      current = pair;
    }
    for (Decorator dec : spec.decorators()) {
      Object replacement =
          decorate(
              realm,
              dec,
              registers,
              current,
              kind,
              key instanceof Brand ? name : key,
              spec,
              key,
              extra);
      if (replacement == UNDEFINED) continue;
      if (spec.accessor()) {
        JsObject result = realm.requireObject(replacement);
        for (String prop : List.of("get", "set", "init")) {
          Object v = realm.read(result, prop);
          if (v == UNDEFINED) continue;
          checkedDecoratorFunction(realm, v);
          if (prop.equals("init")) transforms.addFirst(v);
          else pair.write(prop, v);
        }
      } else if (field) transforms.addFirst(checkedDecoratorFunction(realm, replacement));
      else current = checkedDecoratorFunction(realm, replacement);
    }
    if (pair != null) {
      for (Op op : List.of(Op.GETTER, Op.SETTER)) {
        Element e = new Element(key, op, pair.get(op == Op.GETTER ? "get" : "set"));
        if (key instanceof Brand) fields.add(e);
        else installMethod(realm, home, e);
      }
    }
    if (field) {
      fields.add(new Element(storage, Op.INIT, fn, List.copyOf(transforms)));
      fields.addAll(extra);
    } else {
      Element e = new Element(key, spec.kind(), current);
      if (key instanceof Brand) fields.add(e);
      else installMethod(realm, home, e);
    }
  }

  static Object createClass(RuntimeRealm realm, ClassBody body, Frame frame, boolean privateScope) {
    Environment outer = frame.env;
    Object[] registers = frame.regs;
    Environment scope = new Environment(outer);
    Closure ctor = new Closure(realm, body.constructor(), scope);
    ctor.classConstructor = true;
    if (body.name() != null)
      (privateScope ? outer.parent : outer).cells.get(body.name()).value = ctor;
    Object keyName =
        body.inferredName() == null ? body.name() : nameKey(realm, frame, body.inferredName());
    ctor.properties.put("name", keyName == null ? "" : Values.functionName(keyName));
    ctor.setAttributes("name", PropertyAttributes.INFO);
    JsObject prototype = (JsObject) ctor.get("prototype");
    ctor.home = prototype;
    if (body.base() >= 0) {
      ctor.derived = true;
      ctor.implicit = body.implicit();
      Object base = registers[body.base()];
      if (base == null) prototype.prototype = null;
      else {
        if (!(base instanceof JsObject candidate && realm.constructor(candidate)))
          throw new GuestException("TypeError", "Invalid superclass");
        JsObject parent = (JsObject) base;
        Object proto = realm.read(parent, "prototype");
        if (proto != null && !(proto instanceof JsObject))
          throw new GuestException("TypeError", "Invalid superclass prototype");
        prototype.prototype = (JsObject) proto;
        ctor.prototype = parent;
      }
    }
    ctor.setAttributes("prototype", PropertyAttributes.FIXED);
    prototype.setAttributes("constructor", PropertyAttributes.METHOD);
    var statics = new ArrayList<Element>();
    ctor.initializers = new ArrayList<>();
    List<Element> beforeStatic = null, beforeInstance = null;
    for (ClassMethod spec : body.methods()) {
      Object key = spec.name();
      String name;
      if (key instanceof PrivateName p) {
        name = p.id();
        key = scope.resolve(name).value;
      } else {
        if (key instanceof Integer slot) key = propertyKey(registers[slot]);
        if (spec.isStatic() && "prototype".equals(key))
          throw new GuestException("TypeError", "Invalid static class element");
        name = Values.functionName(key);
      }
      Closure fn = spec.code() == null ? null : new Closure(realm, spec.code(), scope);
      if (fn != null) {
        fn.method = true;
        fn.home = spec.isStatic() ? ctor : prototype;
        fn.properties.put(
            "name",
            (spec.kind() == Op.GETTER ? "get " : spec.kind() == Op.SETTER ? "set " : "") + name);
        fn.setAttributes("name", PropertyAttributes.INFO);
      }
      if (spec.accessor() || !spec.decorators().isEmpty()) {
        if (beforeStatic == null) {
          beforeStatic = new ArrayList<>();
          beforeInstance = new ArrayList<>();
        }
        decoratedMember(
            realm,
            spec,
            registers,
            key,
            name,
            fn,
            spec.isStatic() ? ctor : prototype,
            spec.isStatic() ? statics : ctor.initializers,
            spec.isStatic() ? beforeStatic : beforeInstance);
        continue;
      }
      Element e = new Element(key, spec.kind(), fn);
      if (spec.kind() == Op.INIT || spec.kind() == Op.ENTER || key instanceof Brand)
        (spec.isStatic() ? statics : ctor.initializers).add(e);
      else installMethod(realm, spec.isStatic() ? ctor : prototype, e);
    }
    if (beforeStatic != null) {
      statics.addAll(0, beforeStatic);
      ctor.initializers.addAll(0, beforeInstance);
    }
    JsObject result = ctor;
    if (body.decorators().isEmpty()) {
      initialize(realm, ctor, statics);
      return ctor;
    }
    List<Element> extra = new ArrayList<>();
    for (Decorator dec : body.decorators()) {
      Object replacement =
          decorate(realm, dec, registers, result, "class", ctor.get("name"), null, null, extra);
      if (replacement != UNDEFINED)
        result = realm.requireObject(checkedDecoratorFunction(realm, replacement));
    }
    initialize(realm, ctor, statics);
    initialize(realm, result, extra);
    return result;
  }
}
