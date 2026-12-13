package scriptajav;

import static scriptajav.Engine.*;

import java.math.*;
import java.text.*;
import java.time.*;
import java.util.*;
import scriptajav.Engine.Error;
import scriptajav.internal.locale.LocaleData;
import scriptajav.internal.locale.Plural;
import scriptajav.internal.time.CalendarMath;
import scriptajav.internal.time.DurationMath;
import scriptajav.internal.time.TimeZoneId;

/** Locale services backed by the JDK locale data. */
final class Intl implements Libraries.Locales, TimeValue.Formatter {
  static final class Factory implements Libraries.LocaleFactory {
    @Override
    public Intl create(Realm realm) {
      return new Intl(realm);
    }
  }

  final Realm r;
  final Obj intl;
  private final Map<String, Obj> prototypes = new HashMap<>();

  @Override
  public Obj prototype(String kind) {
    return prototypes.get(kind);
  }

  private final Symbol legacy = new Symbol("IntlLegacyConstructedSymbol");
  private static final String[] NUMBER_KEYS =
      "locale numberingSystem style currency currencyDisplay currencySign unit unitDisplay minimumIntegerDigits minimumFractionDigits maximumFractionDigits minimumSignificantDigits maximumSignificantDigits useGrouping notation compactDisplay signDisplay roundingIncrement roundingMode roundingPriority trailingZeroDisplay"
          .split(" ");

  private static final class EuropeanOrder {
    static final RuleBasedCollator PROTOTYPE = tailored("eor.txt");
  }

  private static final class EmojiOrder {
    static final RuleBasedCollator PROTOTYPE = tailored("emoji-order.txt");
  }

