package scriptajav;

import static scriptajav.Engine.UNDEFINED;
import static scriptajav.Values.number;
import static scriptajav.Values.string;

enum StringPadding {
  START,
  END;

  Object apply(Object receiver, Object[] args) {
    if (receiver == null || receiver == UNDEFINED)
      throw new JsException("TypeError", "Missing string receiver");
    String text = string(receiver);
    double target = args.length == 0 ? 0 : Math.floor(number(args[0]));
    if (!(target > text.length())) return text;
    String fill = args.length < 2 || args[1] == UNDEFINED ? " " : string(args[1]);
    if (fill.isEmpty()) return text;
    if (target > 16_777_216) throw new JsException("RangeError", "String length limit");
    int extra = (int) target - text.length();
    String padding = fill.repeat(extra / fill.length()) + fill.substring(0, extra % fill.length());
    return this == START ? padding + text : text + padding;
  }
}
