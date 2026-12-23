package ie.gaus.rocksteady;

import ie.gaus.rocksteady.internal.runtime.GuestException;
import ie.gaus.rocksteady.internal.runtime.HostAbort;
import java.util.List;

/// An error that occurs when the engine compiles or runs JavaScript.
///
/// [#kind()] tells what the problem is. It can be one of these:
///
/// - A JavaScript error, for example [Kind#TYPE_ERROR].
/// - A thrown value that is not an `Error`.
/// - An engine condition, for example [Kind#CANCELLED].
///
/// The message is `kind().jsName() + ": " + detail()`.
///
/// Scripts cannot catch [Kind#CANCELLED] or [Kind#ABORTED]. After one of these kinds,
/// [#terminated()] is `true`. You must then discard the realm.
///
/// If a Java callback fails with its own exception, scripts get a generic `Error` without the Java
/// details. If no script catches this error, the original exception is the [#getCause() cause].
public sealed class JsException extends RuntimeException permits GuestException, HostAbort {
  /// The types of problem that a [JsException] reports.
  public enum Kind {
    /// A JavaScript `Error`. This includes instances of subclasses of `Error` that scripts define.
    ERROR("Error"),
    /// A JavaScript `EvalError`.
    EVAL_ERROR("EvalError"),
    /// A JavaScript `RangeError`.
    RANGE_ERROR("RangeError"),
    /// A JavaScript `ReferenceError`.
    REFERENCE_ERROR("ReferenceError"),
    /// A JavaScript `SyntaxError`, from compilation or from code that a script compiles while it
    /// runs.
    SYNTAX_ERROR("SyntaxError"),
    /// A JavaScript `TypeError`.
    TYPE_ERROR("TypeError"),
    /// A JavaScript `URIError`.
    URI_ERROR("URIError"),
    /// A JavaScript `AggregateError`.
    AGGREGATE_ERROR("AggregateError"),
    /// A JavaScript `SuppressedError`.
    SUPPRESSED_ERROR("SuppressedError"),
    /// A thrown value that is not an `Error`, for example a string. Refer to
    /// [JsException#thrownValue()].
    THROWN("Throw"),
    /// The realm could not resolve, read or access a module. The realm also uses this kind when it
    /// cannot complete a module load, for example when a top-level `await` stays pending.
    RESOLUTION("ResolutionError"),
    /// The script used all the steps of its step budget. Discard the realm.
    CANCELLED("Cancelled"),
    /// The host stopped the script. Discard the realm.
    ABORTED("Aborted");

    private final String jsName;

    Kind(String jsName) {
      this.jsName = jsName;
    }

    /// Returns the name at the start of the exception message. For JavaScript errors, this is the
    /// name of the built-in error, for example `TypeError`. The other kinds use `Throw`,
    /// `ResolutionError`, `Cancelled` and `Aborted`.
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

  /// Creates an exception. Only the engine creates instances of this class.
  ///
  /// @param kind the error kind
  /// @param message the detail message
  protected JsException(Kind kind, String message) {
    super(kind.jsName() + ": " + message);
    this.kind = kind;
    this.detail = message;
  }

  /// Returns the kind of problem.
  ///
  /// An error object reports the built-in error that it was created as. The value of its `name`
  /// property does not change this. For example, an instance of `class Invalid extends TypeError`
  /// has the kind [Kind#TYPE_ERROR].
  ///
  /// @return the kind
  public final Kind kind() {
    return kind;
  }

  /// Tells if the engine or the host stopped the script. If this is `false`, the script failed
  /// because of its own error. If this is `true`, discard the realm.
  ///
  /// @return `true` for [Kind#CANCELLED] and [Kind#ABORTED]
  public final boolean terminated() {
    return kind == Kind.CANCELLED || kind == Kind.ABORTED;
  }

  /// Returns the message without the kind at its start.
  ///
  /// @return the detail message
  public final String detail() {
    return detail;
  }

  /// Returns the JavaScript call stack at the point of the error. The innermost call is first.
  ///
  /// Only realms that [Realm.Builder#captureStack] configures record frames. For other realms, the
  /// list is empty. The realm keeps a maximum of 32 frames.
  ///
  /// @return the guest frames. The list can be empty.
  public List<JsFrame> frames() {
    return List.of();
  }

  /// Tells if this exception contains a value that the script threw or that rejected a promise.
  /// That value can be `null` or `undefined`.
  ///
  /// @return `true` if [#thrownValue] can be called
  public boolean hasThrownValue() {
    return false;
  }

  /// Returns the value that the script threw. Use the value only with the realm that threw it.
  ///
  /// @return the thrown value. This value can be `null`.
  /// @throws IllegalStateException if [#hasThrownValue] is `false`
  public Object thrownValue() {
    throw new IllegalStateException("No guest value");
  }
}
