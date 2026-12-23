package ie.gaus.rocksteady.internal.builtins;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.runtime.RuntimeRealm.asyncDisposeKey;
import static ie.gaus.rocksteady.internal.runtime.RuntimeRealm.asyncIteratorKey;
import static ie.gaus.rocksteady.internal.runtime.RuntimeRealm.tagKey;
import static ie.gaus.rocksteady.internal.runtime.Values.EMPTY;
import static ie.gaus.rocksteady.internal.runtime.Values.arg;

import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.objects.PropertyAttributes;
import ie.gaus.rocksteady.internal.runtime.Frame;
import ie.gaus.rocksteady.internal.runtime.Functions.Builtin;
import ie.gaus.rocksteady.internal.runtime.Generator;
import ie.gaus.rocksteady.internal.runtime.GuestException;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm.Cursor;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm.Promise;
import java.util.*;

public final class GeneratorBuiltins {
  public static JsObject asyncPrototype(RuntimeRealm realm, boolean generator) {
    JsObject proto =
        generator ? realm.asyncGeneratorFunctionPrototype : realm.asyncFunctionPrototype;
    if (proto != null) return proto;
    proto = new JsObject(realm, realm.functionPrototype);
    Builtin ctor = realm.dynamicConstructor(generator, true);
    ctor.properties.put("prototype", proto);
    proto.properties.put("constructor", ctor);
    proto.setAttributes("constructor", PropertyAttributes.INFO);
    proto.properties.put(tagKey, ctor.get("name"));
    proto.setAttributes(tagKey, PropertyAttributes.INFO);
    if (generator) {
      generatorPrototypes(realm, true);
      proto.properties.put("prototype", realm.generatorPrototype);
      realm.generatorPrototype.properties.put("constructor", proto);
      realm.generatorPrototype.setAttributes("constructor", PropertyAttributes.INFO);
      realm.generatorPrototype.properties.put(tagKey, "AsyncGenerator");
      realm.generatorPrototype.setAttributes(tagKey, PropertyAttributes.INFO);
      proto.setAttributes("prototype", PropertyAttributes.INFO);
      realm.asyncGeneratorFunctionPrototype = proto;
    } else realm.asyncFunctionPrototype = proto;
    return proto;
  }

  public static JsObject generatorFunctionPrototype(RuntimeRealm realm) {
    if (realm.generatorFunctionPrototype == null) {
      generatorPrototypes(realm, false);
      realm.generatorFunctionPrototype = new JsObject(realm, realm.functionPrototype);
      Builtin ctor = realm.dynamicConstructor(true, false);
      ctor.properties.put("prototype", realm.generatorFunctionPrototype);
      realm.generatorFunctionPrototype.properties.put("constructor", ctor);
      realm.generatorFunctionPrototype.setAttributes("constructor", PropertyAttributes.INFO);
      realm.generatorFunctionPrototype.properties.put("prototype", realm.syncGeneratorPrototype);
      realm.syncGeneratorPrototype.properties.put("constructor", realm.generatorFunctionPrototype);
      realm.syncGeneratorPrototype.setAttributes("constructor", PropertyAttributes.INFO);
      realm.generatorFunctionPrototype.setAttributes("prototype", PropertyAttributes.INFO);
      realm.generatorFunctionPrototype.properties.put(tagKey, "GeneratorFunction");
      realm.generatorFunctionPrototype.setAttributes(tagKey, PropertyAttributes.INFO);
    }
    return realm.generatorFunctionPrototype;
  }

