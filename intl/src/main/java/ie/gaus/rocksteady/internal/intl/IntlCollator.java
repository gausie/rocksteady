package ie.gaus.rocksteady.internal.intl;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.intl.Intl.bad;
import static ie.gaus.rocksteady.internal.runtime.Values.truth;

import java.text.*;
import java.util.*;

final class IntlCollator {
  static boolean supportedCollation(IntlValue formatter, String co) {
    return "emoji".equals(co)
        || "eor".equals(co)
        || "phonebk".equals(co) && formatter.locale.getLanguage().equals("de");
  }

  static void collationOptions(IntlValue formatter) {
    String usage = formatter.setting("usage", "sort", "sort search");
    String co = formatter.intl.opt(formatter.opts, "collation", null, null);
    if (co != null && !co.matches("[a-zA-Z0-9]{3,8}(-[a-zA-Z0-9]{3,8})*")) throw bad();
    String ext = formatter.locale.getUnicodeLocaleType("co"),
        kn = formatter.locale.getUnicodeLocaleType("kn"),
        kf = formatter.locale.getUnicodeLocaleType("kf");
    if (!IntlCollator.supportedCollation(formatter, co))
      co = IntlCollator.supportedCollation(formatter, ext) ? ext : "default";
    if (usage.equals("search")) co = "default";
    boolean numeric = "".equals(kn) || "true".equals(kn);
    Object v = formatter.intl.r.read(formatter.opts, "numeric");
    if (v != UNDEFINED) numeric = truth(v);
    String first = formatter.intl.opt(formatter.opts, "caseFirst", null, "upper lower false");
    if (first == null) first = kf != null && kf.matches("upper|lower|false") ? kf : "false";
    var builder = new Locale.Builder().setLocale(formatter.locale.stripExtensions());
    if (co.equals(ext) && !co.equals("default")) builder.setUnicodeLocaleKeyword("co", co);
    if (kn != null
        && (numeric && (kn.isEmpty() || kn.equals("true")) || !numeric && kn.equals("false")))
      builder.setUnicodeLocaleKeyword("kn", numeric ? "" : "false");
    if (first.equals(kf)) builder.setUnicodeLocaleKeyword("kf", first);
    formatter.locale = builder.build();
    formatter.settings.put("locale", formatter.locale.toLanguageTag());
    formatter.setting("sensitivity", "variant", "base accent case variant");
    formatter.flag("ignorePunctuation", formatter.locale.getLanguage().equals("th"));
    formatter.settings.put("collation", co);
    formatter.settings.put("numeric", numeric);
    formatter.settings.put("caseFirst", first);
  }

  static String collationText(IntlValue formatter, String value) {
    if (Boolean.TRUE.equals(formatter.settings.get("ignorePunctuation")))
      value = value.replaceAll("[\\p{P}\\p{Z}]", "");
    if (formatter.locale.getLanguage().equals("de")
        && (formatter.getOption("usage").equals("search")
            || formatter.getOption("collation").equals("phonebk"))) {
      value =
          Normalizer.normalize(value, Normalizer.Form.NFC)
              .replace("ä", "ae")
              .replace("ö", "oe")
              .replace("ü", "ue")
              .replace("Ä", "AE")
              .replace("Ö", "OE")
              .replace("Ü", "UE");
    }
    if (formatter.getOption("sensitivity").equals("case"))
      value = Normalizer.normalize(value, Normalizer.Form.NFD).replaceAll("\\p{M}", "");
    return value;
  }

  private static final java.util.regex.Pattern RUNS =
      java.util.regex.Pattern.compile("[0-9]+|[^0-9]+");

  static int collate(IntlValue formatter, Collator c, String a, String b) {
    if (Boolean.TRUE.equals(formatter.settings.get("numeric"))) {
      var x = RUNS.matcher(a);
      var y = RUNS.matcher(b);
      while (x.find()) {
        if (!y.find()) return 1;
        String u = x.group(), v = y.group();
        int order;
        if (u.charAt(0) >= '0' && u.charAt(0) <= '9' && v.charAt(0) >= '0' && v.charAt(0) <= '9') {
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
}
