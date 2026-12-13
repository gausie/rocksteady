package scriptajav;

import static scriptajav.Engine.UNDEFINED;
import static scriptajav.Engine.display;
import static scriptajav.Values.arg;
import static scriptajav.Values.integer;
import static scriptajav.Values.relative;
import static scriptajav.Values.string;

import java.util.*;
import scriptajav.Functions.Builtin;
import scriptajav.Realm.Box;

final class StringBuiltins {
  static Object stringMethod(Realm realm, Object key, Object receiver) {
    strings(realm);
    return realm.stringPrototype.lookup(key, receiver);
  }

  static void strings(Realm realm) {
    if (realm.stringsReady) return;
    realm.stringsReady = true;
    var ctor =
        new Builtin(
            realm,
            "String",
            1,
            (self, args) ->
                args.length == 0
                    ? ""
                    : args[0] instanceof Symbol ? display(args[0]) : string(args[0]));
    realm.install("String", ctor);
    JsString.install(realm, ctor);
    RegExpBuiltins.strings(realm, realm.stringPrototype);
    ctor.construct = (self, a) -> realm.box(a.length == 0 ? "" : string(a[0]));
    ctor.properties.put("prototype", realm.stringPrototype);
    realm.stringPrototype.properties.put("constructor", ctor);
    realm.stringPrototype.setAttributes("constructor", PropertyAttributes.METHOD);
    realm.stringPrototype.properties.put("length", 0d);
    realm.method(ctor, "fromCharCode", 1, (self, args) -> Values.characters(args, false));
    realm.method(ctor, "fromCodePoint", 1, (self, args) -> Values.characters(args, true));
    for (String name :
        List.of(
            "charAt",
            "charCodeAt",
            "codePointAt",
            "at",
            "slice",
            "substring",
            "includes",
            "startsWith",
            "endsWith",
            "indexOf",
            "toUpperCase",
            "toLowerCase",
            "padStart",
            "padEnd",
            "valueOf",
            "toString")) {
      int arity =
          switch (name) {
            case "slice", "substring" -> 2;
            case "valueOf", "toString", "toUpperCase", "toLowerCase" -> 0;
            default -> 1;
          };
      realm.method(
          realm.stringPrototype,
          name,
          arity,
          (self, args) -> {
            if (self == null || self == UNDEFINED)
              throw new JsException("TypeError", "Missing string receiver");
            if (name.equals("valueOf") || name.equals("toString")) {
              if (!(self instanceof String)
                  && !(self instanceof Box b && b.value instanceof String)
                  && self != realm.stringPrototype)
                throw new JsException("TypeError", "Expected string");
            }
            String s =
                self == realm.stringPrototype
                    ? ""
                    : self instanceof Box b && b.value instanceof String text ? text : string(self);
            int size = s.length();
            Object first = arg(args, 0), second = arg(args, 1);
            if ((name.equals("startsWith") || name.equals("endsWith") || name.equals("includes"))
                && RegExp.isRegExp(realm, first))
              throw new JsException("TypeError", "Invalid search string");
            return switch (name) {
              case "charAt", "charCodeAt", "codePointAt", "at" -> {
                int i = integer(first);
                if (name.equals("at") && i < 0) i += size;
                if (i < 0 || i >= size)
                  yield switch (name) {
                    case "charAt" -> "";
                    case "charCodeAt" -> Double.NaN;
                    default -> UNDEFINED;
                  };
                yield switch (name) {
                  case "codePointAt" -> (double) s.codePointAt(i);
                  case "charCodeAt" -> (double) s.charAt(i);
                  default -> String.valueOf(s.charAt(i));
                };
              }
              case "slice" -> {
                int start = relative(first, size),
                    end = second == UNDEFINED ? size : relative(second, size);
                yield s.substring(start, Math.max(start, end));
              }
              case "substring" -> {
                int start = Math.clamp(integer(first), 0, size),
                    end = second == UNDEFINED ? size : Math.clamp(integer(second), 0, size);
                yield s.substring(Math.min(start, end), Math.max(start, end));
              }
              case "indexOf" ->
                  (double) s.indexOf(string(first), Math.clamp(integer(second), 0, size));
              case "includes" ->
                  s.indexOf(string(first), Math.clamp(integer(second), 0, size)) >= 0;
              case "startsWith" ->
                  s.startsWith(string(first), Math.clamp(integer(second), 0, size));
              case "endsWith" -> {
                String needle = string(first);
                int end = second == UNDEFINED ? size : Math.clamp(integer(second), 0, size);
                yield s.startsWith(needle, end - needle.length());
              }
              case "toUpperCase" -> JsString.upper(s, Locale.ROOT);
              case "toLowerCase" -> JsString.lower(s, Locale.ROOT);
              case "padStart" -> StringPadding.START.apply(s, args);
              case "padEnd" -> StringPadding.END.apply(s, args);
              default -> {
                yield s;
              }
            };
          });
    }
  }
}
