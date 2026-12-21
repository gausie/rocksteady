package ie.gaus.rocksteady.internal.builtins;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.runtime.Values.arg;
import static ie.gaus.rocksteady.internal.runtime.Values.truth;
import static ie.gaus.rocksteady.internal.runtime.Values.typeOf;

import ie.gaus.rocksteady.JsException;
import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.objects.PropertyDescriptors;
import ie.gaus.rocksteady.internal.runtime.GuestException;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm.Promise;
import java.util.function.Consumer;

/** One pending Array.fromAsync conversion. Each resume consumes at most one element. */
final class ArrayFromAsync {
  private final RuntimeRealm realm;
  private final RuntimeRealm.Promise result;
  private final Object map, receiver;
  private JsObject source, output, iterator;
  private Object next;
  private long index, length;
  private boolean async, closing;

  ArrayFromAsync(RuntimeRealm realm, Object[] args) {
    this.realm = realm;
    result = realm.new Promise();
    map = arg(args, 1);
    receiver = arg(args, 2);
  }

  Object start(Object ctor, Object input) {
    try {
      if (map != UNDEFINED && !typeOf(map).equals("function"))
        throw new GuestException("TypeError", "Expected mapper");
      source = realm.box(input);
      Object method = realm.read(source, realm.asyncIteratorKey);
      async = method != UNDEFINED && method != null;
      if (!async) method = realm.read(source, realm.iteratorKey);
      boolean iterable = method != null && method != UNDEFINED;
      if (iterable) {
        if (!typeOf(method).equals("function"))
          throw new GuestException("TypeError", "Expected iterator method");
      } else length = realm.lengthOf(source);
      if (ctor instanceof JsObject c && realm.constructor(c)) {
        output =
            realm.requireObject(
                realm.constructReflect(
                    c, iterable ? new Object[0] : new Object[] {(double) length}, c));
      } else output = realm.array(length);
      if (iterable) {
        iterator = realm.requireObject(realm.invokeCallback(method, input));
        next = realm.read(iterator, "next");
      }
      advance();
    } catch (GuestException e) {
      fail(e);
    }
    return result;
  }

  private void await(Object input, Consumer<Object> continuation) {
    RuntimeRealm.Promise promise = realm.resolved(input);
    promise.observe(
        () -> {
          try {
            if (promise.rejected) fail(GuestException.guest(promise.result));
            else continuation.accept(promise.result);
          } catch (GuestException e) {
            fail(e);
          }
        });
  }

  private void advance() {
    realm.tick();
    closing = false;
    if (iterator == null) {
      if (index == length) finish();
      else await(realm.read(source, Long.toString(index)), this::mapped);
      return;
    }
    Object step = realm.invokeCallback(next, iterator);
    if (async) await(step, this::consume);
    else consume(step);
  }

  private void consume(Object step) {
    JsObject item = realm.requireObject(step);
    boolean done = truth(realm.read(item, "done"));
    if (async) {
      if (done) finish();
      else mapped(realm.read(item, "value"));
    } else {
      Object value = realm.read(item, "value");
      closing = !done;
      await(
          value,
          v -> {
            if (done) finish();
            else mapped(v);
          });
    }
  }

  private void mapped(Object value) {
    closing = true;
    if (map == UNDEFINED) store(value);
    else await(realm.invokeCallback(map, receiver, value, (double) index), this::store);
  }

  private void store(Object value) {
    if (output instanceof JsProxy) {
      JsObject desc = new JsObject(realm, null);
      PropertyDescriptors.describeNumber(realm, desc, value);
      PropertyDescriptors.define(realm, output, Long.toString(index), desc);
    } else realm.createIndex(output, index, value);
    index++;
    advance();
  }

  private void finish() {
    closing = false;
    ObjectBuiltins.assign(realm, output, "length", (double) index);
    result.resolve(output, false);
  }

  private void fail(GuestException error) {
    if (error.kind() == JsException.Kind.CANCELLED) throw error;
    if (iterator != null && closing) {
      closing = false;
      try {
        Object close = realm.read(iterator, "return");
        if (close != UNDEFINED && close != null) {
          Object item = realm.invokeCallback(close, iterator);
          RuntimeRealm.Promise done =
              realm.resolved(async ? item : realm.read(realm.requireObject(item), "value"));
          done.observe(() -> result.resolve(error.thrown, true));
          return;
        }
      } catch (GuestException secondary) {
        if (secondary.kind() == JsException.Kind.CANCELLED) throw secondary;
      }
    }
    result.resolve(error.thrown, true);
  }
}
