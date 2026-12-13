package scriptajav;

import static scriptajav.Engine.UNDEFINED;
import static scriptajav.Realm.asyncDisposeKey;
import static scriptajav.Realm.asyncIteratorKey;
import static scriptajav.Realm.disposeKey;
import static scriptajav.Realm.hasInstanceKey;
import static scriptajav.Realm.iteratorKey;
import static scriptajav.Realm.matchAllKey;
import static scriptajav.Realm.matchKey;
import static scriptajav.Realm.primitiveKey;
import static scriptajav.Realm.replaceKey;
import static scriptajav.Realm.searchKey;
import static scriptajav.Realm.speciesKey;
import static scriptajav.Realm.splitKey;
import static scriptajav.Realm.tagKey;
import static scriptajav.Realm.unscopablesKey;
import static scriptajav.Values.arg;
import static scriptajav.Values.string;

import java.util.*;
import scriptajav.Functions.Builtin;
import scriptajav.Realm.Box;

final class SymbolBuiltins {
  static void symbols(Realm realm) {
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
                    throw new JsException("TypeError", "Expected symbol");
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
              if (!(raw instanceof Symbol)) throw new JsException("TypeError", "Expected symbol");
              return raw;
            }));
    realm.symbolPrototype.setAttributes(primitiveKey, PropertyAttributes.INFO);
    realm.symbolPrototype.properties.put(tagKey, "Symbol");
    realm.symbolPrototype.setAttributes(tagKey, PropertyAttributes.INFO);
    symbol.construct =
        (self, args) -> {
          throw new JsException("TypeError", "Symbol is not a constructor");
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
            throw new JsException("TypeError", "Expected symbol");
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
