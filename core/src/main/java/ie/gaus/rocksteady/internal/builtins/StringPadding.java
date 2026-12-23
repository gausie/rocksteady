package ie.gaus.rocksteady.internal.builtins;

import static ie.gaus.rocksteady.Engine.UNDEFINED;
import static ie.gaus.rocksteady.internal.runtime.Values.number;
import static ie.gaus.rocksteady.internal.runtime.Values.string;

import ie.gaus.rocksteady.internal.runtime.GuestException;
import ie.gaus.rocksteady.internal.runtime.Limits;

public enum StringPadding {
  START,
  END;

  public Object apply(Object receiver, Object[] args) {
    if (receiver == null || receiver == UNDEFINED)
      throw new GuestException("TypeError", "Missing string receiver");
    String text = string(receiver);
    double target = args.length == 0 ? 0 : Math.floor(number(args[0]));
    if (!(target > text.length())) return text;
    String fill = args.length < 2 || args[1] == UNDEFINED ? " " : string(args[1]);
    if (fill.isEmpty()) return text;
    if (target > Limits.MAX_STRING) throw new GuestException("RangeError", "String length limit");
    int extra = (int) target - text.length();
    String padding = fill.repeat(extra / fill.length()) + fill.substring(0, extra % fill.length());
    return this == START ? padding + text : text + padding;
  }
}