  private static RuleBasedCollator tailored(String resource) {
    // Apply the Latin tailoring to the JDK root order. ICU secondary and
    // tertiary relations use different separators in java.text.
    try (var input = Intl.class.getResourceAsStream(resource)) {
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

  private static class Digits {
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

  private static final String UNITS =
      "acre bit byte celsius centimeter day degree fahrenheit fluid-ounce foot gallon gigabit"
          + " gigabyte gram hectare hour inch kilobit kilobyte kilogram kilometer liter megabit"
          + " megabyte meter microsecond mile mile-scandinavian milliliter millimeter millisecond"
          + " minute month nanosecond ounce percent petabyte pound second stone terabit terabyte"
          + " week yard year";
  private static final String FIELDS =
      "years months weeks days hours minutes seconds milliseconds microseconds nanoseconds";

  private static final String[] DURATION_UNITS = FIELDS.split(" ");

  private static Error bad() {
    return new Error("RangeError", "Invalid internationalization option");
  }

  private static Error type() {
    return new Error("TypeError", "Invalid internationalization argument");
  }

  private Obj segmentsPrototype;

  private Obj segmentsPrototype() {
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
                Obj it = new Obj(r, r.iterators());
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
          Attributes.METHOD);
    }
    return segmentsPrototype;
  }

  private final class Segments extends Obj {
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

    Obj piece(int slot) {
      int start = offsets.get(slot);
      String text = input.substring(start, offsets.get(slot + 1));
      Obj result = obj();
      result.properties.put("segment", text);
      result.properties.put("index", (double) start);
      result.properties.put("input", input);
      if (word)
        result.properties.put("isWordLike", text.codePoints().anyMatch(Character::isLetterOrDigit));
      return result;
    }
  }

  Obj obj() {
    return new Obj(r, r.objectPrototype);
  }

  Intl(Realm realm) {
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
              for (CalendarMath calendar : CalendarMath.values()) values.add(calendar.id);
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

  static Locale parse(String tag) {
    if (!tag.matches("(?i)(?:[a-z]{2,3}|[a-z]{5,8})(?:-[a-z0-9]{1,8})*")) throw bad();
    Set<String> singles = new HashSet<>(), variants = new HashSet<>();
    boolean ext = false, language = true;
    for (String part : tag.toLowerCase(Locale.ROOT).split("-")) {
      if (language) {
        language = false;
        continue;
      }
      if (part.equals("x")) break;
      if (part.length() == 1) {
        if (!singles.add(part)) throw bad();
        ext = true;
      } else if (!ext
          && (part.length() >= 5 || part.length() == 4 && Character.isDigit(part.charAt(0)))
          && !variants.add(part)) throw bad();
    }
    if (tag.matches("(?i)en-gb-oed|sgn-(be-fr|be-nl|ch-de)")) throw bad();
    tag =
        switch (tag.toLowerCase(Locale.ROOT)) {
          case "cel-gaulish" -> "xtg";
          case "zh-guoyu" -> "zh";
          case "zh-hakka" -> "hak";
          case "zh-xiang" -> "hsn";
          default -> tag;
        };
    try {
      Locale l = new Locale.Builder().setLanguageTag(tag).build();
      if (tag.matches("(?i)[a-z]{2,3}-[a-z]{3}(-.*)?")) throw bad();
      return canonical(l);
    } catch (IllformedLocaleException e) {
      throw bad();
    }
  }

  private static final class CalendarNames {
    static final Map<String, String> entries = new HashMap<>();

    static {
      try (var in =
          new java.io.BufferedReader(
              new java.io.InputStreamReader(
                  Intl.class.getResourceAsStream("calendar-names.txt"),
                  java.nio.charset.StandardCharsets.UTF_8))) {
        for (String line; (line = in.readLine()) != null; ) {
          int sep = line.indexOf('\t');
          entries.put(line.substring(0, sep), line.substring(sep + 1));
        }
      } catch (java.io.IOException e) {
        throw new java.io.UncheckedIOException(e);
      }
    }
  }

  private static final class Aliases {
    static final Map<String, String> entries = new HashMap<>();

    static {
      try (var in =
          new java.io.BufferedReader(
              new java.io.InputStreamReader(
                  Intl.class.getResourceAsStream("locale-aliases.txt"),
                  java.nio.charset.StandardCharsets.UTF_8))) {
        for (String line; (line = in.readLine()) != null; ) {
          String[] parts = line.split("\t");
          entries.put(parts[0] + ":" + parts[1], parts[2]);
        }
      } catch (java.io.IOException e) {
        throw new java.io.UncheckedIOException(e);
      }
    }

    static String alias(String table, String key) {
      return entries.getOrDefault(table + ":" + key, key);
    }
  }

  private static String transformed(String extension) {
    String[] parts = extension.split("-");
    int i = 0;
    while (i < parts.length && !parts[i].matches("[a-z][0-9]")) i++;
    StringJoiner result = new StringJoiner("-");
    if (i != 0) {
      String tag = String.join("-", Arrays.copyOf(parts, i));
      result.add(parse(tag).toLanguageTag().toLowerCase(Locale.ROOT));
    }
    ArrayList<String> fields = new ArrayList<>();
    while (i < parts.length) {
      String key = parts[i++];
      if (!key.matches("[a-z][0-9]")) throw bad();
      int start = i;
      while (i < parts.length && parts[i].length() >= 3) i++;
      if (start == i) throw bad();
      String value = String.join("-", Arrays.copyOfRange(parts, start, i));
      if (key.equals("m0") && value.equals("names")) value = "prprname";
      fields.add(key + "-" + value);
    }
    fields.sort(Comparator.comparing(x -> x.substring(0, 2)));
    fields.forEach(result::add);
    return result.toString();
  }

  static Locale canonical(Locale locale) {
    Locale.Builder b = new Locale.Builder().setLocale(locale);
    String lang = locale.getLanguage(), region = locale.getCountry(), script = locale.getScript();
    if (!script.isEmpty()) b.setScript(Aliases.alias("script", script));
    String compound =
        region.isEmpty() ? null : Aliases.entries.get("language:" + lang + "_" + region);
    String replacement = compound == null ? Aliases.alias("language", lang) : compound;
    if (compound != null) region = "";
    if (!replacement.equals(lang)) {
      var target = Locale.forLanguageTag(replacement.replace('_', '-'));
      b.setLanguage(target.getLanguage());
      if (script.isEmpty()) b.setScript(target.getScript());
      if (region.isEmpty()) region = target.getCountry();
    }
    if (!region.isEmpty()) {
      String candidates = Aliases.alias("territory", region);
      if (candidates.contains(" ")) {
        String likely =
            LocaleData.maximize(new Locale.Builder().setLocale(b.build()).setRegion("").build())
                .getCountry();
        var options = List.of(candidates.split(" "));
        candidates = options.contains(likely) ? likely : options.getFirst();
      }
      region = candidates;
    }
    b.setRegion(region);
    if (locale.getExtension('t') != null)
      b.setExtension('t', transformed(locale.getExtension('t')));
    if (!locale.getVariant().isEmpty()) {
      var sorted = new TreeSet<>(List.of(locale.getVariant().toLowerCase(Locale.ROOT).split("_")));
      if (lang.equals("cel") && sorted.remove("gaulish")) b.setLanguage("xtg");
      if (lang.equals("art") && sorted.remove("lojban")) b.setLanguage("jbo");
      if (lang.equals("zh")) {
        sorted.remove("guoyu");
        if (sorted.remove("hakka")) b.setLanguage("hak");
        if (sorted.remove("xiang")) b.setLanguage("hsn");
      }
      if (lang.equals("hy")) {
        sorted.remove("arevela");
        if (sorted.remove("arevmda")) b.setLanguage("hyw");
      }
      if (sorted.remove("heploc")) {
        sorted.remove("hepburn");
        sorted.add("alalc97");
      }
      if (sorted.remove("polytoni")) sorted.add("polyton");
      b.setVariant(String.join("_", sorted));
    }
    for (String key : locale.getUnicodeLocaleKeys()) {
      String x = locale.getUnicodeLocaleType(key).toLowerCase(Locale.ROOT);
      if (x.equals("true") || x.equals("yes") && Set.of("kb", "kc", "kh", "kk", "kn").contains(key))
        x = "";
      if (key.equals("ca"))
        x =
            switch (x) {
              case "islamicc" -> "islamic-civil";
              case "ethiopic-amete-alem" -> "ethioaa";
              default -> x;
            };
      if (Character.isDigit(key.charAt(1))) throw bad();
      x =
          switch (key) {
            case "ms" -> x.equals("imperial") ? "uksystem" : x;
            case "ks" ->
                switch (x) {
                  case "primary" -> "level1";
                  case "tertiary" -> "level3";
                  default -> x;
                };
            case "sd", "rg" -> Aliases.alias("subdivision", x).split(" ")[0];
            case "tz" ->
                switch (x) {
                  case "eire" -> "iedub";
                  case "est" -> "papty";
                  case "gmt0" -> "gmt";
                  case "uct", "zulu" -> "utc";
                  default -> Aliases.alias("tz", x);
                };
            default -> x;
          };
      b.setUnicodeLocaleKeyword(key, x);
    }
    return b.build();
  }

  Locale asLocale(Object v) {
    return v instanceof Value t && t.kind.equals("Locale") ? t.locale : parse(string(v));
  }

  @Override
  public List<String> tags(Object v) {
    if (v == UNDEFINED) return List.of();
    if (v instanceof String || v instanceof Value t && t.kind.equals("Locale"))
      return List.of(asLocale(v).toLanguageTag());
    Obj list = r.box(v);
    Set<String> out = new LinkedHashSet<>();
    long length = r.lengthOf(list);
    for (long i = 0; i < length; i++) {
      r.tick();
      String key = Long.toString(i);
      if (!list.has(key)) continue;
      Object tag = r.read(list, key);
      if (!(tag instanceof String || tag instanceof Obj)) throw type();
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

  Obj options(Object v, boolean coerce) {
    if (v == UNDEFINED) return new Obj(r, null);
    return coerce ? r.box(v) : r.requireObject(v);
  }

  String opt(Obj o, String key, String def, String choices) {
    Object v = r.read(o, key);
    if (v == UNDEFINED) return def;
    String s = string(v);
    if (choices != null && !List.of(choices.split(" ")).contains(s)) throw bad();
    return s;
  }

  private void matcher(Obj options, String property, String alternative) {
    String mode = opt(options, property, "best fit", null);
    if (!mode.equals("best fit") && !mode.equals(alternative)) throw bad();
  }

  Value check(Object v, String kind) {
    if (v instanceof Value t && t.kind.equals(kind)) return t;
    throw type();
  }

  @Override
  public Object localTemporal(TimeValue t, Object[] args) {
    if (t.duration() != null)
      return new Value(r.objectPrototype, "DurationFormat", arg(args, 0), arg(args, 1))
          .duration(t, null);
    Value formatter = new Value(r.objectPrototype, "DateTimeFormat", arg(args, 0), arg(args, 1));
    if (t.kind().equals("PlainTime") && formatter.settings.containsKey("dateStyle")
        || Set.of("PlainDate", "PlainYearMonth", "PlainMonthDay").contains(t.kind())
            && formatter.settings.containsKey("timeStyle")) throw type();
    if (t.kind().equals("ZonedDateTime")) {
      if (formatter.explicitZone) throw type();
      formatter.settings.put("timeZone", t.zone().id());
    }
    return formatter.temporalDate(t, null);
  }

  @Override
  public Object localDate(double t, String method, Object[] args) {
    Obj defaults = arg(args, 1) == UNDEFINED ? new Obj(r, null) : new Obj(r, r.box(args[1]));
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
    return new Value(r.objectPrototype, "DateTimeFormat", arg(args, 0), defaults).date(t, null);
  }

  @Override
  public Object compare(String left, String right, Object[] args) {
    return new Value(r.objectPrototype, "Collator", arg(args, 1), arg(args, 2))
        .run("compare", new Object[] {left, right});
  }

  @Override
  public Object format(Object v, Object[] args) {
    return new Value(r.objectPrototype, "NumberFormat", arg(args, 0), arg(args, 1))
        .numeric(v, null);
  }

  private boolean inherits(Object self, Obj prototype) {
    if (!(self instanceof Obj obj)) return false;
    for (Obj current = Reflection.proto(obj);
        current != null;
        current = Reflection.proto(current)) {
      r.tick();
      if (current == prototype) return true;
    }
    return false;
  }

  private Value unwrap(Object self, String kind, Obj prototype) {
    if (!(self instanceof Value)
        && (kind.equals("NumberFormat") || kind.equals("DateTimeFormat"))
        && inherits(self, prototype)) self = r.read((Obj) self, legacy);
    return check(self, kind);
  }

  void install(String k) {
    Obj p = obj();
    prototypes.put(k, p);
    boolean loc = k.equals("Locale");
    NativeBody make = (s, a) -> new Value(p, k, arg(a, 0), arg(a, 1));
    Builtin c =
        new Builtin(
            r,
            k,
            loc ? 1 : k.equals("DisplayNames") ? 2 : 0,
            switch (k) {
              case "Collator" -> make;
              case "NumberFormat", "DateTimeFormat" ->
                  (receiver, args) -> {
                    Value value = new Value(p, k, arg(args, 0), arg(args, 1));
                    if (!inherits(receiver, p)) return value;
                    Obj desc = obj();
                    desc.properties.put("value", value);
                    r.define((Obj) receiver, legacy, desc);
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
              Obj proto = p;
              if (target instanceof Obj t && t != c) {
                proto =
                    r.read(t, "prototype") instanceof Obj o
                        ? o
                        : Realm.functionRealm(t).international().prototype(k);
              }
              return new Value(proto, k, arg(args, 0), arg(args, 1));
            };
    Intrinsics.constructor(intl, k, c, p);
    Intrinsics.define(p, r.tagKey, "Intl." + k, Attributes.INFO);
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
              return new Value(p, k, target.toLanguageTag(), UNDEFINED);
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
              list.stream().filter(t -> Available.LANG.contains(parse(t).getLanguage())).toArray());
        });
    r.method(
        p,
        "resolvedOptions",
        0,
        (s, a) -> {
          Obj out = obj();
          Value receiver = unwrap(s, k, p);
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
            Value v = unwrap(s, k, p);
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

  final class Value extends Obj implements Libraries.Localized {
    @Override
    public String kind() {
      return kind;
    }

    final String kind;
    Locale locale;
    Obj opts;
    Builtin bound;
    LinkedHashMap<String, Object> settings = new LinkedHashMap<>();

    String setting(String n, String def, String choices) {
      String s = opt(opts, n, def, choices);
      if (s != null) settings.put(n, s);
      return s;
    }

    String getOption(String n) {
      return (String) settings.get(n);
    }

    int digits(String n, int lo, int hi, int def) {
      Object x = r.read(opts, n);
      double d = x == UNDEFINED ? def : number(x);
      if (!(d >= lo && d <= hi)) throw bad();
      settings.put(n, Math.floor(d));
      return (int) d;
    }

    String key(String n) {
      return switch (n) {
        case "calendar" -> "ca";
        case "firstDayOfWeek" -> "fw";
        case "collation" -> "co";
        case "hourCycle" -> "hc";
        case "caseFirst" -> "kf";
        case "numeric" -> "kn";
        default -> "nu";
      };
    }

    Object info(String name) {
      Obj out = obj();
      String region = LocaleData.region(locale);
      Locale regional =
          LocaleData.replace(
              locale.stripExtensions(), locale.getLanguage(), locale.getScript(), region);
      switch (name) {
        case "getTimeZones" -> {
          if (locale.getCountry().isEmpty()) return UNDEFINED;
          return r.elements(LocaleData.zones(locale.getCountry()));
        }
        case "getTextInfo" -> {
          String direction = LocaleData.direction(locale);
          if (direction != null) out.properties.put("direction", direction);
          return out;
        }
        case "getWeekInfo" -> {
          int day = java.time.temporal.WeekFields.of(regional).getFirstDayOfWeek().getValue();
          Object override = field("firstDayOfWeek");
          int index = List.of("mon", "tue", "wed", "thu", "fri", "sat", "sun").indexOf(override);
          out.properties.put("firstDay", (double) (index < 0 ? day : index + 1));
          out.properties.put(
              "weekend",
              r.elements(
                  switch (region) {
                    case "IL",
                        "SA",
                        "EG",
                        "BH",
                        "QA",
                        "KW",
                        "DZ",
                        "IQ",
                        "JO",
                        "LY",
                        "OM",
                        "SD",
                        "SY",
                        "YE" ->
                        new Object[] {5d, 6d};
                    case "AF" -> new Object[] {4d, 5d};
                    case "IR" -> new Object[] {5d};
                    case "IN" -> new Object[] {7d};
                    default -> new Object[] {6d, 7d};
                  }));
          return out;
        }
        case "getCalendars" -> {
          Object ca = field("calendar");
          if (ca != UNDEFINED) return r.elements(new Object[] {ca});
          return r.elements(
              switch (region) {
                case "TH" -> new Object[] {"buddhist", "gregory"};
                case "IR", "AF" -> new Object[] {"persian", "gregory", "islamic"};
                case "SA" -> new Object[] {"islamic-umalqura", "gregory", "islamic"};
                case "JP" -> new Object[] {"gregory", "japanese"};
                case "TW" -> new Object[] {"gregory", "roc", "chinese"};
                case "CN" -> new Object[] {"gregory", "chinese"};
                case "IL" -> new Object[] {"gregory", "hebrew", "islamic", "islamic-civil"};
                default -> new Object[] {"gregory"};
              });
        }
        case "getCollations" -> {
          Object co = field("collation");
          return r.elements(
              co == UNDEFINED
                  ? locale.getLanguage().equals("de")
                      ? new Object[] {"emoji", "eor", "phonebk"}
                      : new Object[] {"emoji", "eor"}
                  : new Object[] {co});
        }
        case "getNumberingSystems" -> {
          Object nu = field("numberingSystem");
          if (nu == UNDEFINED && locale.getLanguage().equals("ar") && locale.getCountry().isEmpty())
            return r.elements(new Object[] {"latn", "arab"});
          if (nu == UNDEFINED && locale.getLanguage().equals("hi"))
            return r.elements(new Object[] {"latn", "deva"});
          return r.elements(
              new Object[] {
                nu != UNDEFINED
                    ? nu
                    : locale.getLanguage().equals("ar")
                        ? "arab"
                        : switch (DecimalFormatSymbols.getInstance(locale).getZeroDigit()) {
                          case '٠' -> "arab";
                          case '۰' -> "arabext";
                          case '০' -> "beng";
                          default -> "latn";
                        }
              });
        }
        default -> {
          Object hc = field("hourCycle");
          boolean twelve =
              DateFormat.getTimeInstance(DateFormat.SHORT, regional) instanceof SimpleDateFormat f
                  && f.toPattern().contains("a");
          if (region.equals("001")) twelve = locale.getLanguage().matches("en|ar");
          if (region.equals("GB") || region.equals("FR") || region.equals("DE")) twelve = false;
          if (region.equals("US")
              || region.equals("AU")
              || region.equals("CA") && !locale.getLanguage().equals("fr")) twelve = true;
          return r.elements(new Object[] {hc != UNDEFINED ? hc : twelve ? "h12" : "h23"});
        }
      }
    }

    Object field(String n) {
      String v =
          switch (n) {
            case "baseName" -> locale.stripExtensions().toLanguageTag();
            case "language" -> locale.getLanguage().isEmpty() ? "und" : locale.getLanguage();
            case "region" -> locale.getCountry();
            case "variants" -> locale.getVariant().replace('_', '-');
            case "script" -> locale.getScript();
            default -> locale.getUnicodeLocaleType(key(n));
          };
      if (n.equals("numeric")) return "".equals(v) || "true".equals(v);
      return v == null || v.isEmpty() && Set.of("script", "region", "variants").contains(n)
          ? UNDEFINED
          : v;
    }

    Value(Obj p, String k, Object input, Object options) {
      super(r, p, EMPTY_PROPERTIES);
      kind = k;
      if (k.equals("Locale")) {
        if (!(input instanceof String || input instanceof Obj)) throw type();
        locale = asLocale(input);
        Obj opts = options(options, true);
        try {
          Locale.Builder b = new Locale.Builder().setLocale(locale);
          for (String n :
              "language script region variants calendar collation firstDayOfWeek hourCycle caseFirst numeric numberingSystem"
                  .split(" ")) {
            Object v = r.read(opts, n);
            if (v == UNDEFINED) continue;
            String x = n.equals("numeric") ? (truth(v) ? "" : "false") : string(v);
            switch (n) {
              case "language" -> {
                if (!x.matches("[a-zA-Z]{2,3}|[a-zA-Z]{5,8}")) throw bad();
                b.setLanguage(x);
              }
              case "variants" -> {
                String[] items = x.toLowerCase(Locale.ROOT).split("-", -1);
                Set<String> seen = new HashSet<>();
                for (var part : items)
                  if (!part.matches("[a-z0-9]{5,8}|[0-9][a-z0-9]{3}") || !seen.add(part))
                    throw bad();
                b.setVariant(String.join("_", items));
              }
              case "script" -> {
                if (x.isEmpty()) throw bad();
                b.setScript(x);
              }
              case "region" -> {
                if (x.isEmpty()) throw bad();
                b.setRegion(x);
              }
              default -> {
                if (n.equals("hourCycle") && !x.matches("h11|h12|h23|h24")
                    || n.equals("caseFirst") && !x.matches("upper|lower|false")) throw bad();
                if (n.equals("firstDayOfWeek") && x.matches("[0-7]"))
                  x =
                      List.of("sun", "mon", "tue", "wed", "thu", "fri", "sat", "sun")
                          .get(Integer.parseInt(x));
                if (!n.equals("numeric") && !x.matches("(?i)[a-z0-9]{3,8}(-[a-z0-9]{3,8})*"))
                  throw bad();
                b.setUnicodeLocaleKeyword(key(n), x.toLowerCase(Locale.ROOT));
              }
            }
          }
          locale = canonical(b.build());
        } catch (IllformedLocaleException e) {
          throw bad();
        }
        return;
      }
      var list = tags(input);
      opts =
          options(
              options,
              List.of(
                      "DateTimeFormat",
                      "Collator",
                      "PluralRules",
                      "NumberFormat",
                      "RelativeTimeFormat")
                  .contains(k));
      matcher(opts, "localeMatcher", "lookup");
      locale =
          list.stream()
              .map(Intl::parse)
              .filter(l -> Available.LANG.contains(l.getLanguage()))
              .findFirst()
              .orElse(Locale.getDefault(Locale.Category.FORMAT));
      settings.put("locale", locale.toLanguageTag());
      switch (k) {
        case "Collator" -> collationOptions();
        case "ListFormat" -> {
          setting("type", "conjunction", "conjunction disjunction unit");
          style("long");
        }
        case "RelativeTimeFormat" -> {
          numbering();
          style("long");
          setting("numeric", "always", "always auto");
          settings.putLast("numberingSystem", getOption("numberingSystem"));
        }
        case "Segmenter" -> setting("granularity", "grapheme", "grapheme word sentence");
        case "DisplayNames" -> {
          style("long");
          if (setting("type", null, "language region script currency calendar dateTimeField")
              == null) throw type();
          setting("fallback", "code", "code none");
          setting("languageDisplay", "dialect", "dialect standard");
        }
        case "DurationFormat" -> {
          numbering();
          String st = setting("style", "short", "long short narrow digital");
          boolean chain = false;
          for (int i = 0; i < DURATION_UNITS.length; i++) {
            String field = DURATION_UNITS[i];
            boolean clock = i >= 4 && i <= 6, sub = i >= 7;
            String allowed =
                "long short narrow" + (clock ? " numeric 2-digit" : sub ? " numeric" : "");
            String mode = opt(opts, field, null, allowed);
            String display = mode == null ? "auto" : "always";
            if (mode == null) {
              if (st.equals("digital")) {
                mode = i < 4 ? "short" : "numeric";
                if (clock) display = "always";
              } else mode = chain ? "numeric" : st;
            }
            boolean numeric = mode.equals("numeric") || mode.equals("2-digit");
            if (chain && !numeric) throw bad();
            if (chain && clock) mode = "2-digit";
            if (sub && numeric) display = "auto";
            settings.put(field, mode);
            String show = setting(field + "Display", display, "always auto");
            if (sub && numeric && show.equals("always")) throw bad();
            chain = numeric;
          }
          Object precision = r.read(opts, "fractionalDigits");
          if (precision != UNDEFINED)
            settings.put("fractionalDigits", (double) boundDigit(precision, 0, 9, 0));
        }
        case "DateTimeFormat" -> dateOptions();
        default -> numericOptions();
      }
      // Keep the resolved settings without retaining the caller's options graph.
      opts = null;
    }

    void style(String def) {
      setting("style", def, "long short narrow");
    }

    void flag(String name, boolean def) {
      Object v = r.read(opts, name);
      settings.put(name, v == UNDEFINED ? def : truth(v));
    }

    void numbering() {
      if (kind.equals("NumberFormat")
          || kind.equals("RelativeTimeFormat")
          || kind.equals("DurationFormat")) {
        String ext = locale.getUnicodeLocaleType("nu");
        String requested = opt(opts, "numberingSystem", null, null);
        if (requested != null && !requested.matches("[A-Za-z0-9]{3,8}(-[A-Za-z0-9]{3,8})*"))
          throw bad();
        locale = locale.stripExtensions();
        String nu =
            requested != null && Digits.ZERO.containsKey(requested)
                ? requested
                : ext != null && Digits.ZERO.containsKey(ext) ? ext : "latn";
        if (ext != null && nu.equals(ext))
          locale = new Locale.Builder().setLocale(locale).setUnicodeLocaleKeyword("nu", nu).build();
        settings.put("locale", locale.toLanguageTag());
        settings.put("numberingSystem", nu);
        return;
      }
      String nu = setting("numberingSystem", "latn", null);
      if (!nu.matches("[A-Za-z0-9]{3,8}(-[A-Za-z0-9]{3,8})*")) throw bad();
    }

    boolean supportedCollation(String co) {
      return "emoji".equals(co)
          || "eor".equals(co)
          || "phonebk".equals(co) && locale.getLanguage().equals("de");
    }

    void collationOptions() {
      String usage = setting("usage", "sort", "sort search");
      String co = opt(opts, "collation", null, null);
      if (co != null && !co.matches("[a-zA-Z0-9]{3,8}(-[a-zA-Z0-9]{3,8})*")) throw bad();
      String ext = locale.getUnicodeLocaleType("co"),
          kn = locale.getUnicodeLocaleType("kn"),
          kf = locale.getUnicodeLocaleType("kf");
      if (!supportedCollation(co)) co = supportedCollation(ext) ? ext : "default";
      if (usage.equals("search")) co = "default";
      boolean numeric = "".equals(kn) || "true".equals(kn);
      Object v = r.read(opts, "numeric");
      if (v != UNDEFINED) numeric = truth(v);
      String first = opt(opts, "caseFirst", null, "upper lower false");
      if (first == null) first = kf != null && kf.matches("upper|lower|false") ? kf : "false";
      var builder = new Locale.Builder().setLocale(locale.stripExtensions());
      if (co.equals(ext) && !co.equals("default")) builder.setUnicodeLocaleKeyword("co", co);
      if (kn != null
          && (numeric && (kn.isEmpty() || kn.equals("true")) || !numeric && kn.equals("false")))
        builder.setUnicodeLocaleKeyword("kn", numeric ? "" : "false");
      if (first.equals(kf)) builder.setUnicodeLocaleKeyword("kf", first);
      locale = builder.build();
      settings.put("locale", locale.toLanguageTag());
      setting("sensitivity", "variant", "base accent case variant");
      flag("ignorePunctuation", locale.getLanguage().equals("th"));
      settings.put("collation", co);
      settings.put("numeric", numeric);
      settings.put("caseFirst", first);
    }

    String collationText(String value) {
      if (Boolean.TRUE.equals(settings.get("ignorePunctuation")))
        value = value.replaceAll("[\\p{P}\\p{Z}]", "");
      if (locale.getLanguage().equals("de")
          && (getOption("usage").equals("search") || getOption("collation").equals("phonebk"))) {
        value =
            Normalizer.normalize(value, Normalizer.Form.NFC)
                .replace("ä", "ae")
                .replace("ö", "oe")
                .replace("ü", "ue")
                .replace("Ä", "AE")
                .replace("Ö", "OE")
                .replace("Ü", "UE");
      }
      if (getOption("sensitivity").equals("case"))
        value = Normalizer.normalize(value, Normalizer.Form.NFD).replaceAll("\\p{M}", "");
      return value;
    }

    private static final java.util.regex.Pattern RUNS =
        java.util.regex.Pattern.compile("[0-9]+|[^0-9]+");

    private int collate(Collator c, String a, String b) {
      if (Boolean.TRUE.equals(settings.get("numeric"))) {
        var x = RUNS.matcher(a);
        var y = RUNS.matcher(b);
        while (x.find()) {
          if (!y.find()) return 1;
          String u = x.group(), v = y.group();
          int order;
          if (u.charAt(0) >= '0'
              && u.charAt(0) <= '9'
              && v.charAt(0) >= '0'
              && v.charAt(0) <= '9') {
            int i = 0, j = 0;
            while (i < u.length() && u.charAt(i) == '0') i++;
            while (j < v.length() && v.charAt(j) == '0') j++;
            order = Integer.compare(u.length() - i, v.length() - j);
            if (order == 0) order = u.substring(i).compareTo(v.substring(j));
          } else order = c.compare(u, v);
          if (order != 0) return order;
        }
        return y.find() ? -1 : 0;
      }
      return c.compare(a, b);
    }

    Plural pluralRules;

    void numericOptions() {
      boolean plural = kind.equals("PluralRules");
      int places = 3;
      if (plural) {
        String type = setting("type", "cardinal", "cardinal ordinal");
        setting("notation", "standard", "standard scientific engineering compact");
        setting("compactDisplay", "short", "short long");
        pluralRules = Plural.forLocale(locale, type);
      } else {
        numbering();
        String style = setting("style", "decimal", "decimal percent currency unit");
        String currency = opt(opts, "currency", null, null);
        if (currency == null && style.equals("currency")) throw type();
        if (currency != null && !currency.matches("[a-zA-Z]{3}")) throw bad();
        if (style.equals("currency")) {
          currency = currency.toUpperCase(Locale.ROOT);
          settings.put("currency", currency);
          places = 2;
          try {
            places = Math.max(0, Currency.getInstance(currency).getDefaultFractionDigits());
          } catch (IllegalArgumentException ignored) {
          }
        }
        if (style.equals("percent")) places = 0;
        setting("currencyDisplay", "symbol", "code symbol narrowSymbol name");
        setting("currencySign", "standard", "standard accounting");
        String unit = opt(opts, "unit", null, null);
        if (unit == null && style.equals("unit")) throw type();
        if (unit != null) {
          String[] parts = unit.split("-per-", -1);
          if (parts.length > 2) throw bad();
          for (String part : parts) if (!List.of(UNITS.split(" ")).contains(part)) throw bad();
          if (style.equals("unit")) settings.put("unit", unit);
        }
        setting("unitDisplay", "short", "short narrow long");
        String notation =
            setting("notation", "standard", "standard scientific engineering compact");
        if (!style.equals("currency")) {
          settings.remove("currencySign");
          settings.remove("currencyDisplay");
        } else if (!notation.equals("standard")) places = 3;
        if (!style.equals("unit")) settings.remove("unitDisplay");
      }
      digits("minimumIntegerDigits", 1, 21, 1);
      Object min = r.read(opts, "minimumFractionDigits"),
          max = r.read(opts, "maximumFractionDigits"),
          ms = r.read(opts, "minimumSignificantDigits"),
          xs = r.read(opts, "maximumSignificantDigits");
      int step = digits("roundingIncrement", 1, 5000, 1);
      if (!List.of(1, 2, 5, 10, 20, 25, 50, 100, 200, 250, 500, 1000, 2000, 2500, 5000)
          .contains(step)) throw bad();
      setting(
          "roundingMode",
          "halfExpand",
          "ceil floor expand trunc halfCeil halfFloor halfExpand halfTrunc halfEven");
      String priority = setting("roundingPriority", "auto", "auto morePrecision lessPrecision");
      setting("trailingZeroDisplay", "auto", "auto stripIfInteger");
      if (ms != UNDEFINED || xs != UNDEFINED || !priority.equals("auto")) {
        if (step != 1) throw type();
        int m = boundDigit(ms, 1, 21, 1);
        settings.put("minimumSignificantDigits", (double) m);
        settings.put("maximumSignificantDigits", (double) boundDigit(xs, m, 21, 21));
      }
      if (!settings.containsKey("minimumSignificantDigits") || !priority.equals("auto")) {
        int lower =
            boundDigit(
                min,
                0,
                100,
                "currency".equals(settings.get("style"))
                        && "standard".equals(settings.get("notation"))
                    ? places
                    : 0);
        int upper = boundDigit(max, 0, 100, step != 1 ? lower : Math.max(places, lower));
        if (min == UNDEFINED) lower = Math.min(lower, upper);
        if (lower > upper || step != 1 && lower != upper) throw bad();
        settings.put("minimumFractionDigits", (double) lower);
        settings.put("maximumFractionDigits", (double) upper);
      }
      if (!plural) setting("compactDisplay", "short", "short long");
      boolean compact = "compact".equals(settings.get("notation"));
      if (!compact) settings.remove("compactDisplay");
      if (compact
          && priority.equals("auto")
          && ms == UNDEFINED
          && xs == UNDEFINED
          && min == UNDEFINED
          && max == UNDEFINED) {
        settings.put("minimumSignificantDigits", 1d);
        settings.put("maximumSignificantDigits", 2d);
        settings.put("minimumFractionDigits", 0d);
        settings.put("maximumFractionDigits", 0d);
        settings.put("roundingPriority", "morePrecision");
      }
      if (plural) return;
      String defaultGroup = compact ? "min2" : "auto";
      Object group = r.read(opts, "useGrouping");
      String grouping =
          group == UNDEFINED
              ? defaultGroup
              : !truth(group) ? "false" : Boolean.TRUE.equals(group) ? "always" : string(group);
      if (!grouping.matches("true|false|auto|min2|always")) throw bad();
      settings.put(
          "useGrouping",
          group != UNDEFINED && !truth(group)
              ? false
              : grouping.matches("true|false") ? defaultGroup : grouping);
      setting("signDisplay", "auto", "auto never always exceptZero negative");
    }

    int boundDigit(Object value, int lo, int hi, int def) {
      if (value == UNDEFINED) return def;
      double d = number(value);
      if (!(d >= lo && d <= hi)) throw bad();
      return (int) d;
    }

    boolean defaultDate, explicitZone, twelveHour;
    String hourCycle;

    String calendarName(String value) {
      if (value == null) return null;
      try {
        return CalendarMath.parse(value).id;
      } catch (DateTimeException e) {
        return null;
      }
    }

    void dateOptions() {
      String calExt = calendarName(locale.getUnicodeLocaleType("ca"));
      String numExt = locale.getUnicodeLocaleType("nu");
      String hcExt = locale.getUnicodeLocaleType("hc");
      if (hcExt != null && !hcExt.matches("h11|h12|h23|h24")) hcExt = null;
      if (numExt != null && !Digits.ZERO.containsKey(numExt)) numExt = null;
      String cal = opt(opts, "calendar", null, null);
      if (cal != null && !cal.matches("[a-zA-Z0-9]{3,8}(-[a-zA-Z0-9]{3,8})*")) throw bad();
      cal = calendarName(cal);
      if (cal == null) cal = calExt == null ? "gregory" : calExt;
      String num = opt(opts, "numberingSystem", null, null);
      if (num != null && !num.matches("[a-zA-Z0-9]{3,8}(-[a-zA-Z0-9]{3,8})*")) throw bad();
      if (num == null || !Digits.ZERO.containsKey(num)) num = numExt == null ? "latn" : numExt;
      Object hour = r.read(opts, "hour12");
      String cycle = opt(opts, "hourCycle", null, "h11 h12 h23 h24");
      if (cycle == null) cycle = hcExt;
      if (hour != UNDEFINED)
        cycle = truth(hour) ? (locale.getLanguage().equals("ja") ? "h11" : "h12") : "h23";
      Locale.Builder selected = new Locale.Builder().setLocale(locale.stripExtensions());
      if (cal.equals(calExt)) selected.setUnicodeLocaleKeyword("ca", cal);
      if (num.equals(numExt)) selected.setUnicodeLocaleKeyword("nu", num);
      if (hcExt != null && hcExt.equals(cycle) && hour == UNDEFINED)
        selected.setUnicodeLocaleKeyword("hc", cycle);
      locale = selected.build();
      settings.put("locale", locale.toLanguageTag());
      settings.put("numberingSystem", num);
      settings.put("calendar", cal);
      String zone = setting("timeZone", null, null);
      explicitZone = zone != null;
      if (!explicitZone) {
        zone = ZoneId.systemDefault().getId();
        settings.put("timeZone", zone);
      }
      try {
        settings.put("timeZone", TimeZoneId.parse(zone).id());
      } catch (DateTimeException e) {
        throw bad();
      }
      boolean components = false;
      for (String n :
          "weekday era year month day dayPeriod hour minute second fractionalSecondDigits timeZoneName"
              .split(" ")) {
        if (n.equals("fractionalSecondDigits")) {
          Object v = r.read(opts, n);
          if (v != UNDEFINED) {
            settings.put(n, (double) boundDigit(v, 1, 3, 0));
            components = true;
          }
          continue;
        }
        if (setting(
                n,
                null,
                switch (n) {
                  case "weekday", "era", "dayPeriod" -> "long short narrow";
                  case "month" -> "numeric 2-digit long short narrow";
                  case "timeZoneName" ->
                      "long short shortOffset longOffset shortGeneric longGeneric";
                  default -> "numeric 2-digit";
                })
            != null) components = true;
      }
      matcher(opts, "formatMatcher", "basic");
      String ds = setting("dateStyle", null, "full long medium short"),
          ts = setting("timeStyle", null, "full long medium short");
      defaultDate =
          ds == null
              && ts == null
              && Collections.disjoint(
                  settings.keySet(),
                  List.of(
                      "weekday",
                      "year",
                      "month",
                      "day",
                      "dayPeriod",
                      "hour",
                      "minute",
                      "second",
                      "fractionalSecondDigits"));
      if (ds != null || ts != null) {
        if (components) throw type();
      } else if (defaultDate)
        for (String n : List.of("year", "month", "day")) settings.put(n, "numeric");
      if (cycle == null)
        cycle =
            DateFormat.getTimeInstance(DateFormat.SHORT, locale) instanceof SimpleDateFormat f
                    && f.toPattern().contains("a")
                ? "h12"
                : "h23";
      hourCycle = cycle;
      twelveHour = cycle.startsWith("h1");
      if (settings.containsKey("hour") || ts != null) {
        settings.put("hourCycle", cycle);
        settings.put("hour12", twelveHour);
      }
    }

    String temporalDate(TimeValue t, List<Obj> parts) {
      String kind = t.kind();
      boolean instant = t.epoch() != null,
          time = kind.equals("PlainTime"),
          ym = kind.equals("PlainYearMonth"),
          md = kind.equals("PlainMonthDay");
      if ((!instant || kind.equals("ZonedDateTime"))
          && !time
          && (ym || md || t.calendar() != CalendarMath.ISO8601)
          && !t.calendar().id.equals(getOption("calendar"))) throw bad();
      boolean clock = instant || time || kind.equals("PlainDateTime");

      Instant point =
          instant
              ? t.epoch()
              : (time
                      ? LocalDate.of(1970, 1, 1).atTime(t.dateTime().toLocalTime())
                      : clock ? t.dateTime() : t.dateTime().toLocalDate().atTime(12, 0))
                  .toInstant(ZoneOffset.UTC);
      Map<String, Object> fields = new LinkedHashMap<>(settings);
      if (!instant) {
        fields.remove("timeZoneName");
        fields.put("timeZone", "UTC");
      }
      boolean defaults =
          defaultDate
              || Collections.disjoint(
                  fields.keySet(),
                  List.of(
                      "year",
                      "month",
                      "day",
                      "weekday",
                      "hour",
                      "minute",
                      "second",
                      "fractionalSecondDigits",
                      "dayPeriod",
                      "timeStyle",
                      "dateStyle"));
      if (defaults && !time)
        for (String n : List.of("year", "month", "day")) fields.put(n, "numeric");
      if (!clock)
        for (String n :
            List.of(
                "hour",
                "minute",
                "second",
                "dayPeriod",
                "fractionalSecondDigits",
                "timeStyle",
                "hour12")) fields.remove(n);
      if (time)
        for (String n : List.of("year", "month", "day", "era", "weekday", "dateStyle"))
          fields.remove(n);
      if (ym || md) {
        fields.remove("weekday");
        fields.remove(ym ? "day" : "year");
        if (md) fields.remove("era");
        if (fields.remove("dateStyle") instanceof String style) {
          fields.put(
              "month",
              switch (style) {
                case "medium" -> "short";
                case "short" -> "numeric";
                default -> "long";
              });
          fields.put(ym ? "year" : "day", "numeric");
        }
      }
      if (defaults && clock) {
        for (String n : List.of("hour", "minute", "second")) fields.put(n, "numeric");
        fields.put("hour12", twelveHour);
        fields.put("hourCycle", hourCycle);
        if (kind.equals("ZonedDateTime")) fields.putIfAbsent("timeZoneName", "short");
      }
      if (Collections.disjoint(
          fields.keySet(),
          List.of(
              "year",
              "month",
              "day",
              "weekday",
              "era",
              "hour",
              "minute",
              "second",
              "fractionalSecondDigits",
              "dayPeriod",
              "timeStyle",
              "dateStyle",
              "timeZoneName"))) throw type();
      return renderDate(point.toEpochMilli(), fields, parts);
    }

    String date(Object x, List<Obj> parts) {
      if (x instanceof TimeValue t) {
        if (t.kind().equals("Duration") || t.kind().equals("ZonedDateTime")) throw type();
        return temporalDate(t, parts);
      }
      double d = x == UNDEFINED ? System.currentTimeMillis() : number(x);
      if (!(Math.abs(d) <= 8.64e15)) throw bad();
      return renderDate((long) d, settings, parts);
    }

    String renderDate(long d, Map<String, Object> fields, List<Obj> parts) {
      String nu = getOption("numberingSystem");
      boolean period =
          fields.containsKey("dayPeriod")
              && (!fields.containsKey("hour") || Boolean.TRUE.equals(fields.get("hour12")));
      boolean fraction = fields.containsKey("fractionalSecondDigits");
      boolean english = locale.getLanguage().equals("en");
      int ds = dateStyle(fields, "dateStyle"), ts = dateStyle(fields, "timeStyle");
      DateFormat f;
      if (ds >= 0 || ts >= 0)
        f =
            ds < 0
                ? DateFormat.getTimeInstance(ts, locale)
                : ts < 0
                    ? DateFormat.getDateInstance(ds, locale)
                    : DateFormat.getDateTimeInstance(ds, ts, locale);
      else {
        String patternOrder =
            DateFormat.getDateInstance(DateFormat.SHORT, locale)
                    instanceof SimpleDateFormat shortDate
                ? shortDate.toPattern()
                : "y/M/d";
        String separator =
            patternOrder.contains(".") ? "." : patternOrder.contains("-") ? "-" : "/";
        boolean namedMonth =
            Set.of("short", "long", "narrow").contains(Objects.toString(fields.get("month"), ""));
        if (namedMonth) separator = " ";
        StringJoiner date = new StringJoiner(separator), time = new StringJoiner(":");
        List<String> order = new ArrayList<>(List.of("year", "month", "day"));
        order.sort(
            Comparator.comparingInt(
                n -> patternOrder.indexOf(n.equals("month") ? 'M' : n.charAt(0))));
        for (String n : order) {
          String v = (String) fields.get(n);
          if (v != null)
            date.add(
                switch (n) {
                  case "month" ->
                      switch (v) {
                        case "long" -> "MMMM";
                        case "short" -> "MMM";
                        case "2-digit" -> "MM";
                        default -> "M";
                      };
                  case "year" -> v.equals("2-digit") ? "yy" : "y";
                  default -> v.equals("2-digit") ? "dd" : "d";
                });
        }
        boolean twelve = Boolean.TRUE.equals(fields.get("hour12"));
        String dateText = date.toString();
        if (english
            && namedMonth
            && fields.containsKey("day")
            && fields.containsKey("year")
            && dateText.contains(" ")) {
          int space = dateText.lastIndexOf(' ');
          dateText = dateText.substring(0, space) + "," + dateText.substring(space);
        }
        if (fields.containsKey("hour")) {
          String hour =
              switch (Objects.toString(fields.get("hourCycle"), twelve ? "h12" : "h23")) {
                case "h11" -> "K";
                case "h12" -> "h";
                case "h24" -> "k";
                default -> "H";
              };
          time.add(!twelve || "2-digit".equals(fields.get("hour")) ? hour + hour : hour);
        }
        if (fields.containsKey("minute")) time.add("mm");
        if (fields.containsKey("second"))
          time.add(time.length() > 0 || "2-digit".equals(fields.get("second")) ? "ss" : "s");
        String timeText = time.toString();
        if (fraction)
          timeText +=
              (timeText.isEmpty()
                      ? ""
                      : "arab".equals(nu)
                          ? "٫"
                          : String.valueOf(
                              DecimalFormatSymbols.getInstance(locale).getDecimalSeparator()))
                  + "SSS";
        String pattern =
            ((fields.containsKey("weekday")
                        ? ("short".equals(fields.get("weekday")) ? "EEE" : "EEEE")
                            + (date.length() == 0 ? "" : ", ")
                        : "")
                    + dateText
                    + (fields.containsKey("era") ? " G" : "")
                    + (date.length() > 0 && time.length() > 0 && locale.getLanguage().equals("en")
                        ? ", "
                        : " ")
                    + timeText
                    + (period
                        ? " a"
                        : twelve && fields.containsKey("hour")
                            ? (english && !"hanidec".equals(nu) ? "\u202fa" : " a")
                            : "")
                    + (fields.containsKey("timeZoneName")
                        ? "long".equals(fields.get("timeZoneName")) ? " zzzz" : " z"
                        : ""))
                .trim();
        f = new SimpleDateFormat(pattern, locale);
      }
      if (english && ts >= 0 && f instanceof SimpleDateFormat fmt) {
        String pattern = fmt.toPattern();
        if (!Boolean.TRUE.equals(fields.get("hour12")))
          pattern = pattern.replaceFirst("h+", "HH").replaceAll("[ \u202f]a", "");
        else pattern = pattern.replace(" a", "\u202fa");
        fmt.applyPattern(pattern);
      }
      if (f.getCalendar() instanceof GregorianCalendar g)
        g.setGregorianChange(new Date(Long.MIN_VALUE));
      TimeZoneId selectedZone = TimeZoneId.parse((String) fields.get("timeZone"));
      f.setTimeZone(selectedZone.javaZone());
      CalendarMath calendar = CalendarMath.parse(getOption("calendar"));
      boolean custom = calendar != CalendarMath.ISO8601 && calendar != CalendarMath.GREGORY;
      boolean numericZone =
          selectedZone.zone() instanceof ZoneOffset && fields.containsKey("timeZoneName");
      if (!numericZone && !custom && !fraction && !period && "latn".equals(nu))
        return formatted(f, new Date(d), parts);
      List<Obj> pieces = new ArrayList<>();
      formatted(f, new Date(d), pieces);
      if (custom)
        calendarParts(
            pieces, calendar, selectedZone.local(Instant.ofEpochMilli(d)).toLocalDate(), fields);
      StringBuilder out = new StringBuilder();
      for (Obj piece : pieces) {
        String value = (String) piece.get("value");
        String key = (String) piece.get("type");
        if (key.equals("fractionalSecond") && fraction)
          value = value.substring(0, ((Double) fields.get("fractionalSecondDigits")).intValue());
        if (period && key.equals("dayPeriod")) {
          var local = selectedZone.local(Instant.ofEpochMilli(d));
          String width = (String) fields.get("dayPeriod");
          value =
              java.time.format.DateTimeFormatter.ofPattern(
                      width.equals("narrow") ? "BBBBB" : width.equals("long") ? "BBBB" : "B",
                      locale)
                  .format(local);
          if (english && local.toLocalTime().equals(LocalTime.MIDNIGHT)) value = "at night";
        }
        if (numericZone && key.equals("timeZoneName")) {
          int minutes = selectedZone.seconds(Instant.ofEpochMilli(d)) / 60;
          value = "GMT";
          if (minutes != 0) {
            int magnitude = Math.abs(minutes);
            value += (minutes < 0 ? "-" : "+") + Integer.toString(magnitude / 60);
            if (magnitude % 60 != 0) value += String.format(Locale.ROOT, ":%02d", magnitude % 60);
          }
        }
        value = Digits.localize(value, nu);
        piece.properties.put("value", value);
        out.append(value);
      }
      if (parts != null) parts.addAll(pieces);
      return out.toString();
    }

    private void calendarParts(
        List<Obj> parts, CalendarMath calendar, LocalDate date, Map<String, Object> fields) {
      CalendarMath.Fields local = calendar.fields(date);
      int year = local.year(), month = local.month();
      String era = calendar.era(date, year);
      for (int i = 0; i < parts.size(); i++) {
        Obj piece = parts.get(i);
        String key = (String) piece.get("type");
        String value;
        switch (key) {
          case "year" -> {
            if (calendar.eastAsian()) {
              piece.properties.put("type", "relatedYear");
              if (locale.getLanguage().equals("zh")) {
                String name =
                    ""
                        + "甲乙丙丁戊己庚辛壬癸".charAt(Math.floorMod(year - 4, 10))
                        + "子丑寅卯辰巳午未申酉戌亥".charAt(Math.floorMod(year - 4, 12));
                parts.add(++i, part("yearName", name));
                parts.add(++i, part("literal", "年"));
              } else if (!fields.containsKey("month") && !fields.containsKey("day")) {
                String[] stems = "jia yi bing ding wu ji geng xin ren gui".split(" ");
                String[] branches = "zi chou yin mao chen si wu wei shen you xu hai".split(" ");
                parts.add(++i, part("literal", "("));
                parts.add(
                    ++i,
                    part(
                        "yearName",
                        stems[Math.floorMod(year - 4, 10)]
                            + "-"
                            + branches[Math.floorMod(year - 4, 12)]));
                parts.add(++i, part("literal", ")"));
              }
            }
            value = Integer.toString(era == null ? year : calendar.eraYear(era, year));
          }
          case "month" -> {
            String code = calendar.code(year, month);
            int number = Integer.parseInt(code.substring(1, 3));
            if (calendar.id.startsWith("islamic-")
                && ("long".equals(fields.get(key))
                    || Set.of("long", "full")
                        .contains(Objects.toString(fields.get("dateStyle"), "")))) {
              value =
                  java.time.format.DateTimeFormatter.ofPattern("MMMM", locale)
                      .format(java.time.chrono.HijrahDate.of(1440, month, 1));
            } else if (calendar.eastAsian()) value = number + (code.endsWith("L") ? "bis" : "");
            else if (calendar == CalendarMath.HEBREW)
              value =
                  code.endsWith("L")
                      ? "Adar I"
                      : List.of(
                              "Tishri", "Heshvan", "Kislev", "Tevet", "Shevat", "Adar", "Nisan",
                              "Iyar", "Sivan", "Tamuz", "Av", "Elul")
                          .get(number - 1);
            else if ("short".equals(fields.get(key)) || "long".equals(fields.get(key))) continue;
            else value = Integer.toString(month);
          }
          case "day" -> value = Integer.toString(local.day());
          case "era" -> {
            if (era == null) {
              parts.remove(i--);
              if (i >= 0 && parts.get(i).get("type").equals("literal")) parts.remove(i--);
              continue;
            }
            value = era.toUpperCase(Locale.ROOT);
          }
          default -> {
            continue;
          }
        }
        if ("2-digit".equals(fields.get(key))) value = ("0" + value).substring(value.length() - 1);
        piece.properties.put("value", value);
      }
    }

    int dateStyle(Map<String, Object> fields, String n) {
      return List.of("full", "long", "medium", "short")
          .indexOf(Objects.toString(fields.get(n), ""));
    }

    static int magnitude(BigDecimal value) {
      return value.signum() == 0 ? 0 : value.precision() - value.scale() - 1;
    }

    private record Rounded(
        Number number, boolean negative, boolean zero, int exponent, int minPlaces) {}

    private Rounded rounded(Object primitive) {

      double d = primitive instanceof BigInteger b ? b.doubleValue() : number(primitive);
      boolean negative = Double.compare(d, 0) < 0;
      String notation = getOption("notation"), style = getOption("style");
      boolean scientific = notation.equals("scientific") || notation.equals("engineering");
      boolean compact = notation.equals("compact");
      int exponent = 0;
      BigDecimal value = null;
      if (primitive instanceof BigInteger big) value = new BigDecimal(big);
      else if (Double.isFinite(d)) {
        if (primitive instanceof String text) {
          try {
            value = new BigDecimal(text.strip());
            if (d == 0 || Math.abs((long) value.scale()) > 10000) value = null;
          } catch (NumberFormatException ignored) {
          }
        }
        if (value == null) value = new BigDecimal(display(d));
      }
      Number num = d;
      boolean zero = d == 0;
      int minPlaces = 0;
      if (value != null) {
        boolean percent = "percent".equals(style);
        if (percent) value = value.movePointRight(2);
        int magnitude = magnitude(value);
        int width = notation.equals("scientific") ? 1 : 3;
        if (scientific) exponent = Math.floorDiv(magnitude, width) * width;
        if (compact) {
          width = Set.of("ja", "zh", "ko").contains(locale.getLanguage()) ? 4 : 3;
          exponent = Math.clamp(magnitude / width, 0, 4) * width;
          if (magnitude == 3 && locale.getLanguage().equals("ko")) exponent = 3;
          if (magnitude >= 3 && locale.getCountry().equals("IN"))
            exponent = Math.min(11, 3 + 2 * ((magnitude - 3) / 2));
          if (exponent == 3
              && locale.getLanguage().equals("de")
              && "short".equals(getOption("compactDisplay"))) exponent = 0;
        }
        BigDecimal rounded;
        for (int correction = 0; ; correction++) {
          BigDecimal scaled = value.scaleByPowerOfTen(-exponent);
          int mag = magnitude(scaled);
          int fraction = integer(settings.getOrDefault("maximumFractionDigits", 0d));
          int significant = integer(settings.getOrDefault("maximumSignificantDigits", 0d));
          int scale = significant - 1 - mag;
          boolean useSig =
              significant > 0
                  && (!settings.containsKey("maximumFractionDigits")
                      || ("morePrecision".equals(getOption("roundingPriority"))
                          ? scale >= fraction
                          : scale < fraction));
          if (!useSig) scale = fraction;
          int increment = integer(settings.get("roundingIncrement"));
          BigDecimal step = BigDecimal.valueOf(increment, scale);
          RoundingMode mode =
              switch (getOption("roundingMode")) {
                case "ceil" -> RoundingMode.CEILING;
                case "floor" -> RoundingMode.FLOOR;
                case "expand" -> RoundingMode.UP;
                case "trunc" -> RoundingMode.DOWN;
                case "halfEven" -> RoundingMode.HALF_EVEN;
                case "halfTrunc" -> RoundingMode.HALF_DOWN;
                case "halfCeil" -> negative ? RoundingMode.HALF_DOWN : RoundingMode.HALF_UP;
                case "halfFloor" -> negative ? RoundingMode.HALF_UP : RoundingMode.HALF_DOWN;
                default -> RoundingMode.HALF_UP;
              };
          rounded = scaled.divide(step, 0, mode).multiply(step).stripTrailingZeros();
          if (scientific && correction == 0 && magnitude(rounded) >= width) {
            exponent += width;
            continue;
          }
          minPlaces =
              useSig
                  ? Math.max(
                      0, integer(settings.get("minimumSignificantDigits")) - magnitude(rounded) - 1)
                  : integer(settings.get("minimumFractionDigits"));
          if (rounded.scale() <= 0 && "stripIfInteger".equals(getOption("trailingZeroDisplay")))
            minPlaces = 0;
          break;
        }
        zero = rounded.signum() == 0;

        if (percent) rounded = rounded.movePointLeft(2);
        num = rounded;
      }
      return new Rounded(num, negative, zero, exponent, minPlaces);
    }

    String numeric(Object x, List<Obj> parts) {
      String style = getOption("style");
      NumberFormat f =
          switch (style) {
            case "currency" -> NumberFormat.getCurrencyInstance(locale);
            case "percent" -> NumberFormat.getPercentInstance(locale);
            default ->
                "compact".equals(getOption("notation"))
                    ? NumberFormat.getCompactNumberInstance(
                        locale,
                        "long".equals(getOption("compactDisplay"))
                            ? NumberFormat.Style.LONG
                            : NumberFormat.Style.SHORT)
                    : NumberFormat.getNumberInstance(locale);
          };
      if (style.equals("currency"))
        try {
          f.setCurrency(Currency.getInstance(getOption("currency")));
        } catch (IllegalArgumentException e) {
          f = NumberFormat.getNumberInstance(locale);
        }
      var resultNumber = rounded(numericPrimitive(x));
      Number num = resultNumber.number;
      boolean negative = resultNumber.negative, zero = resultNumber.zero;
      int exponent = resultNumber.exponent, minPlaces = resultNumber.minPlaces;
      String notation = getOption("notation"), sign = getOption("signDisplay");
      boolean compact = notation.equals("compact");
      boolean scientific = notation.equals("scientific") || notation.equals("engineering");
      boolean hide =
          sign.equals("never") || zero && (sign.equals("negative") || sign.equals("exceptZero"));
      if (hide) {
        if (num instanceof BigDecimal decimal) num = decimal.abs();
        else num = Math.abs(num.doubleValue());
      } else if (zero && negative) num = -0d;
      String suffix = "";
      if (compact) {
        if (exponent > 0) {
          String pattern =
              f.format(
                  BigDecimal.valueOf(Math.abs(num.doubleValue()) == 1 ? 1 : 2)
                      .scaleByPowerOfTen(exponent));
          suffix = pattern.replaceFirst("^[\\p{Nd}.,]+", "");
        }
        if (locale.getCountry().equals("IN")
            && "short".equals(getOption("compactDisplay"))
            && exponent >= 5)
          suffix =
              switch (exponent) {
                case 5 -> "L";
                case 7 -> "Cr";
                case 9 -> "Arab";
                default -> "Kharab";
              };
        f = NumberFormat.getNumberInstance(locale);
      }
      Object grouping = settings.get("useGrouping");
      f.setGroupingUsed(
          !Boolean.FALSE.equals(grouping)
              && (!"min2".equals(grouping) || Math.abs(num.doubleValue()) >= 10000));
      f.setMinimumIntegerDigits(integer(settings.get("minimumIntegerDigits")));
      f.setMaximumFractionDigits(400);
      f.setMinimumFractionDigits(minPlaces);
      boolean parentheses =
          negative
              && !hide
              && "accounting".equals(getOption("currencySign"))
              && !Set.of("de", "es", "it").contains(locale.getLanguage());
      if (parentheses) {
        if (num instanceof BigDecimal decimal) num = decimal.abs();
        else num = Math.abs(num.doubleValue());
      }
      String nu = getOption("numberingSystem");
      boolean indian = locale.getCountry().equals("IN") && f.isGroupingUsed();
      if (indian) f.setGroupingUsed(false);
      var pieces = parts == null && indian ? new ArrayList<Obj>() : parts;
      String result = formatted(f, num, pieces);
      if (indian) {
        for (int i = 0; i < pieces.size(); i++) {
          Obj piece = pieces.get(i);
          if (!"integer".equals(piece.get("type"))) continue;
          String digits = (String) piece.get("value");
          if (digits.length() <= 3) continue;
          pieces.remove(i);
          for (int j = 0; j < digits.length(); ) {
            int left = digits.length() - j;
            int next = j + (left <= 3 ? left : left % 2 == 0 ? 1 : 2);
            if (j > 0) pieces.add(i++, part("group", ","));
            pieces.add(i++, part("integer", digits.substring(j, next)));
            j = next;
          }
          break;
        }
        StringBuilder grouped = new StringBuilder();
        for (var piece : pieces) grouped.append(piece.get("value"));
        result = grouped.toString();
      }
      if (!nu.equals("latn")) {
        result = Digits.localize(result, nu);
        if (parts != null)
          for (var part : parts)
            part.properties.put("value", Digits.localize((String) part.get("value"), nu));
      }
      if (parentheses) {
        result = "(" + result + ")";
        if (parts != null) {
          parts.addFirst(part("literal", "("));
          parts.add(part("literal", ")"));
        }
      }
      if (!suffix.isEmpty()) {
        result += suffix;
        if (parts != null) {
          int i = 0;
          while (i < suffix.length() && Character.isSpaceChar(suffix.charAt(i))) i++;
          if (i > 0) parts.add(part("literal", suffix.substring(0, i)));
          parts.add(part("compact", suffix.substring(i)));
        }
      }
      if (!negative
          && (sign.equals("always")
              || sign.equals("exceptZero") && !zero && !Double.isNaN(num.doubleValue()))) {
        result = "+" + result;
        if (parts != null) parts.addFirst(part("plusSign", "+"));
      }
      if (scientific && resultNumber.number instanceof BigDecimal) {
        result += "E" + exponent;
        if (parts != null) {
          parts.add(part("exponentSeparator", "E"));
          if (exponent < 0) parts.add(part("exponentMinusSign", "-"));
          parts.add(part("exponentInteger", Integer.toString(Math.abs(exponent))));
        }
      }
      if (style.equals("unit")) {
        String[] units = getOption("unit").split("-per-");
        String lang = locale.getLanguage(), display = getOption("unitDisplay");
        boolean longForm = display.equals("long");
        String prefix = "",
            label =
                unitName(
                    units[0], lang, longForm, Math.abs(num.doubleValue()) != 1 || minPlaces > 0);
        if (units.length == 2) {
          String denominator = unitName(units[1], lang, longForm, false);
          if (!longForm) label += "/" + denominator;
          else if (lang.equals("ja") || lang.equals("ko") || lang.equals("zh")) {
            prefix =
                switch (lang) {
                  case "ja" -> denominator + "速";
                  case "ko" -> denominator + "속";
                  default -> "每" + denominator;
                };
          } else label += (lang.equals("de") ? " pro " : " per ") + denominator;
        }
        String gap =
            lang.equals("ko")
                    || lang.equals("zh")
                    || lang.equals("ja")
                    || (!longForm
                        && (label.equals("%") || display.equals("narrow") && !lang.equals("de")))
                ? ""
                : " ";
        String preGap = prefix.isEmpty() || !lang.equals("ko") ? "" : " ";
        if (parts != null) {
          if (!preGap.isEmpty()) parts.addFirst(part("literal", preGap));
          if (!prefix.isEmpty()) parts.addFirst(part("unit", prefix));
          if (!gap.isEmpty()) parts.add(part("literal", gap));
          parts.add(part("unit", label));
        }
        result = prefix + preGap + result + gap + label;
      }
      return result;
    }

    String unitName(String unit, String lang, boolean full, boolean plural) {
      if (!full)
        return switch (unit) {
          case "kilometer" -> lang.equals("zh") ? "公里" : "km";
          case "day" -> lang.equals("en") && plural ? "days" : "day";
          case "year" -> "yr";
          case "month" -> "mo";
          case "week" -> "wk";
          case "millisecond" -> "ms";
          case "microsecond" -> "μs";
          case "nanosecond" -> "ns";
          case "hour" -> lang.equals("zh") ? "小時" : "h";
          case "percent" -> "%";
          case "kilogram" -> "kg";
          case "meter" -> "m";
          case "centimeter" -> "cm";
          case "gram" -> "g";
          case "second" -> "s";
          case "minute" -> "min";
          case "liter" -> "L";
          case "celsius" -> "°C";
          case "fahrenheit" -> "°F";
          case "mile" -> "mi";
          case "foot" -> "ft";
          default -> unit;
        };
      return switch (lang + "-" + unit) {
        case "ja-kilometer" -> "キロメートル";
        case "ko-kilometer" -> "킬로미터";
        case "zh-kilometer" -> "公里";
        case "de-kilometer" -> "Kilometer";
        case "ja-hour" -> "時";
        case "ko-hour" -> "시";
        case "zh-hour" -> "小時";
        case "de-hour" -> plural ? "Stunden" : "Stunde";
        default -> unit + (plural && !unit.equals("percent") ? "s" : "");
      };
    }

    Obj part(String type, String value) {
      Obj p = obj();
      p.properties.put("type", type);
      p.properties.put("value", value);
      return p;
    }

    String formatted(Format format, Object v, List<Obj> parts) {
      if (parts == null) return format.format(v);
      var it = format.formatToCharacterIterator(v);
      StringBuilder all = new StringBuilder();
      while (it.getIndex() < it.getEndIndex()) {
        r.tick();
        int end = it.getRunLimit(), start = all.length();
        String type = "literal";
        for (var attr : it.getAllAttributeKeys())
          if (it.getAttribute(attr) != null) {
            if (attr == NumberFormat.Field.GROUPING_SEPARATOR) {
              type = "group";
              break;
            }
            if (attr == NumberFormat.Field.INTEGER)
              type =
                  v instanceof Double d && !Double.isFinite(d)
                      ? d.isNaN() ? "nan" : "infinity"
                      : "integer";
            else if (attr == NumberFormat.Field.SIGN) type = "minusSign";
            else if (attr == NumberFormat.Field.DECIMAL_SEPARATOR) type = "decimal";
            else if (attr == NumberFormat.Field.FRACTION) type = "fraction";
            else if (attr == NumberFormat.Field.PERCENT) type = "percentSign";
            else if (attr == NumberFormat.Field.CURRENCY) type = "currency";
            else if (attr instanceof DateFormat.Field field)
              type =
                  switch (field.getCalendarField()) {
                    case Calendar.ERA -> "era";
                    case Calendar.YEAR -> "year";
                    case Calendar.MONTH -> "month";
                    case Calendar.DATE -> "day";
                    case Calendar.DAY_OF_WEEK -> "weekday";
                    case Calendar.MINUTE -> "minute";
                    case Calendar.SECOND -> "second";
                    case Calendar.MILLISECOND -> "fractionalSecond";
                    case Calendar.AM_PM -> "dayPeriod";
                    default -> field == DateFormat.Field.TIME_ZONE ? "timeZoneName" : "hour";
                  };
          }
        while (it.getIndex() < end) {
          all.append(it.current());
          it.next();
        }
        parts.add(part(type, all.substring(start)));
      }
      return all.toString();
    }

    String plural(Object primitive, boolean range) {
      Rounded result = rounded(primitive);
      if (!(result.number instanceof BigDecimal decimal)) {
        if (range && Double.isNaN(result.number.doubleValue())) throw bad();
        return "other";
      }
      BigDecimal expanded = decimal.scaleByPowerOfTen(result.exponent);
      return pluralRules.select(
          expanded.setScale(Math.max(expanded.scale(), result.minPlaces)), result.exponent);
    }

    Object run(String n, Object[] args) {
      Object x = arg(args, 0), y = arg(args, 1);
      if (n.equals("compare")) {
        String a = collationText(string(x)), b = collationText(string(y));
        Collator c =
            getOption("collation").equals("eor")
                ? (Collator) EuropeanOrder.PROTOTYPE.clone()
                : getOption("collation").equals("emoji")
                    ? (Collator) EmojiOrder.PROTOTYPE.clone()
                    : Collator.getInstance(locale);
        c.setDecomposition(Collator.CANONICAL_DECOMPOSITION);
        c.setStrength(
            switch (getOption("sensitivity")) {
              case "base" -> 0;
              case "accent" -> 1;
              default -> 2;
            });
        if (c.getStrength() == Collator.TERTIARY
            && !getOption("caseFirst").equals("false")
            && a.equalsIgnoreCase(b)) {
          for (int i = 0; i < Math.min(a.length(), b.length()); i++)
            if (a.charAt(i) != b.charAt(i))
              return Character.isUpperCase(a.charAt(i)) == getOption("caseFirst").equals("upper")
                  ? -1d
                  : 1d;
        }
        return (double) Integer.signum(collate(c, a, b));
      }
      if (n.equals("of")) {
        String code = string(x);
        String name;
        try {
          name =
              switch (getOption("type")) {
                case "language" -> {
                  if (code.matches("(?i).*-[a-z0-9](-.*)?")) throw bad();
                  yield parse(code).getDisplayName(locale);
                }
                case "region" -> {
                  if (code.isEmpty()) throw bad();
                  yield new Locale.Builder().setRegion(code).build().getDisplayCountry(locale);
                }
                case "script" -> {
                  if (code.isEmpty()) throw bad();
                  yield new Locale.Builder().setScript(code).build().getDisplayScript(locale);
                }
                case "currency" -> {
                  if (!code.matches("[A-Za-z]{3}")) throw bad();
                  Currency currency = Currency.getInstance(code.toUpperCase(Locale.ROOT));
                  yield currency.getDisplayName(locale);
                }
                case "calendar" -> {
                  if (!code.matches("[a-zA-Z0-9]{3,8}(-[a-zA-Z0-9]{3,8})*")) throw bad();
                  try {
                    String id = CalendarMath.parse(code).id;
                    yield CalendarNames.entries.getOrDefault(locale.getLanguage() + ":" + id, code);
                  } catch (java.time.DateTimeException unknown) {
                    yield code;
                  }
                }
                default -> {
                  if (!code.matches(
                      "era|year|quarter|month|weekOfYear|weekday|day|dayPeriod|hour|minute|second|timeZoneName"))
                    throw bad();
                  yield code;
                }
              };
        } catch (IllformedLocaleException e) {
          throw bad();
        } catch (IllegalArgumentException e) {
          return getOption("fallback").equals("none") ? UNDEFINED : code;
        }
        if (getOption("type").equals("currency")) return name;
        return name.equals(code) && getOption("fallback").equals("none") ? UNDEFINED : name;
      }
      if (n.equals("segment")) return new Segments(string(x), getOption("granularity"), locale);
      List<Obj> parts = n.endsWith("Parts") ? new ArrayList<>() : null;
      String result;
      if (n.contains("Range")) {
        if (x == UNDEFINED || y == UNDEFINED) throw type();
        if (kind.equals("DateTimeFormat")) {
          if (!(x instanceof TimeValue)) x = number(x);
          if (!(y instanceof TimeValue)) y = number(y);
          if (x instanceof TimeValue || y instanceof TimeValue) {
            if (!(x instanceof TimeValue a
                && y instanceof TimeValue b
                && a.kind().equals(b.kind())))
              throw new Error("TypeError", "Invalid Temporal value or receiver");
            if (a.calendar() != b.calendar())
              throw new Error("RangeError", "Temporal value out of range");
          }
        }
        if (kind.equals("NumberFormat")) {
          x = numericPrimitive(x);
          y = numericPrimitive(y);
          if (!(x instanceof BigInteger) && Double.isNaN(number(x))
              || !(y instanceof BigInteger) && Double.isNaN(number(y))) throw bad();
          return numberRange(x, y, parts != null);
        }
        if (kind.equals("DateTimeFormat")) return dateRange(x, y, parts != null);
        Object from = numericPrimitive(x), to = numericPrimitive(y);
        return Plural.range(locale, plural(from, true), plural(to, true));
      } else result = formatValue(x, y, parts);
      return parts == null ? result : r.elements(parts.toArray());
    }

    private Object dateRange(Object x, Object y, boolean split) {
      List<Obj> left = new ArrayList<>(), right = new ArrayList<>();
      String first = date(x, left), last = date(y, right);
      int start = 0, end = left.size();
      if (first.equals(last)) start = end;
      else if (locale.getLanguage().equals("en") && end == right.size()) {
        int hour = -1;
        for (int i = 0; i < end; i++) {
          if (left.get(i).get("type").equals("hour")) {
            hour = i;
            break;
          }
          if (!left.get(i).get("value").equals(right.get(i).get("value"))) break;
        }
        if (hour > 0) start = hour;
        else if (Set.of("short", "long", "narrow")
            .contains(Objects.toString(settings.get("month"), ""))) {
          // English named-month ranges share the trailing year and, within a month, its name.
          if (end >= 3
              && left.get(end - 1).get("type").equals("year")
              && left.get(end - 2).get("type").equals("literal")
              && left.get(end - 1).get("value").equals(right.get(end - 1).get("value"))) {
            end -= 2;
            if (end >= 3
                && left.get(0).get("type").equals("month")
                && left.get(1).get("type").equals("literal")
                && left.get(0).get("value").equals(right.get(0).get("value"))) start = 2;
          }
        }
      }
      List<Obj> result = new ArrayList<>();
      for (int i = 0; i < end; i++) {
        Obj p = left.get(i);
        p.properties.put("source", i < start ? "shared" : "startRange");
        result.add(p);
      }
      if (!first.equals(last)) {
        Obj delimiter = part("literal", "–");
        delimiter.properties.put("source", "shared");
        result.add(delimiter);
        for (int i = start; i < right.size(); i++) {
          Obj p = right.get(i);
          p.properties.put(
              "source", i >= right.size() - (left.size() - end) ? "shared" : "endRange");
          result.add(p);
        }
      }
      if (split) return r.elements(result.toArray());
      StringBuilder text = new StringBuilder();
      for (Obj p : result) text.append(p.get("value"));
      return text.toString();
    }

    boolean sameAffix(Obj a, Obj b) {
      return a.get("type").equals(b.get("type"))
          && a.get("value").equals(b.get("value"))
          && Set.of("currency", "plusSign", "minusSign", "literal", "unit", "percentSign")
              .contains(a.get("type"));
    }

    Object numberRange(Object x, Object y, boolean asParts) {
      List<Obj> left = new ArrayList<>(), right = new ArrayList<>(), result = new ArrayList<>();
      String start = numeric(x, left), end = numeric(y, right);
      if (start.equals(end)) {
        result.add(part("approximatelySign", "~"));
        result.addAll(left);
      } else {
        String separator = locale.toLanguageTag().startsWith("pt-PT") ? " - " : "–";
        List<Obj> suffix = new ArrayList<>();
        if ("currency".equals(getOption("style"))) {
          if (sameAffix(left.getFirst(), right.getFirst())
              && "currency".equals(left.getFirst().get("type"))) separator = " – ";
          else
            while (!left.isEmpty()
                && !right.isEmpty()
                && sameAffix(left.getFirst(), right.getFirst())) {
              result.add(left.removeFirst());
              right.removeFirst();
            }
          while (!left.isEmpty()
              && !right.isEmpty()
              && sameAffix(left.getLast(), right.getLast())) {
            suffix.addFirst(left.removeLast());
            right.removeLast();
          }
        }
        for (Obj p : left) p.properties.put("source", "startRange");
        for (Obj p : right) p.properties.put("source", "endRange");
        result.addAll(left);
        result.add(part("literal", separator));
        result.addAll(right);
        result.addAll(suffix);
      }
      if (asParts) {
        for (Obj p : result) p.properties.putIfAbsent("source", "shared");
        return r.elements(result.toArray());
      }
      StringBuilder text = new StringBuilder();
      for (Obj p : result) text.append(p.get("value"));
      return text.toString();
    }

    String separator(int index, int size, String type, String style) {
      boolean spanish = locale.getLanguage().equals("es");
      if (type.equals("unit")) {
        if (style.equals("narrow")) return " ";
        if (!spanish || style.equals("short") && size > 2) return ", ";
      }
      if (index < size - 1) return ", ";
      if (spanish) return type.equals("disjunction") ? " o " : " y ";
      return (size > 2 ? "," : "")
          + (type.equals("disjunction") ? " or " : style.equals("short") ? " & " : " and ");
    }

    String list(Object input, List<Obj> parts) {
      if (input == UNDEFINED) return "";
      var it = r.new Cursor(input, false);
      List<String> values = new ArrayList<>();
      for (; ; ) {
        r.tick();
        Object value = it.step(false);
        if (it.done) break;
        if (!(value instanceof String text)) {
          try {
            it.close();
          } catch (Error e) {
            if (e.kind.equals("Cancelled")) throw e;
          }
          throw type();
        }
        values.add(text);
      }
      var out = new StringBuilder();
      for (int i = 0; i < values.size(); i++) {
        if (i > 0) {
          String sep = separator(i, values.size(), getOption("type"), getOption("style"));
          if (parts != null) parts.add(part("literal", sep));
          out.append(sep);
        }
        String value = values.get(i);
        if (parts != null) parts.add(part("element", value));
        out.append(value);
      }
      return out.toString();
    }

    BigInteger[] durationFields(Object input) {
      BigInteger[] fields = new BigInteger[10];
      double[] raw;
      try {
        raw =
            input instanceof TimeValue t
                ? t.duration()
                : input instanceof String text ? DurationMath.parseDuration(text) : null;
      } catch (DateTimeException ex) {
        throw new Error("RangeError", "Temporal value out of range");
      }
      if (raw != null) {
        for (int i = 0; i < 10; i++) fields[i] = DurationMath.exactInteger(raw[i]);
      } else {
        Obj record = r.requireObject(input);
        boolean any = false;
        for (int i : new int[] {3, 4, 8, 7, 5, 1, 9, 6, 2, 0}) {
          Object v = r.read(record, DURATION_UNITS[i]);
          if (v == UNDEFINED) {
            fields[i] = BigInteger.ZERO;
            continue;
          }
          any = true;
          double number = number(v);
          if (!Double.isFinite(number) || Math.rint(number) != number) throw bad();
          fields[i] = new BigDecimal(number).toBigIntegerExact();
        }
        if (!any) throw type();
      }
      int sign = 0;
      BigInteger total = BigInteger.ZERO;
      for (int i = 0; i < 10; i++) {
        BigInteger n = fields[i];
        if (n.signum() != 0) {
          if (sign != 0 && sign != n.signum() || i < 3 && n.abs().bitLength() > 32) throw bad();
          sign = n.signum();
        }
        if (i >= 3)
          total = total.multiply(BigInteger.valueOf(i == 4 ? 24 : i < 7 ? 60 : 1000)).add(n);
      }
      if (total.abs().compareTo(BigInteger.valueOf(1_000_000_000).shiftLeft(53)) >= 0) throw bad();
      return fields;
    }

    String duration(Object input, List<Obj> parts) {
      BigInteger[] fields = durationFields(input);
      boolean negative = Arrays.stream(fields).anyMatch(v -> v.signum() < 0);
      List<List<Obj>> groups = new ArrayList<>();
      boolean clock = false;
      for (int i = 0; i < 10; i++) {
        String field = DURATION_UNITS[i],
            unit = field.substring(0, field.length() - 1),
            style = getOption(field);
        boolean numeric = style.equals("numeric") || style.equals("2-digit");
        BigDecimal amount = new BigDecimal(fields[i]);
        boolean fraction = i >= 6 && i < 9 && "numeric".equals(getOption(DURATION_UNITS[i + 1]));
        if (fraction)
          for (int j = i + 1; j < 10; j++)
            amount = amount.add(new BigDecimal(fields[j], 3 * (j - i)));
        boolean bridge =
            clock
                && i == 5
                && ("always".equals(getOption("secondsDisplay"))
                    || Arrays.stream(fields, 6, 10).anyMatch(v -> v.signum() != 0));
        if (amount.signum() != 0 || bridge || getOption(field + "Display").equals("always")) {
          Obj options = new Obj(r, null);
          options.properties.put("numberingSystem", getOption("numberingSystem"));
          if (numeric) {
            options.properties.put("useGrouping", false);
            if (style.equals("2-digit")) options.properties.put("minimumIntegerDigits", 2d);
          } else {
            options.properties.put("style", "unit");
            options.properties.put("unit", unit);
            options.properties.put("unitDisplay", style);
          }
          if (fraction) {
            options.properties.put(
                "maximumFractionDigits", settings.getOrDefault("fractionalDigits", 9d));
            options.properties.put(
                "minimumFractionDigits", settings.getOrDefault("fractionalDigits", 0d));
            options.properties.put("roundingMode", "trunc");
          }
          String text = (negative && groups.isEmpty() ? "-" : "") + amount.abs().toPlainString();
          Value nf = new Value(r.objectPrototype, "NumberFormat", locale.toLanguageTag(), options);
          if (!clock) groups.add(new ArrayList<>());
          List<Obj> group = groups.getLast();
          if (clock) group.add(part("literal", ":"));
          var digits = new ArrayList<Obj>();
          nf.numeric(text, digits);
          for (Obj digit : digits) digit.properties.put("unit", unit);
          group.addAll(digits);
          clock = numeric;
        }
        if (fraction) break;
      }
      StringBuilder out = new StringBuilder();
      for (int i = 0; i < groups.size(); i++) {
        if (i > 0) {
          String sep =
              separator(
                  i,
                  groups.size(),
                  "unit",
                  getOption("style").equals("digital") ? "short" : getOption("style"));
          out.append(sep);
          if (parts != null) parts.add(part("literal", sep));
        }
        for (Obj piece : groups.get(i)) out.append(piece.get("value"));
        if (parts != null) parts.addAll(groups.get(i));
      }
      return out.toString();
    }

    String relativeLabel(String unit, double value, boolean polish) {
      boolean one = value == 1;
      String style = getOption("style");
      if (!polish) {
        if (style.equals("short"))
          return switch (unit) {
            case "second" -> "sec.";
            case "minute" -> "min.";
            case "hour" -> "hr.";
            case "week" -> "wk.";
            case "month" -> "mo.";
            case "quarter" -> one ? "qtr." : "qtrs.";
            case "year" -> "yr.";
            default -> one ? "day" : "days";
          };
        return unit + (one ? "" : "s");
      }
      boolean few =
          value == Math.rint(value)
              && value % 10 >= 2
              && value % 10 <= 4
              && (value % 100 < 12 || value % 100 > 14);
      boolean narrow = style.equals("narrow");
      if (!style.equals("long") && !unit.equals("day") && !unit.equals("year"))
        return switch (unit) {
          case "second" -> narrow ? "s" : "sek.";
          case "minute" -> "min";
          case "hour" -> narrow ? "g." : "godz.";
          case "week" -> one ? "tydz." : "tyg.";
          case "month" -> "mies.";
          default -> "kw.";
        };
      if (value != Math.rint(value))
        return switch (unit) {
          case "second" -> "sekundy";
          case "minute" -> "minuty";
          case "hour" -> "godziny";
          case "day" -> "dnia";
          case "week" -> "tygodnia";
          case "month" -> "miesiąca";
          case "quarter" -> "kwartału";
          default -> "roku";
        };
      return switch (unit) {
        case "second", "minute", "hour" ->
            (unit.equals("second") ? "sekund" : unit.equals("minute") ? "minut" : "godzin")
                + (one ? "ę" : few ? "y" : "");
        case "day" -> one ? "dzień" : "dni";
        case "week" -> one ? "tydzień" : few ? "tygodnie" : "tygodni";
        case "month" -> one ? "miesiąc" : few ? "miesiące" : "miesięcy";
        case "quarter" -> one ? "kwartał" : few ? "kwartały" : "kwartałów";
        default -> one ? "rok" : few ? "lata" : "lat";
      };
    }

    String relative(Object x, Object unit, List<Obj> parts) {
      double value = number(x), amount = Math.abs(value);
      String name = string(unit).replaceFirst("s$", "");
      if (!Double.isFinite(value)
          || !name.matches("second|minute|hour|day|week|month|quarter|year")) throw bad();
      boolean polish = locale.getLanguage().equals("pl");
      if (!polish
          && getOption("numeric").equals("auto")
          && (value == 0 || amount == 1 && !name.matches("hour|minute|second"))) {
        String text =
            switch (name) {
              case "second" -> "now";
              case "day" -> value == 0 ? "today" : value < 0 ? "yesterday" : "tomorrow";
              default -> (value == 0 ? "this " : value < 0 ? "last " : "next ") + name;
            };
        if (parts != null) parts.add(part("literal", text));
        return text;
      }
      boolean past = Double.compare(value, 0) < 0;
      String prefix = past ? "" : polish ? "za " : "in ";
      String suffix =
          " " + relativeLabel(name, amount, polish) + (past ? (polish ? " temu" : " ago") : "");
      Obj options = new Obj(r, null);
      options.properties.put("numberingSystem", getOption("numberingSystem"));
      if (polish) options.properties.put("useGrouping", "min2");
      Value nf = new Value(r.objectPrototype, "NumberFormat", locale.toLanguageTag(), options);
      String digits = nf.numeric(amount, parts);
      if (parts != null) {
        for (Obj p : parts) p.properties.put("unit", name);
        if (!prefix.isEmpty()) parts.addFirst(part("literal", prefix));
        parts.add(part("literal", suffix));
      }
      return prefix + digits + suffix;
    }

    String formatValue(Object x, Object y, List<Obj> parts) {
      if (kind.equals("RelativeTimeFormat")) return relative(x, y, parts);
      if (kind.equals("ListFormat")) return list(x, parts);
      if (kind.equals("DurationFormat")) return duration(x, parts);
      if (kind.equals("NumberFormat")) return numeric(x, parts);
      if (kind.equals("DateTimeFormat")) return date(x, parts);
      String result = plural(numericPrimitive(x), false);
      if (parts != null && !result.isEmpty()) parts.add(part("literal", result));
      return result;
    }
  }
}
