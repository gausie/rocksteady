package ie.gaus.rocksteady.internal.builtins;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.Engine.display;
import static ie.gaus.rocksteady.internal.runtime.Values.arg;
import static ie.gaus.rocksteady.internal.runtime.Values.integer;
import static ie.gaus.rocksteady.internal.runtime.Values.number;
import static ie.gaus.rocksteady.internal.runtime.Values.relative;
import static ie.gaus.rocksteady.internal.runtime.Values.string;

import ie.gaus.rocksteady.internal.objects.PropertyAttributes;
import ie.gaus.rocksteady.internal.objects.Symbol;
import ie.gaus.rocksteady.internal.regexp.RegExp;
import ie.gaus.rocksteady.internal.regexp.RegExpBuiltins;
import ie.gaus.rocksteady.internal.runtime.Functions.Builtin;
import ie.gaus.rocksteady.internal.runtime.Functions.NativeBody;
import ie.gaus.rocksteady.internal.runtime.GuestException;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import ie.gaus.rocksteady.internal.runtime.Values;
import java.util.*;

public final class StringBuiltins {
  private interface TextMethod extends NativeBody {}

  private static void define(RuntimeRealm realm, String name, int arity, TextMethod body) {
    realm.method(realm.stringPrototype, name, arity, body);
  }

  // The parts of slice and substring after the conversion of the arguments, which a call site
  // also runs with the numbers unboxed.
  public static String slice(String s, double first, double second) {
    int start = relative(first, s.length()), end = relative(second, s.length());
    return s.substring(start, Math.max(start, end));
  }

  public static String substring(String s, double first, double second) {
    int start = Math.clamp(integer(first), 0, s.length()),
        end = Math.clamp(integer(second), 0, s.length());
    return s.substring(Math.min(start, end), Math.max(start, end));
  }

  private static boolean search(String name) {
    return name.equals("includes") || name.equals("startsWith") || name.equals("endsWith");
  }

  // With two primitive strings these methods cannot call guest code.
  public static boolean isSearch(Builtin method) {
    return method.body instanceof TextMethod && search(method.initialName);
  }

  public static Object stringMethod(RuntimeRealm realm, Object key, Object receiver) {
    strings(realm);
    return realm.stringPrototype.lookup(key, receiver);
  }

  public static void strings(RuntimeRealm realm) {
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
      define(
          realm,
          name,
          arity,
          (self, args) -> {
            if (self == null || self == UNDEFINED)
              throw new GuestException("TypeError", "Missing string receiver");
            if (name.equals("valueOf") || name.equals("toString")) {
              if (!(self instanceof String)
                  && !(self instanceof Box b && b.value instanceof String)
                  && self != realm.stringPrototype)
                throw new GuestException("TypeError", "Expected string");
            }
            String s =
                self == realm.stringPrototype
                    ? ""
                    : self instanceof Box b && b.value instanceof String text ? text : string(self);
            int size = s.length();
            Object first = arg(args, 0), second = arg(args, 1);
            if (search(name) && RegExp.isRegExp(realm, first))
              throw new GuestException("TypeError", "Invalid search string");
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
              case "slice" -> slice(s, number(first), second == UNDEFINED ? size : number(second));
              case "substring" ->
                  substring(s, number(first), second == UNDEFINED ? size : number(second));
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
    ((Builtin) realm.stringPrototype.properties.get("charCodeAt")).shortcut = Builtin.CHAR_CODE_AT;
    ((Builtin) realm.stringPrototype.properties.get("slice")).shortcut = Builtin.SLICE;
    ((Builtin) realm.stringPrototype.properties.get("substring")).shortcut = Builtin.SUBSTRING;
    ((Builtin) realm.stringPrototype.properties.get("substr")).shortcut = Builtin.SUBSTR;
    ((Builtin) ctor.properties.get("fromCharCode")).shortcut = Builtin.FROM_CHAR_CODE;
  }
}
