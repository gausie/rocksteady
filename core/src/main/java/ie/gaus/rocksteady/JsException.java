package ie.gaus.rocksteady;

import java.util.List;

/// An error from compiling or running JavaScript.
///
/// [#kind] names the error. For JavaScript errors it is the error's name, such as `TypeError`,
/// `RangeError` or `SyntaxError`. A thrown value that is not an `Error` has kind `Throw`. The
/// engine also uses these kinds for conditions with no JavaScript equivalent:
///
/// | Kind | Meaning |
/// | --- | --- |
/// | `Cancelled` | The step budget ran out. Discard the realm. |
/// | `Aborted` | The host stopped the script. Discard the realm. |
/// | `PendingPromise` | [Realm#await] emptied the job queue before the promise settled. |
/// | `ResolutionError` | A module could not be resolved, read or accessed. |
/// | `HostError` | A Java callback threw an exception that was not a [JsException]. |
///
/// The message is `kind + ": " + detail()`.
public class JsException extends RuntimeException {
  /// The error kind, such as `TypeError`. See the table above.
  public final String kind;

  /// The message without the kind.
  private final String detail;

  /// Creates an exception. Only the engine creates instances.
  ///
  /// @param kind the error kind
  /// @param message the detail message
  protected JsException(String kind, String message) {
    super(kind + ": " + message);
    this.kind = kind;
    this.detail = message;
  }

  /// Returns the message without the leading kind.
  ///
  /// @return the detail message
  public final String detail() {
    return detail;
  }

  /// Returns the JavaScript call stack at the point of the error, innermost call first.
  ///
  /// Frames are recorded only in realms built with [Realm.Builder#captureStack]; otherwise the list
  /// is empty. At most 32 frames are kept.
  ///
  /// @return the guest frames, possibly empty
  public List<JsFrame> frames() {
    return List.of();
  }

  /// Tells whether this exception carries a value thrown by the script or used to reject a promise.
  /// That value may itself be `null` or `undefined`.
  ///
  /// @return `true` if [#thrownValue] can be called
  public boolean hasThrownValue() {
    return false;
  }

  /// Returns the value thrown by the script. Only use the value with the realm that threw it.
  ///
  /// @return the thrown value, which may be `null`
  /// @throws IllegalStateException if [#hasThrownValue] is `false`
  public Object thrownValue() {
    throw new IllegalStateException("No guest value");
  }
}
