package ie.gaus.rocksteady.internal.bytecode;

import java.util.Map;

/// What the optimizer decides about the entries of a body, for the diagnostic mode. Each text is
/// for a person.
///
/// @param frameless why calls of the body have no entry without a frame, or null if they have one
/// @param typed why the body has no entry that takes numbers without a box, or null if it has one
/// @param handovers why the entry without a frame makes the frame, by pc
public record Explanation(String frameless, String typed, Map<Integer, String> handovers) {
  /// Makes an explanation and keeps a copy of the map.
  ///
  /// @param frameless why calls have no entry without a frame, or null
  /// @param typed why the body has no typed entry, or null
  /// @param handovers why the entry without a frame makes the frame, by pc
  public Explanation {
    handovers = Map.copyOf(handovers);
  }
}