  public static void generatorPrototypes(RuntimeRealm realm, boolean async) {
    if (realm.generatorPrototype == null) {
      JsObject asyncIteratorPrototype = new JsObject(realm, realm.objectPrototype);
      asyncIteratorPrototype.properties.put(
          asyncIteratorKey, new Builtin(realm, "[Symbol.asyncIterator]", 0, (self, args) -> self));
      asyncIteratorPrototype.setAttributes(asyncIteratorKey, PropertyAttributes.METHOD);
      asyncIteratorPrototype.properties.put(
          asyncDisposeKey,
          new Builtin(
              realm,
              "[Symbol.asyncDispose]",
              0,
              (self, args) -> {
                Promise response = realm.new Promise();
                try {
                  Object fn = realm.read(realm.box(self), "return");
                  if (fn == null || fn == UNDEFINED) response.resolve(UNDEFINED, false);
                  else {
                    Promise result = realm.resolved(realm.invokeCallback(fn, self));
                    result.observe(
                        () ->
                            response.resolve(
                                result.rejected ? result.result : UNDEFINED, result.rejected));
                  }
                } catch (GuestException error) {
                  realm.reject(response, error);
                }
                return response;
              }));
      asyncIteratorPrototype.setAttributes(asyncDisposeKey, PropertyAttributes.METHOD);
      realm.generatorPrototype = new JsObject(realm, asyncIteratorPrototype);
      for (String operation : List.of("next", "return", "throw"))
        realm.method(
            realm.generatorPrototype,
            operation,
            1,
            (receiver, args) -> {
              Promise response = realm.new Promise();
              if (!(receiver instanceof Generator g) || !g.async || g.owner != realm) {
                realm.reject(response, new GuestException("TypeError", "Invalid async generator"));
                return response;
              }
              if (g.requests == null) g.requests = new ArrayDeque<>();
              g.requests.add(
                  () -> {
                    Object input = arg(args, 0);
                    if (operation.equals("return")) {
                      try {
                        Promise awaited = realm.resolved(input);
                        awaited.observe(
                            () ->
                                resumeAsync(
                                    realm,
                                    g,
                                    awaited.rejected ? "throw" : "return",
                                    awaited.result,
                                    response));
                      } catch (GuestException e) {
                        resumeAsync(realm, g, "throw", realm.reason(e), response);
                      }
                    } else resumeAsync(realm, g, operation, input, response);
                  });
              drainGenerator(realm, g);
              return response;
            });
    }
    if (!async && realm.syncGeneratorPrototype == null) {
      realm.syncGeneratorPrototype = new JsObject(realm, realm.iterators());
      realm.syncGeneratorPrototype.properties.put(tagKey, "Generator");
      realm.syncGeneratorPrototype.setAttributes(tagKey, PropertyAttributes.INFO);
      for (String name : List.of("next", "return", "throw")) {
        realm.method(
            realm.syncGeneratorPrototype,
            name,
            1,
            (receiver, args) -> {
              if (!(receiver instanceof Generator g) || g.async || g.owner != realm || g.running)
                throw new GuestException("TypeError", "Invalid or executing generator");
              return realm.callbackBoundary(() -> resume(realm, g, name, arg(args, 0)));
            });
      }
    }
  }

  public static Generator generator(RuntimeRealm realm, Frame frame) {
    generatorPrototypes(realm, frame.code.async());
    if (!frame.code.params().isEmpty()
        && (frame.code.params().getFirst().startsWith("@")
            || frame.code.params().getFirst().startsWith("..."))) {
      realm.callbackBoundary(() -> realm.execute(frame));
      frame.yieldSlot = -1;
    }
    Generator result = new Generator(realm, frame);
    if (frame.callee.get("prototype") instanceof JsObject proto) result.prototype = proto;
    return result;
  }

  static void drainGenerator(RuntimeRealm realm, Generator g) {
    if (g.draining) return;
    g.draining = true;
    try {
      while (!g.busy && !g.requests.isEmpty()) {
        g.busy = true;
        g.requests.remove().run();
      }
    } finally {
      g.draining = false;
    }
  }

  static void resumeAsync(
      RuntimeRealm realm, Generator g, String operation, Object input, Promise response) {
    try {
      JsObject item = (JsObject) realm.callbackBoundary(() -> resume(realm, g, operation, input));
      Frame frame = g.suspended;
      Object value = item.get("value");
      if (frame != null && "await".equals(frame.suspension().data())) {
        Promise awaited = realm.resolved(value);
        awaited.observe(
            () ->
                resumeAsync(
                    realm, g, awaited.rejected ? "throw" : "next", awaited.result, response));
        return;
      }
      response.resolve(item, false);
    } catch (GuestException e) {
      realm.reject(response, e);
    }
    g.busy = false;
    drainGenerator(realm, g);
  }

  static JsObject resume(RuntimeRealm realm, Generator g, String operation, Object input) {
    Frame frame = g.suspended;
    g.suspended = null;
    if (frame == null || !g.started && !operation.equals("next")) {
      if (operation.equals("throw")) throw GuestException.guest(input);
      return realm.iteration(operation.equals("return") ? input : UNDEFINED, true);
    }
    g.started = true;
    g.running = true;
    try {
      int slot = frame.yieldSlot;
      frame.yieldSlot = -1;
      if (slot >= 0 && "delegate".equals(frame.suspension().data())) {
        Cursor delegate = (Cursor) frame.regs[frame.suspension().right()];
        delegate.operation = operation;
        delegate.input = input;
      } else if (slot >= 0)
        switch (operation) {
          case "return" -> realm.unwind(frame, input, null);
          case "throw" -> {
            GuestException error = GuestException.guest(input);
            if (!realm.unwind(frame, EMPTY, error)) throw error;
          }
          default -> frame.regs[slot] = input;
        }
      Object result = realm.execute(frame);
      if (frame.yieldSlot >= 0) g.suspended = frame;
      if (!g.async && g.suspended != null && "delegate".equals(frame.suspension().data()))
        return realm.requireObject(result);
      return realm.iteration(result, g.suspended == null);
    } finally {
      g.running = false;
    }
  }
}
