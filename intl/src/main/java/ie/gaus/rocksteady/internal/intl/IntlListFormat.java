package ie.gaus.rocksteady.internal.intl;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.intl.Intl.type;

import ie.gaus.rocksteady.JsException;
import ie.gaus.rocksteady.internal.objects.JsObject;
import ie.gaus.rocksteady.internal.runtime.GuestException;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm.Cursor;
import java.util.*;

final class IntlListFormat {
  static String separator(IntlValue formatter, int index, int size, String type, String style) {
    boolean spanish = formatter.locale.getLanguage().equals("es");
    if (type.equals("unit")) {
      if (style.equals("narrow")) return " ";
      if (!spanish || style.equals("short") && size > 2) return ", ";
    }
    if (index < size - 1) return ", ";
    if (spanish) return type.equals("disjunction") ? " o " : " y ";
    return (size > 2 ? "," : "")
        + (type.equals("disjunction") ? " or " : style.equals("short") ? " & " : " and ");
  }

  static String list(IntlValue formatter, Object input, List<JsObject> parts) {
    if (input == UNDEFINED) return "";
    var it = formatter.intl.r.new Cursor(input, false);
    List<String> values = new ArrayList<>();
    for (; ; ) {
      formatter.intl.r.tick();
      Object value = it.step(false);
      if (it.done) break;
      if (!(value instanceof String text)) {
        try {
          it.close();
        } catch (GuestException e) {
          if (e.kind() == JsException.Kind.CANCELLED) throw e;
        }
        throw type();
      }
      values.add(text);
    }
    var out = new StringBuilder();
    for (int i = 0; i < values.size(); i++) {
      if (i > 0) {
        String sep =
            IntlListFormat.separator(
                formatter,
                i,
                values.size(),
                formatter.getOption("type"),
                formatter.getOption("style"));
        if (parts != null) parts.add(formatter.part("literal", sep));
        out.append(sep);
      }
      String value = values.get(i);
      if (parts != null) parts.add(formatter.part("element", value));
      out.append(value);
    }
    return out.toString();
  }
}
