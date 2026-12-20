package ie.gaus.rocksteady.internal.intl;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.runtime.Values.arg;
import static ie.gaus.rocksteady.internal.runtime.Values.integer;
import static ie.gaus.rocksteady.internal.runtime.Values.string;

import ie.gaus.rocksteady.internal.builtins.Intrinsics;
import ie.gaus.rocksteady.internal.builtins.JsProxy;
import ie.gaus.rocksteady.internal.locale.LocaleData;
import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.objects.PropertyAttributes;
import ie.gaus.rocksteady.internal.objects.PropertyDescriptors;
import ie.gaus.rocksteady.internal.objects.Symbol;
import ie.gaus.rocksteady.internal.runtime.Functions.Builtin;
import ie.gaus.rocksteady.internal.runtime.Functions.NativeBody;
import ie.gaus.rocksteady.internal.runtime.Functions.TargetConstructor;
import ie.gaus.rocksteady.internal.runtime.GuestException;
import ie.gaus.rocksteady.internal.runtime.OptionalLibraries;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import ie.gaus.rocksteady.internal.time.CalendarSystem;
import ie.gaus.rocksteady.internal.time.TemporalFields;
import ie.gaus.rocksteady.internal.time.TimeZoneId;
import java.text.*;
import java.util.*;

/** Locale services backed by the JDK locale data. */
public final class Intl implements OptionalLibraries.Locales, TemporalFields.Formatter {
  public static final class Factory implements OptionalLibraries.LocaleFactory {
    @Override
    public Intl create(RuntimeRealm realm) {
      return new Intl(realm);
    }
  }

  final RuntimeRealm r;
  final JsObject intl;
  private final Map<String, JsObject> prototypes = new HashMap<>();

  @Override
  public JsObject prototype(String kind) {
    return prototypes.get(kind);
  }

  private final Symbol legacy = new Symbol("IntlLegacyConstructedSymbol");
  private static final String[] NUMBER_KEYS =
      "locale numberingSystem style currency currencyDisplay currencySign unit unitDisplay minimumIntegerDigits minimumFractionDigits maximumFractionDigits minimumSignificantDigits maximumSignificantDigits useGrouping notation compactDisplay signDisplay roundingIncrement roundingMode roundingPriority trailingZeroDisplay"
          .split(" ");

  static final class EuropeanOrder {
    static final RuleBasedCollator PROTOTYPE = tailored("eor.txt");
  }

  static final class EmojiOrder {
    static final RuleBasedCollator PROTOTYPE = tailored("emoji-order.txt");
  }

