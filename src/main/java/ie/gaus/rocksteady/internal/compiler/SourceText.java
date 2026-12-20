package ie.gaus.rocksteady.internal.compiler;

import ie.gaus.rocksteady.JsFrame;

/** Source shared by all the function spans in a compilation. */
public final class SourceText {
  private static final int STRIDE = 4096;
  private static final char[] TERMINATORS = {'\n', '\r', '\u2028', '\u2029'};
  private static final Position FIRST = new Position(1, 0);

  final String text;
  private volatile Position[] positions;

  public SourceText(String text) {
    this.text = text;
  }

  private record Position(int line, int start) {
    Position advance(String text, int from, int end) {
      int n = line, last = start;
      // Search a block for each terminator. CRLF counts once even across a block boundary.
      for (char c : TERMINATORS) {
        for (int i = text.indexOf(c, from, end); i >= 0; i = text.indexOf(c, i + 1, end)) {
          if (c != '\n' || i == 0 || text.charAt(i - 1) != '\r') ++n;
          last = Math.max(last, i + 1);
        }
      }
      return new Position(n, last);
    }
  }

  // Only stack capture needs the index. A racing realm can build the same immutable table.
  private Position[] index() {
    var table = new Position[text.length() / STRIDE + 1];
    table[0] = FIRST;
    for (int i = 1; i < table.length; ++i)
      table[i] = table[i - 1].advance(text, (i - 1) * STRIDE, i * STRIDE);
    positions = table;
    return table;
  }

  public JsFrame location(String id, String name, int offset, boolean wrapped) {
    int end = Math.clamp(offset, 0, text.length());
    int slot = end / STRIDE;
    Position origin = FIRST;
    if (slot > 0) {
      Position[] table = positions;
      if (table == null) table = index();
      origin = table[slot];
    }
    var p = origin.advance(text, slot * STRIDE, end);
    int line = wrapped ? Math.max(1, p.line - 1) : p.line;
    return new JsFrame(id, name, line, end - p.start + 1);
  }
}
