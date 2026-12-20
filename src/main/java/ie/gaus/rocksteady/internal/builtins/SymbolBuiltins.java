package ie.gaus.rocksteady.internal.builtins;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.runtime.RuntimeRealm.asyncDisposeKey;
import static ie.gaus.rocksteady.internal.runtime.RuntimeRealm.asyncIteratorKey;
import static ie.gaus.rocksteady.internal.runtime.RuntimeRealm.disposeKey;
import static ie.gaus.rocksteady.internal.runtime.RuntimeRealm.hasInstanceKey;
import static ie.gaus.rocksteady.internal.runtime.RuntimeRealm.iteratorKey;
import static ie.gaus.rocksteady.internal.runtime.RuntimeRealm.matchAllKey;
import static ie.gaus.rocksteady.internal.runtime.RuntimeRealm.matchKey;
import static ie.gaus.rocksteady.internal.runtime.RuntimeRealm.primitiveKey;
import static ie.gaus.rocksteady.internal.runtime.RuntimeRealm.replaceKey;
import static ie.gaus.rocksteady.internal.runtime.RuntimeRealm.searchKey;
import static ie.gaus.rocksteady.internal.runtime.RuntimeRealm.speciesKey;
import static ie.gaus.rocksteady.internal.runtime.RuntimeRealm.splitKey;
import static ie.gaus.rocksteady.internal.runtime.RuntimeRealm.tagKey;
import static ie.gaus.rocksteady.internal.runtime.RuntimeRealm.unscopablesKey;
import static ie.gaus.rocksteady.internal.runtime.Values.arg;
import static ie.gaus.rocksteady.internal.runtime.Values.string;

import ie.gaus.rocksteady.internal.objects.PropertyAccessor;
import ie.gaus.rocksteady.internal.objects.PropertyAttributes;
import ie.gaus.rocksteady.internal.objects.Symbol;
import ie.gaus.rocksteady.internal.runtime.Functions.Builtin;
import ie.gaus.rocksteady.internal.runtime.GuestException;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm.Box;
import java.util.*;

public final class SymbolBuiltins {
  public static void symbols(RuntimeRealm realm) {
    if (realm.symbolsReady) return;
    realm.symbolsReady = true;
    var symbol =
        new Builtin(
            realm,
            "Symbol",
            0,
            (receiver, args) ->
                new Symbol(args.length == 0 || args[0] == UNDEFINED ? null : string(args[0])));
    realm.install("Symbol", symbol);
    realm.wrapper(symbol, realm.symbolPrototype, new Symbol(""));
    realm.symbolPrototype.properties.put(
        "description",
        new PropertyAccessor(
            new Builtin(
                realm,
                "get description",
                0,
                (self, a) -> {
                  Object raw = self instanceof Box box ? box.value : self;
                  if (!(raw instanceof Symbol key))
                    throw new GuestException("TypeError", "Expected symbol");
                  return key.description == null ? UNDEFINED : key.description;
                }),
            null));
    realm.symbolPrototype.setAttributes("description", PropertyAttributes.INFO);
    realm.symbolPrototype.properties.put(
        primitiveKey,
        new Builtin(
            realm,
            "[Symbol.toPrimitive]",
            1,
            (s, a) -> {
              Object raw = s instanceof Box box ? box.value : s;
              if (!(raw instanceof Symbol))
                throw new GuestException("TypeError", "Expected symbol");
              return raw;
            }));
    realm.symbolPrototype.setAttributes(primitiveKey, PropertyAttributes.INFO);
    realm.symbolPrototype.properties.put(tagKey, "Symbol");
    realm.symbolPrototype.setAttributes(tagKey, PropertyAttributes.INFO);
    symbol.construct =
        (self, args) -> {
          throw new GuestException("TypeError", "Symbol is not a constructor");
        };
    Map<String, Symbol> registry = realm.symbolRegistry();
    realm.method(
        symbol,
        "for",
        1,
        (s, a) ->
            registry.computeIfAbsent(
                string(arg(a, 0)),
                key -> {
                  Symbol v = new Symbol(key);
                  v.registered = true;
                  return v;
                }));
    realm.method(
        symbol,
        "keyFor",
        1,
        (s, a) -> {
          if (!(arg(a, 0) instanceof Symbol key))
            throw new GuestException("TypeError", "Expected symbol");
          return key.registered ? key.description : UNDEFINED;
        });
    for (Symbol key :
        List.of(
            asyncDisposeKey,
            asyncIteratorKey,
            disposeKey,
            hasInstanceKey,
            ArrayBuiltins.spreadKey,
            iteratorKey,
            matchKey,
            matchAllKey,
            replaceKey,
            searchKey,
            speciesKey,
            splitKey,
            primitiveKey,
            tagKey,
            unscopablesKey)) {
      String name = key.description.substring("Symbol.".length());
      symbol.properties.put(name, key);
      symbol.setAttributes(name, PropertyAttributes.FIXED);
    }
  }
}
