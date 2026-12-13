package scriptajav.internal.builtins;

import static scriptajav.Engine.UNDEFINED;
import static scriptajav.internal.runtime.RuntimeRealm.asyncDisposeKey;
import static scriptajav.internal.runtime.RuntimeRealm.asyncIteratorKey;
import static scriptajav.internal.runtime.RuntimeRealm.disposeKey;
import static scriptajav.internal.runtime.RuntimeRealm.hasInstanceKey;
import static scriptajav.internal.runtime.RuntimeRealm.iteratorKey;
import static scriptajav.internal.runtime.RuntimeRealm.matchAllKey;
import static scriptajav.internal.runtime.RuntimeRealm.matchKey;
import static scriptajav.internal.runtime.RuntimeRealm.primitiveKey;
import static scriptajav.internal.runtime.RuntimeRealm.replaceKey;
import static scriptajav.internal.runtime.RuntimeRealm.searchKey;
import static scriptajav.internal.runtime.RuntimeRealm.speciesKey;
import static scriptajav.internal.runtime.RuntimeRealm.splitKey;
import static scriptajav.internal.runtime.RuntimeRealm.tagKey;
import static scriptajav.internal.runtime.RuntimeRealm.unscopablesKey;
import static scriptajav.internal.runtime.Values.arg;
import static scriptajav.internal.runtime.Values.string;

import java.util.*;
import scriptajav.internal.objects.PropertyAccessor;
import scriptajav.internal.objects.PropertyAttributes;
import scriptajav.internal.objects.Symbol;
import scriptajav.internal.runtime.Functions.Builtin;
import scriptajav.internal.runtime.GuestException;
import scriptajav.internal.runtime.RuntimeRealm;
import scriptajav.internal.runtime.RuntimeRealm.Box;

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
