package ie.gaus.rocksteady;

import ie.gaus.rocksteady.internal.runtime.GuestException;
import ie.gaus.rocksteady.internal.runtime.HostAbort;
import java.util.List;

/// An error from compiling or running JavaScript.
///
/// [#kind()] says what went wrong: a JavaScript error such as [Kind#TYPE_ERROR], a thrown value
/// that is not an `Error`, or an engine condition such as [Kind#CANCELLED]. The message is
/// `kind().jsName() + ": " + detail()`.
///
/// Scripts cannot catch [Kind#CANCELLED] and [Kind#ABORTED]. After either, [#terminated()] is
/// `true` and the realm must be discarded.
///
/// When a Java callback fails with an exception of its own, scripts see a generic `Error` without
/// the Java details. If no script catches it, the original exception is the [#getCause() cause].
public sealed class JsException extends RuntimeException permits GuestException, HostAbort {
  /// What a [JsException] reports.
  public enum Kind {
    /// A JavaScript `Error`, including instances of script-defined subclasses of it.
    ERROR("Error"),
    /// A JavaScript `EvalError`.
    EVAL_ERROR("EvalError"),
    /// A JavaScript `RangeError`.
    RANGE_ERROR("RangeError"),
    /// A JavaScript `ReferenceError`.
    REFERENCE_ERROR("ReferenceError"),
    /// A JavaScript `SyntaxError`, from compilation or from code compiled while running.
    SYNTAX_ERROR("SyntaxError"),
    /// A JavaScript `TypeError`.
    TYPE_ERROR("TypeError"),
    /// A JavaScript `URIError`.
    URI_ERROR("URIError"),
    /// A JavaScript `AggregateError`.
    AGGREGATE_ERROR("AggregateError"),
    /// A JavaScript `SuppressedError`.
    SUPPRESSED_ERROR("SuppressedError"),
    /// A thrown value that is not an `Error`, such as a string. See [JsException#thrownValue()].
    THROWN("Throw"),
    /// A module could not be resolved, read or accessed.
    RESOLUTION("ResolutionError"),
    /// The step budget ran out. Discard the realm.
    CANCELLED("Cancelled"),
    /// The host stopped the script. Discard the realm.
    ABORTED("Aborted");

    private final String jsName;

    Kind(String jsName) {
      this.jsName = jsName;
    }

    /// Returns the name that starts the exception message. For JavaScript errors it is the name of
    /// the built-in error, such as `TypeError`. The other kinds use `Throw`, `ResolutionError`,
    /// `Cancelled` and `Aborted`.
    ///
    /// @return the name
    public String jsName() {
      return jsName;
    }
  }

  /// The error kind.
  private final Kind kind;

  /// The message without the kind.
  private final String detail;

  /// Creates an exception. Only the engine creates instances.
  ///
  /// @param kind the error kind
  /// @param message the detail message
  protected JsException(Kind kind, String message) {
    super(kind.jsName() + ": " + message);
    this.kind = kind;
    this.detail = message;
  }

  /// Returns what went wrong.
  ///
  /// An error object reports the built-in error it was created as, whatever its `name` property
  /// says: an instance of `class Invalid extends TypeError` has kind [Kind#TYPE_ERROR].
  ///
  /// @return the kind
  public final Kind kind() {
    return kind;
  }

  /// Tells whether the script was stopped by the engine or the host, rather than failing by itself.
  /// Discard the realm when this is `true`.
  ///
  /// @return `true` for [Kind#CANCELLED] and [Kind#ABORTED]
  public final boolean terminated() {
    return kind == Kind.CANCELLED || kind == Kind.ABORTED;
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
