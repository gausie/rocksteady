package scriptajav.internal.builtins;

import static scriptajav.Engine.UNDEFINED;
import static scriptajav.internal.runtime.RuntimeRealm.tagKey;
import static scriptajav.internal.runtime.Values.arg;
import static scriptajav.internal.runtime.Values.integer;
import static scriptajav.internal.runtime.Values.number;
import static scriptajav.internal.runtime.Values.numericPrimitive;
import static scriptajav.internal.runtime.Values.string;
import static scriptajav.internal.runtime.Values.truth;

import java.math.BigInteger;
import java.util.*;
import scriptajav.internal.objects.JsObject;
import scriptajav.internal.objects.PropertyAttributes;
import scriptajav.internal.runtime.Functions.Builtin;
import scriptajav.internal.runtime.GuestException;
import scriptajav.internal.runtime.OptionalLibraries;
import scriptajav.internal.runtime.RuntimeRealm;
import scriptajav.internal.runtime.RuntimeRealm.Box;
import scriptajav.internal.runtime.Values;

public final class NumberBuiltins {
  public static void numbers(RuntimeRealm realm) {
    if (realm.numbersReady) return;
    realm.numbersReady = true;
    Builtin big =
        new Builtin(
            realm, "BigInt", 1, (self, args) -> BigInt.from(numericPrimitive(arg(args, 0)), true));
    big.construct =
        (self, a) -> {
          throw new GuestException("TypeError", "BigInt cannot be constructed");
        };
    realm.install("BigInt", big);
    big.properties.put("prototype", realm.bigIntPrototype);
    realm.bigIntPrototype.properties.put("constructor", big);
    realm.bigIntPrototype.setAttributes("constructor", PropertyAttributes.METHOD);
    realm.bigIntPrototype.properties.put(tagKey, "BigInt");
    realm.bigIntPrototype.setAttributes(tagKey, PropertyAttributes.INFO);
    realm.method(
        realm.bigIntPrototype,
        "valueOf",
        0,
        (self, args) -> {
          Object value = self instanceof Box b ? b.value : self;
          if (!(value instanceof BigInteger))
            throw new GuestException("TypeError", "Expected BigInt");
          return value;
        });
    realm.method(
        realm.bigIntPrototype,
        "toString",
        0,
        (self, args) -> {
          Object value = self instanceof Box b ? b.value : self;
          if (!(value instanceof BigInteger n))
            throw new GuestException("TypeError", "Expected BigInt");
          int radix = arg(args, 0) == UNDEFINED ? 10 : integer(args[0]);
          if (radix < 2 || radix > 36) throw new GuestException("RangeError", "Invalid radix");
          return n.toString(radix);
        });
    for (String name : List.of("asIntN", "asUintN"))
      realm.method(
          big,
          name,
          2,
          (self, args) -> {
            double width = number(arg(args, 0));
            if (width <= -1 || width > 9007199254740991d)
              throw new GuestException("RangeError", "Invalid width");
            return BigInt.truncate(
                width, BigInt.from(numericPrimitive(arg(args, 1)), false), name.equals("asIntN"));
          });
    Builtin num =
        new Builtin(
            realm,
            "Number",
            1,
            (self, args) -> args.length == 0 ? 0d : Values.explicitNumber(args[0]));
    realm.install("Number", num);
    realm.wrapper(num, realm.numberPrototype, 0d);
    GlobalFunctions.numbers(realm, num);
    for (String format : List.of("toFixed", "toExponential", "toPrecision"))
      realm.method(
          realm.numberPrototype,
          format,
          1,
          (self, args) -> {
            Object value =
                self == realm.numberPrototype ? 0d : self instanceof Box b ? b.value : self;
            if (!(value instanceof Double n))
              throw new GuestException("TypeError", "Invalid number receiver");
            if (format.equals("toPrecision")) return NumberFormatting.precision(n, arg(args, 0));
            return NumberFormatting.formatDecimal(n, arg(args, 0), format.equals("toExponential"));
          });
    for (JsObject proto : List.of(realm.numberPrototype, realm.bigIntPrototype))
      realm.method(
          proto,
          "toLocaleString",
          0,
          (s, a) -> {
            Object v = s == realm.numberPrototype ? 0d : s instanceof Box b ? b.value : s;
            if (!(proto == realm.numberPrototype ? v instanceof Double : v instanceof BigInteger))
              throw new GuestException("TypeError", "Invalid number receiver");
            return OptionalLibraries.INTL != null ? realm.international().format(v, a) : string(v);
          });
    num.properties.put("POSITIVE_INFINITY", Double.POSITIVE_INFINITY);
    num.properties.put("NEGATIVE_INFINITY", Double.NEGATIVE_INFINITY);
    num.properties.put("NaN", Double.NaN);
    num.properties.put("EPSILON", Math.ulp(1d));
    num.properties.put("MAX_VALUE", Double.MAX_VALUE);
    num.properties.put("MIN_VALUE", Double.MIN_VALUE);
    num.properties.put("MAX_SAFE_INTEGER", 9007199254740991d);
    num.properties.put("MIN_SAFE_INTEGER", -9007199254740991d);
    for (var entry : num.properties.entrySet())
      if (entry.getValue() instanceof Double && !entry.getKey().equals("length"))
        num.setAttributes(entry.getKey(), PropertyAttributes.FIXED);
    realm.method(num, "isNaN", 1, (s, a) -> arg(a, 0) instanceof Double x && x.isNaN());
    realm.method(num, "isFinite", 1, (s, a) -> arg(a, 0) instanceof Double x && Double.isFinite(x));
    realm.method(
        num,
        "isInteger",
        1,
        (s, a) -> arg(a, 0) instanceof Double x && Double.isFinite(x) && x == Math.floor(x));
    realm.method(
        num,
        "isSafeInteger",
        1,
        (s, a) ->
            arg(a, 0) instanceof Double x
                && Math.abs(x) <= 9007199254740991d
                && x == Math.floor(x));
    realm.install(
        "isNaN",
        new Builtin(realm, "isNaN", 1, (self, args) -> Double.isNaN(number(arg(args, 0)))));
    realm.install(
        "isFinite",
        new Builtin(realm, "isFinite", 1, (self, args) -> Double.isFinite(number(arg(args, 0)))));
    var bool = new Builtin(realm, "Boolean", 1, (self, a) -> truth(arg(a, 0)));
    realm.install("Boolean", bool);
    realm.wrapper(bool, realm.booleanPrototype, false);
  }
}
