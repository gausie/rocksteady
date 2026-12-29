package ie.gaus.rocksteady.internal.runtime;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.runtime.Values.flat;
import static ie.gaus.rocksteady.internal.runtime.Values.number;
import static ie.gaus.rocksteady.internal.runtime.Values.truth;

import ie.gaus.rocksteady.JsException;
import ie.gaus.rocksteady.internal.builtins.KeyedCollection;
import ie.gaus.rocksteady.internal.objects.JsObject;

/// An iteration in progress, as for-of, spread and the built-ins that take an iterable run it.
public final class Cursor {
  private final RuntimeRealm realm;

  final Object source;
  public JsObject iterator;
  public Object advance;
  int index;
  public boolean done;

  boolean async, asyncFromSync;
  public boolean stepping;
  public String operation;
  public Object input;

  public Cursor(RuntimeRealm realm, JsObject direct) {
    this.realm = realm;
    source = iterator = direct;
    advance = realm.read(direct, "next");
  }

  public Cursor(RuntimeRealm realm, Object source, boolean async) {
    this.realm = realm;
    this.async = asyncFromSync = async;
    source = flat(source);
    this.source = source;
    if (source instanceof String) return;
    JsObject obj = realm.box(source);
    Object method = async ? realm.read(obj, RuntimeRealm.asyncIteratorKey) : UNDEFINED;
    if (method == UNDEFINED || method == null) method = realm.read(obj, RuntimeRealm.iteratorKey);
    else asyncFromSync = false;
    if (realm.intrinsicArrayIteration(obj, method)) return;
    if (method != UNDEFINED) iterator = realm.requireObject(realm.invokeCallback(method, source));
    else if (obj instanceof Generator g && (async || !g.async)) {
      iterator = obj;
      asyncFromSync = async && !g.async;
    } else throw new GuestException("TypeError", "Not iterable");
    if (iterator != null) advance = realm.read(iterator, "next");
  }

  public Object step(boolean skip) {
    if (done) return UNDEFINED;
    realm.tick();
    if (iterator != null) {
      stepping = true;
      // The cursor captures the intrinsic next when it gets the iterator, so only the cursor
      // sees the result. Keep the actual iterator for mutation, manual next() calls and close.
      if (iterator instanceof KeyedCollection.KeyIterator it
          && it.usesIntrinsicNext(realm, advance)) {
        Object value = realm.callbackBoundary(it::nextValue);
        done = it.exhausted();
        stepping = false;
        return skip ? UNDEFINED : value;
      }
      JsObject item = realm.requireObject(realm.invokeCallback(advance, iterator));
      done = truth(realm.read(item, "done"));
      Object value = done || skip ? UNDEFINED : realm.read(item, "value");
      stepping = false;
      return value;
    }
    if (source instanceof String text) {
      if (index < text.length()) {
        int start = index;
        index += Character.charCount(text.codePointAt(index));
        return text.substring(start, index);
      }
    } else {
      JsObject array = (JsObject) source;
      if (index < number(array.get("length"))) {
        String key = Values.integerString(index++);
        return skip ? UNDEFINED : realm.read(array, key);
      }
    }
    done = true;
    return UNDEFINED;
  }

  public void closeAbrupt(GuestException cause) {
    if (stepping || cause.kind() == JsException.Kind.CANCELLED) return;
    closeAfterFailure();
  }

  void closeAfterFailure() {
    try {
      close();
    } catch (GuestException e) {
      if (e.kind() == JsException.Kind.CANCELLED) throw e;
    }
  }

  public void close() {
    if (done || iterator == null) return;
    done = true;
    Object method = realm.read(iterator, "return");
    if (method != null && method != UNDEFINED)
      realm.requireObject(realm.invokeCallback(method, iterator));
  }
}