  private static RuleBasedCollator tailored(String resource) {
    // Apply the Latin tailoring to the JDK root order. ICU secondary and
    // tertiary relations use different separators in java.text.
    try (var input =
        Intl.class.getResourceAsStream("/ie/gaus/rocksteady/internal/locale/" + resource)) {
      String tailoring =
          new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
              .strip()
              .replace("<<<", ",")
              .replace("<<", ";");
      RuleBasedCollator base = (RuleBasedCollator) Collator.getInstance(Locale.ROOT);
      return new RuleBasedCollator(base.getRules() + tailoring);
    } catch (java.io.IOException | ParseException e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  static class Digits {
    // Decimal systems from ICU 79.1 unumsys_getDescription. Han decimals are noncontiguous.
    static final Map<String, Integer> ZERO =
        Map.ofEntries(
            Map.entry("adlm", 0x1e950),
            Map.entry("ahom", 0x11730),
            Map.entry("arab", 0x660),
            Map.entry("arabext", 0x6f0),
            Map.entry("bali", 0x1b50),
            Map.entry("beng", 0x9e6),
            Map.entry("bhks", 0x11c50),
            Map.entry("brah", 0x11066),
            Map.entry("cakm", 0x11136),
            Map.entry("cham", 0xaa50),
            Map.entry("deva", 0x966),
            Map.entry("diak", 0x11950),
            Map.entry("fullwide", 0xff10),
            Map.entry("gara", 0x10d40),
            Map.entry("gong", 0x11da0),
            Map.entry("gonm", 0x11d50),
            Map.entry("gujr", 0xae6),
            Map.entry("gukh", 0x16130),
            Map.entry("guru", 0xa66),
            Map.entry("hanidec", 0x3007),
            Map.entry("hmng", 0x16b50),
            Map.entry("hmnp", 0x1e140),
            Map.entry("java", 0xa9d0),
            Map.entry("kali", 0xa900),
            Map.entry("kawi", 0x11f50),
            Map.entry("khmr", 0x17e0),
            Map.entry("knda", 0xce6),
            Map.entry("krai", 0x16d70),
            Map.entry("lana", 0x1a80),
            Map.entry("lanatham", 0x1a90),
            Map.entry("laoo", 0xed0),
            Map.entry("latn", 0x30),
            Map.entry("lepc", 0x1c40),
            Map.entry("limb", 0x1946),
            Map.entry("mathbold", 0x1d7ce),
            Map.entry("mathdbl", 0x1d7d8),
            Map.entry("mathmono", 0x1d7f6),
            Map.entry("mathsanb", 0x1d7ec),
            Map.entry("mathsans", 0x1d7e2),
            Map.entry("mlym", 0xd66),
            Map.entry("modi", 0x11650),
            Map.entry("mong", 0x1810),
            Map.entry("mroo", 0x16a60),
            Map.entry("mtei", 0xabf0),
            Map.entry("mymr", 0x1040),
            Map.entry("mymrepka", 0x116da),
            Map.entry("mymrpao", 0x116d0),
            Map.entry("mymrshan", 0x1090),
            Map.entry("mymrtlng", 0xa9f0),
            Map.entry("nagm", 0x1e4f0),
            Map.entry("newa", 0x11450),
            Map.entry("nkoo", 0x7c0),
            Map.entry("olck", 0x1c50),
            Map.entry("onao", 0x1e5f1),
            Map.entry("orya", 0xb66),
            Map.entry("osma", 0x104a0),
            Map.entry("outlined", 0x1ccf0),
            Map.entry("rohg", 0x10d30),
            Map.entry("saur", 0xa8d0),
            Map.entry("segment", 0x1fbf0),
            Map.entry("shrd", 0x111d0),
            Map.entry("sind", 0x112f0),
            Map.entry("sinh", 0xde6),
            Map.entry("sora", 0x110f0),
            Map.entry("sund", 0x1bb0),
            Map.entry("sunu", 0x11bf0),
            Map.entry("takr", 0x116c0),
            Map.entry("talu", 0x19d0),
            Map.entry("tamldec", 0xbe6),
            Map.entry("telu", 0xc66),
            Map.entry("thai", 0xe50),
            Map.entry("tibt", 0xf20),
            Map.entry("tirh", 0x114d0),
            Map.entry("tnsa", 0x16ac0),
            Map.entry("tols", 0x11de0),
            Map.entry("vaii", 0xa620),
            Map.entry("wara", 0x118e0),
            Map.entry("wcho", 0x1e2f0));

    static String localize(String text, String nu) {
      int zero = ZERO.getOrDefault(nu, 48);
      if (zero == 48) return text;
      StringBuilder out = new StringBuilder();
      text.codePoints()
          .forEach(
              cp -> {
                int digit = Character.digit(cp, 10);
                out.appendCodePoint(
                    digit < 0
                        ? cp
                        : nu.equals("hanidec") ? "〇一二三四五六七八九".charAt(digit) : zero + digit);
              });
      return out.toString();
    }
  }

  static final String UNITS =
      "acre bit byte celsius centimeter day degree fahrenheit fluid-ounce foot gallon gigabit"
          + " gigabyte gram hectare hour inch kilobit kilobyte kilogram kilometer liter megabit"
          + " megabyte meter microsecond mile mile-scandinavian milliliter millimeter millisecond"
          + " minute month nanosecond ounce percent petabyte pound second stone terabit terabyte"
          + " week yard year";
  private static final String FIELDS =
      "years months weeks days hours minutes seconds milliseconds microseconds nanoseconds";

  static final String[] DURATION_UNITS = FIELDS.split(" ");

  static GuestException bad() {
    return new GuestException("RangeError", "Invalid internationalization option");
  }

  static GuestException type() {
    return new GuestException("TypeError", "Invalid internationalization argument");
  }

  private JsObject segmentsPrototype;

  private JsObject segmentsPrototype() {
    if (segmentsPrototype == null) {
      segmentsPrototype = obj();
      r.method(
          segmentsPrototype,
          "containing",
          1,
          (self, args) -> {
            if (!(self instanceof Segments segments)) throw type();
            int index = integer(arg(args, 0));
            if (index < 0 || index >= segments.input.length()) return UNDEFINED;
            int slot = Collections.binarySearch(segments.offsets, index);
            return segments.piece(slot >= 0 ? slot : -slot - 2);
          });
      Intrinsics.define(
          segmentsPrototype,
          r.iteratorKey,
          new Builtin(
              r,
              "[Symbol.iterator]",
              0,
              (self, args) -> {
                if (!(self instanceof Segments segments)) throw type();
                JsObject it = new JsObject(r, r.iterators());
                int[] index = {0};
                r.method(
                    it,
                    "next",
                    0,
                    (receiver, a) -> {
                      if (receiver != it) throw type();
                      return index[0] + 1 >= segments.offsets.size()
                          ? r.iteration(UNDEFINED, true)
                          : r.iteration(segments.piece(index[0]++), false);
                    });
                return it;
              }),
          PropertyAttributes.METHOD);
    }
    return segmentsPrototype;
  }

  final class Segments extends JsObject {
    final String input;
    final boolean word;
    final List<Integer> offsets = new ArrayList<>();

    Segments(String input, String granularity, Locale locale) {
      super(r, segmentsPrototype());
      this.input = input;
      word = granularity.equals("word");
      BreakIterator graphemes = BreakIterator.getCharacterInstance(locale);
      graphemes.setText(input);
      BreakIterator boundaries =
          switch (granularity) {
            case "word" -> BreakIterator.getWordInstance(locale);
            case "sentence" -> BreakIterator.getSentenceInstance(locale);
            default -> graphemes;
          };
      if (boundaries != graphemes) boundaries.setText(input);
      offsets.add(0);
      for (int end = boundaries.next(); end != BreakIterator.DONE; end = boundaries.next()) {
        r.tick();
        if (boundaries == graphemes || graphemes.isBoundary(end)) offsets.add(end);
      }
    }

    JsObject piece(int slot) {
      int start = offsets.get(slot);
      String text = input.substring(start, offsets.get(slot + 1));
      JsObject result = obj();
      result.properties.put("segment", text);
      result.properties.put("index", (double) start);
      result.properties.put("input", input);
      if (word)
        result.properties.put("isWordLike", text.codePoints().anyMatch(Character::isLetterOrDigit));
      return result;
    }
  }

  JsObject obj() {
    return new JsObject(r, r.objectPrototype);
  }

  Intl(RuntimeRealm realm) {
    r = realm;
    intl = Intrinsics.namespace(r, "Intl");
    r.method(intl, "getCanonicalLocales", 1, (s, a) -> r.elements(tags(arg(a, 0)).toArray()));
    r.method(
        intl,
        "supportedValuesOf",
        1,
        (s, a) -> {
          TreeSet<String> values = new TreeSet<>();
          switch (string(arg(a, 0))) {
            case "currency" ->
                Currency.getAvailableCurrencies().forEach(c -> values.add(c.getCurrencyCode()));
            case "unit" -> values.addAll(List.of(UNITS.split(" ")));
            case "timeZone" -> values.addAll(TimeZoneId.primaryNames());
            case "calendar" -> {
              for (CalendarSystem calendar : CalendarSystem.values()) values.add(calendar.id);
            }
            case "numberingSystem" -> values.addAll(Digits.ZERO.keySet());
            case "collation" -> values.addAll(List.of("emoji", "eor", "phonebk"));
            default -> throw bad();
          }
          return r.elements(values.toArray());
        });
    for (String k :
        "Locale NumberFormat Collator DateTimeFormat PluralRules ListFormat RelativeTimeFormat Segmenter DisplayNames DurationFormat"
            .split(" ")) install(k);
  }

  Locale asLocale(Object v) {
    return v instanceof IntlValue t && t.kind.equals("Locale")
        ? t.locale
        : IntlLocale.parse(string(v));
  }

  @Override
  public List<String> tags(Object v) {
    if (v == UNDEFINED) return List.of();
    if (v instanceof String || v instanceof IntlValue t && t.kind.equals("Locale"))
      return List.of(asLocale(v).toLanguageTag());
    JsObject list = r.box(v);
    Set<String> out = new LinkedHashSet<>();
    long length = r.lengthOf(list);
    for (long i = 0; i < length; i++) {
      r.tick();
      String key = Long.toString(i);
      if (!list.has(key)) continue;
      Object tag = r.read(list, key);
      if (!(tag instanceof String || tag instanceof JsObject)) throw type();
      out.add(asLocale(tag).toLanguageTag());
    }
    return List.copyOf(out);
  }

  static class Available {
    static final Set<String> LANG = new HashSet<>();

    static {
      for (Locale l : Locale.getAvailableLocales()) LANG.add(l.getLanguage());
    }
  }

  JsObject options(Object v, boolean coerce) {
    if (v == UNDEFINED) return new JsObject(r, null);
    return coerce ? r.box(v) : r.requireObject(v);
  }

  String opt(JsObject o, String key, String def, String choices) {
    Object v = r.read(o, key);
    if (v == UNDEFINED) return def;
    String s = string(v);
    if (choices != null && !List.of(choices.split(" ")).contains(s)) throw bad();
    return s;
  }

  void matcher(JsObject options, String property, String alternative) {
    String mode = opt(options, property, "best fit", null);
    if (!mode.equals("best fit") && !mode.equals(alternative)) throw bad();
  }

  IntlValue check(Object v, String kind) {
    if (v instanceof IntlValue t && t.kind.equals(kind)) return t;
    throw type();
  }

  @Override
  public Object localTemporal(TemporalFields t, Object[] args) {
    if (t.duration() != null)
      return IntlDurationFormat.duration(
          new IntlValue(this, r.objectPrototype, "DurationFormat", arg(args, 0), arg(args, 1)),
          t,
          null);
    IntlValue formatter =
        new IntlValue(this, r.objectPrototype, "DateTimeFormat", arg(args, 0), arg(args, 1));
    if (t.kind().equals("PlainTime") && formatter.settings.containsKey("dateStyle")
        || Set.of("PlainDate", "PlainYearMonth", "PlainMonthDay").contains(t.kind())
            && formatter.settings.containsKey("timeStyle")) throw type();
    if (t.kind().equals("ZonedDateTime")) {
      if (formatter.explicitZone) throw type();
      formatter.settings.put("timeZone", t.zone().id());
    }
    return IntlDateTimeFormat.temporalDate(formatter, t, null);
  }

  @Override
  public Object localDate(double t, String method, Object[] args) {
    JsObject defaults =
        arg(args, 1) == UNDEFINED ? new JsObject(r, null) : new JsObject(r, r.box(args[1]));
    boolean date = !method.equals("toLocaleTimeString"),
        time = !method.equals("toLocaleDateString");
    boolean empty = true;
    for (String key :
        "weekday year month day dayPeriod hour minute second fractionalSecondDigits dateStyle timeStyle"
            .split(" ")) {
      if (r.read(defaults, key) == UNDEFINED) continue;
      if (!date && key.equals("dateStyle") || !time && key.equals("timeStyle")) throw type();
      boolean dateField = Set.of("weekday", "year", "month", "day", "dateStyle").contains(key);
      if (dateField ? date : time) empty = false;
    }
    if (empty) {
      if (date)
        for (String key : List.of("year", "month", "day")) defaults.properties.put(key, "numeric");
      if (time)
        for (String key : List.of("hour", "minute", "second"))
          defaults.properties.put(key, "numeric");
    }
    return IntlDateTimeFormat.date(
        new IntlValue(this, r.objectPrototype, "DateTimeFormat", arg(args, 0), defaults), t, null);
  }

  @Override
  public Object compare(String left, String right, Object[] args) {
    return new IntlValue(this, r.objectPrototype, "Collator", arg(args, 1), arg(args, 2))
        .run("compare", new Object[] {left, right});
  }

  @Override
  public Object format(Object v, Object[] args) {
    return IntlNumberFormat.numeric(
        new IntlValue(this, r.objectPrototype, "NumberFormat", arg(args, 0), arg(args, 1)),
        v,
        null);
  }

  private boolean inherits(Object self, JsObject prototype) {
    if (!(self instanceof JsObject obj)) return false;
    for (JsObject current = JsProxy.proto(obj); current != null; current = JsProxy.proto(current)) {
      r.tick();
      if (current == prototype) return true;
    }
    return false;
  }

  private IntlValue unwrap(Object self, String kind, JsObject prototype) {
    if (!(self instanceof IntlValue)
        && (kind.equals("NumberFormat") || kind.equals("DateTimeFormat"))
        && inherits(self, prototype)) self = r.read((JsObject) self, legacy);
    return check(self, kind);
  }

  void install(String k) {
    JsObject p = obj();
    prototypes.put(k, p);
    boolean loc = k.equals("Locale");
    NativeBody make = (s, a) -> new IntlValue(this, p, k, arg(a, 0), arg(a, 1));
    Builtin c =
        new Builtin(
            r,
            k,
            loc ? 1 : k.equals("DisplayNames") ? 2 : 0,
            switch (k) {
              case "Collator" -> make;
              case "NumberFormat", "DateTimeFormat" ->
                  (receiver, args) -> {
                    IntlValue value = new IntlValue(this, p, k, arg(args, 0), arg(args, 1));
                    if (!inherits(receiver, p)) return value;
                    JsObject desc = obj();
                    desc.properties.put("value", value);
                    PropertyDescriptors.define(r, (JsObject) receiver, legacy, desc);
                    return receiver;
                  };
              default ->
                  (s, a) -> {
                    throw type();
                  };
            });
    c.construct =
        (TargetConstructor)
            (target, args) -> {
              JsObject proto = p;
              if (target instanceof JsObject t && t != c) {
                proto =
                    r.read(t, "prototype") instanceof JsObject o
                        ? o
                        : RuntimeRealm.functionRealm(t).international().prototype(k);
              }
              return new IntlValue(this, proto, k, arg(args, 0), arg(args, 1));
            };
    Intrinsics.constructor(intl, k, c, p);
    Intrinsics.define(p, r.tagKey, "Intl." + k, PropertyAttributes.INFO);
    if (loc) {
      for (String name :
          "getCalendars getCollations getHourCycles getNumberingSystems getTextInfo getWeekInfo getTimeZones"
              .split(" ")) r.method(p, name, 0, (s, a) -> check(s, k).info(name));
      for (String method : List.of("maximize", "minimize"))
        r.method(
            p,
            method,
            0,
            (s, a) -> {
              Locale source = check(s, k).locale;
              Locale target =
                  method.equals("maximize")
                      ? LocaleData.maximize(source)
                      : LocaleData.minimize(source);
              return new IntlValue(this, p, k, target.toLanguageTag(), UNDEFINED);
            });
      r.method(p, "toString", 0, (s, a) -> check(s, k).locale.toLanguageTag());
      for (String n :
          "language script region variants baseName calendar collation firstDayOfWeek hourCycle caseFirst numeric numberingSystem"
              .split(" ")) Intrinsics.getter(p, n, (s, a) -> check(s, k).field(n));
      return;
    }
    r.method(
        c,
        "supportedLocalesOf",
        1,
        (s, a) -> {
          var list = tags(arg(a, 0));
          matcher(options(arg(a, 1), true), "localeMatcher", "lookup");
          return r.elements(
              list.stream()
                  .filter(t -> Available.LANG.contains(IntlLocale.parse(t).getLanguage()))
                  .toArray());
        });
    r.method(
        p,
        "resolvedOptions",
        0,
        (s, a) -> {
          JsObject out = obj();
          IntlValue receiver = unwrap(s, k, p);
          var options = receiver.settings;
          if (k.equals("NumberFormat")) {
            for (String key : NUMBER_KEYS)
              if (options.containsKey(key)) out.properties.put(key, options.get(key));
          } else if (k.equals("PluralRules")) {
            for (String key :
                "locale type notation compactDisplay minimumIntegerDigits minimumFractionDigits maximumFractionDigits minimumSignificantDigits maximumSignificantDigits pluralCategories roundingIncrement roundingMode roundingPriority trailingZeroDisplay"
                    .split(" ")) {
              if (key.equals("pluralCategories"))
                out.properties.put(key, r.elements(receiver.pluralRules.categories()));
              else if (options.containsKey(key)) out.properties.put(key, options.get(key));
            }
          } else if (k.equals("DateTimeFormat")) {
            for (String key :
                "locale calendar numberingSystem timeZone hourCycle hour12 weekday era year month day dayPeriod hour minute second fractionalSecondDigits timeZoneName dateStyle timeStyle"
                    .split(" "))
              if (options.containsKey(key)) out.properties.put(key, options.get(key));
          } else out.properties.putAll(options);
          return out;
        });
    if (List.of("NumberFormat", "Collator", "DateTimeFormat").contains(k)) {
      String n = k.equals("Collator") ? "compare" : "format";
      Intrinsics.getter(
          p,
          n,
          (s, a) -> {
            IntlValue v = unwrap(s, k, p);
            if (v.bound == null)
              v.bound =
                  new Builtin(
                      r, "", n.equals("compare") ? 2 : 1, (ignored, args) -> v.run(n, args));
            return v.bound;
          });
    }
    for (String n :
        (switch (k) {
              case "Collator" -> "";
              case "Segmenter" -> "segment";
              case "DisplayNames" -> "of";
              case "PluralRules" -> "select selectRange";
              case "NumberFormat", "DateTimeFormat" ->
                  "formatToParts formatRange formatRangeToParts";
              default -> "format formatToParts";
            })
            .split(" "))
      if (!n.isEmpty())
        r.method(
            p,
            n,
            n.contains("Range") || k.equals("RelativeTimeFormat") ? 2 : 1,
            (s, a) -> check(s, k).run(n, a));
  }
}
