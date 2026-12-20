package ie.gaus.rocksteady.internal.intl;

import static ie.gaus.rocksteady.internal.intl.Intl.bad;
import static ie.gaus.rocksteady.internal.runtime.Values.number;
import static ie.gaus.rocksteady.internal.runtime.Values.string;

import ie.gaus.rocksteady.internal.objects.JsObject;
import java.util.*;

final class IntlRelativeTimeFormat {
  static String relativeLabel(IntlValue formatter, String unit, double value, boolean polish) {
    boolean one = value == 1;
    String style = formatter.getOption("style");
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

  static String relative(IntlValue formatter, Object x, Object unit, List<JsObject> parts) {
    double value = number(x), amount = Math.abs(value);
    String name = string(unit).replaceFirst("s$", "");
    if (!Double.isFinite(value) || !name.matches("second|minute|hour|day|week|month|quarter|year"))
      throw bad();
    boolean polish = formatter.locale.getLanguage().equals("pl");
    if (!polish
        && formatter.getOption("numeric").equals("auto")
        && (value == 0 || amount == 1 && !name.matches("hour|minute|second"))) {
      String text =
          switch (name) {
            case "second" -> "now";
            case "day" -> value == 0 ? "today" : value < 0 ? "yesterday" : "tomorrow";
            default -> (value == 0 ? "this " : value < 0 ? "last " : "next ") + name;
          };
      if (parts != null) parts.add(formatter.part("literal", text));
      return text;
    }
    boolean past = Double.compare(value, 0) < 0;
    String prefix = past ? "" : polish ? "za " : "in ";
    String suffix =
        " "
            + IntlRelativeTimeFormat.relativeLabel(formatter, name, amount, polish)
            + (past ? (polish ? " temu" : " ago") : "");
    JsObject options = new JsObject(formatter.intl.r, null);
    options.properties.put("numberingSystem", formatter.getOption("numberingSystem"));
    if (polish) options.properties.put("useGrouping", "min2");
    IntlValue nf =
        new IntlValue(
            formatter.intl,
            formatter.intl.r.objectPrototype,
            "NumberFormat",
            formatter.locale.toLanguageTag(),
            options);
    String digits = IntlNumberFormat.numeric(nf, amount, parts);
    if (parts != null) {
      for (JsObject p : parts) p.properties.put("unit", name);
      if (!prefix.isEmpty()) parts.addFirst(formatter.part("literal", prefix));
      parts.add(formatter.part("literal", suffix));
    }
    return prefix + digits + suffix;
  }
}
