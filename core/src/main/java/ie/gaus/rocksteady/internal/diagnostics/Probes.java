package ie.gaus.rocksteady.internal.diagnostics;

import ie.gaus.rocksteady.DiagnosticKind;
import ie.gaus.rocksteady.internal.bytecode.CompiledBody;
import ie.gaus.rocksteady.internal.ir.Instructions.Code;
import ie.gaus.rocksteady.internal.ir.Instructions.Instruction;
import ie.gaus.rocksteady.internal.runtime.Activation;
import ie.gaus.rocksteady.internal.runtime.Frame;
import ie.gaus.rocksteady.internal.runtime.Functions.Closure;
import ie.gaus.rocksteady.internal.runtime.HandoverStats;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import ie.gaus.rocksteady.internal.runtime.Scopes;
import ie.gaus.rocksteady.internal.runtime.Values;
import java.util.Map;

/// The hooks of the diagnostic mode. The engine calls them only from slow paths, and only after it
/// finds a probe in the realm:
///
/// ```
/// if (realm.probe != null) Probes.root(realm, code, id, false);
/// ```
///
/// Each hook is a separate method, so that the code that calls it stays small. ProbeSiteChecks
/// lists the methods that can call a hook.
public final class Probes {
  private Probes() {}

  /// Records the source ID of a script, a module or a command that starts to run.
  ///
  /// @param realm the realm, which has a probe
  /// @param code the top-level code
  /// @param id the source ID that a stack trace gives
  /// @param wrapped true for a CommonJS module, whose code has one line more at the start
  public static void root(RuntimeRealm realm, Code code, String id, boolean wrapped) {
    realm.probe.registry.root(code, id, wrapped);
  }

  /// Records that optimized code gave an instruction to baseline code.
  ///
  /// @param realm the realm, which has a probe
  /// @param f the frame that continues in baseline code
  /// @param pc the instruction
  public static void exit(RuntimeRealm realm, Frame f, int pc) {
    var probe = realm.probe;
    probe.registry.callee(f.code, f.callee);
    probe.record(f.code, DiagnosticKind.OPTIMIZED_EXIT, pc, Messages.exit(f.code, pc));
  }

  /// Records a guard of specialized code that failed. If the guard made the frame of a call without
  /// a frame, the frame does not count as a separate finding.
  ///
  /// @param realm the realm, which has a probe
  /// @param f the frame that continues in baseline code
  /// @param pc the instruction where baseline code continues
  /// @param site the guard: -1 to -64 for a parameter, or the pc of the instruction whose result
  ///   was not a number. Integer.MIN_VALUE is a resume, which is not a failed guard.
  public static void deoptimized(RuntimeRealm realm, Frame f, int pc, int site) {
    if (site == Integer.MIN_VALUE) return;
    var probe = realm.probe;
    if (probe.handed == f && probe.handedPc == pc) {
      probe.uncount(probe.handedEvent);
      probe.handed = null;
    }
    probe.registry.callee(f.code, f.callee);
    Code code = f.code;
    // The sites in the specialized code stay in the records after the code goes.
    probe.sites.retire(code, CompiledBody.of(code).level(probe.exact).speculativeOwner());
    String reason;
    int at;
    if (site < 0) {
      int k = -1 - site, base = code.parameterBase();
      String name = k < code.params().size() ? code.params().get(k) : "#" + k;
      Object value = base < 0 ? Values.EMPTY : f.regs[base + k];
      reason = Messages.parameterFailed(name, value);
      at = -1;
    } else {
      Instruction i = code.instructions().get(site);
      reason = Messages.resultFailed(code, site, f.regs[i.dest()]);
      at = site;
    }
    probe.record(code, DiagnosticKind.SPECULATION_FAILED, at, reason);
  }

  /// Records that a call without a frame made a frame part of the way through the function.
  ///
  /// @param realm the realm, which has a probe
  /// @param f the new frame
  /// @param pc the instruction where the frame continues
  public static void materialized(RuntimeRealm realm, Frame f, int pc) {
    var probe = realm.probe;
    if (probe.declined != null) {
      if (probe.declinedPc == pc) {
        probe.record(
            f.code,
            DiagnosticKind.ELEMENT_DECLINED,
            pc,
            Messages.element(f.code, pc, probe.declined));
        probe.retried = f;
      }
      probe.declined = null;
    }
    probe.registry.callee(f.code, f.callee);
    String reason = Messages.handover(f.code, pc, null, null);
    probe.handed = f;
    probe.handedPc = pc;
    probe.handedEvent = probe.record(f.code, DiagnosticKind.FRAME_HANDOVER, pc, reason);
  }

  /// Records that a call without a frame made its frame because its callee left a frame. The cause
  /// is the call, not the instruction after it.
  ///
  /// @param realm the realm, which has a probe
  /// @param f the frame of the caller, which continues after the call
  public static void adopted(RuntimeRealm realm, Frame f) {
    var probe = realm.probe;
    if (probe.handed == f && probe.handedPc == f.pc) {
      probe.uncount(probe.handedEvent);
      probe.handed = null;
    }
    int call = f.pc - 1;
    probe.record(f.code, DiagnosticKind.FRAME_HANDOVER, call, Messages.calleeLeft());
  }

  /// Records a miss of a property site. The site finds its function from its class later.
  ///
  /// @param realm the realm, which has a probe
  /// @param site the property site
  /// @param pc the pc in the name of the site
  /// @param write true for an assignment, false for a read
  /// @param shape the shape of the receiver
  /// @param key the key of the access
  public static void propertyMiss(
      RuntimeRealm realm, Object site, int pc, boolean write, Object shape, String key) {
    realm.probe.sites.propertyMiss(site, pc, write, shape, key);
  }

  /// Records an element read or write that its fast path declines. A call without a frame can have
  /// no activation yet. Then the frame that the call makes next gives the function.
  ///
  /// @param realm the realm, which has a probe
  /// @param f the activation of the function, or null
  /// @param pc the instruction
  /// @param reason why the fast path declines, or null if only the step budget stops it
  public static void elementDeclined(RuntimeRealm realm, Activation f, int pc, String reason) {
    if (reason == null) return;
    var probe = realm.probe;
    if (f == null) {
      probe.declined = reason;
      probe.declinedPc = pc;
      return;
    }
    // The new frame tries the same access again, which is not a second finding.
    if (probe.retried == f && probe.declinedPc == pc) {
      probe.retried = null;
      return;
    }
    Code code = f instanceof Frame frame ? frame.code : f.callee.code;
    probe.record(code, DiagnosticKind.ELEMENT_DECLINED, pc, Messages.element(code, pc, reason));
  }

  /// Records a callee that a call site links for calls without a frame.
  ///
  /// @param realm the realm, which has a probe
  /// @param caller the activation of the caller, or null if the caller has none
  /// @param pc the call in the caller
  /// @param fn the callee
  /// @param functions the number of callees that the site links now
  /// @param boxes 0 if the call gives its numbers without a box, 1 if the callee has no entry that
  ///   takes numbers, or 2 if the call cannot use that entry
  public static void callLinked(
      RuntimeRealm realm, Activation caller, int pc, Object fn, int functions, int boxes) {
    if (functions > 1)
      call(
          realm,
          caller,
          pc,
          DiagnosticKind.POLYMORPHIC_CALL,
          // The report gives the text, as the number of functions grows.
          SEVERAL_FUNCTIONS,
          functions);
    if (boxes == 0 || !(fn instanceof Closure c)) return;
    // Failed guards leave generic code, which takes boxes. SPECULATION_FAILED gives that cause.
    var decisions = CompiledBody.of(c.code).level(realm.probe.exact).decisions(c.code);
    if (!decisions.failedParameters().isEmpty() || !decisions.failedSites().isEmpty()) return;
    call(realm, caller, pc, DiagnosticKind.BOXED_CALL, Messages.boxed(boxes), 0);
    if (boxes != 1) return;
    realm.probe.registry.callee(c.code, c);
    realm.probe.record(c.code, DiagnosticKind.NO_TYPED_ENTRY, -1, Messages.NO_TYPED);
  }

  // The start of the key of a NAME_CACHE_MISS in a with statement until the report gives its text.
  static final String WITH = "with ";

  // The key of a POLYMORPHIC_CALL finding until the report gives its text.
  static final String SEVERAL_FUNCTIONS = "several functions";

  /// A call site stops after too many calls that it cannot link.
  public static final int CALL_MISSES = 0;

  /// A call site stops after it found too many different functions.
  public static final int CALL_TARGETS = 1;

  /// A call site stops after too many links.
  public static final int CALL_LINKS = 2;

  /// Records that a call site for calls without a frame no longer links callees.
  ///
  /// @param realm the realm, which has a probe
  /// @param caller the activation of the caller, or null if the caller has none
  /// @param pc the call in the caller
  /// @param why why the site stops, one of the CALL constants
  /// @param limit the limit that the site reached
  /// @param fn the callee of the last call
  /// @param functions the number of different callees that the site found
  public static void callClosed(
      RuntimeRealm realm, Activation caller, int pc, int why, int limit, Object fn, int functions) {
    String reason = Messages.callClosed(why, limit, HandoverStats.callee(fn, realm));
    call(realm, caller, pc, DiagnosticKind.MEGAMORPHIC_CALL, reason, functions);
  }

  // A finding at a call. Optimized code without a frame gives no caller, so the class on the stack
  // gives the function.
  private static void call(
      RuntimeRealm realm,
      Activation caller,
      int pc,
      DiagnosticKind kind,
      String reason,
      int functions) {
    var probe = realm.probe;
    if (caller != null) {
      Code code = caller instanceof Frame frame ? frame.code : caller.callee.code;
      probe.record(code, kind, pc, reason, functions);
    } else if (probe.kinds.contains(kind)) probe.sites.deferred(pc, kind, reason, functions);
  }

  /// A name cache misses because a with statement is on the way to the binding.
  public static final int NAME_WITH = 0;

  /// A name cache misses because the binding is a mapped parameter or a property of a with object.
  public static final int NAME_SPECIAL = 1;

  /// A name cache misses because an assignment is to a constant or an import.
  public static final int NAME_CONSTANT = 2;

  /// A name cache misses because no scope declares the name.
  public static final int NAME_GLOBAL = 3;

  /// A name cache finds its binding again because a scope got or lost a binding.
  public static final int NAME_STALE = 4;

  /// A name site stops its cache after too many misses.
  public static final int NAME_STOPPED = 5;

  /// Records a miss of the name cache of a site.
  ///
  /// @param realm the realm, which has a probe
  /// @param code the body of the site
  /// @param site the name site: the number of GET, SET and RESOLVE instructions before it
  /// @param why the cause, one of the NAME constants
  public static void nameMiss(RuntimeRealm realm, Code code, int site, int why) {
    var probe = realm.probe;
    int pc = probe.namePc(code, site);
    Object data = pc < 0 ? null : code.instructions().get(pc).data();
    String name = data instanceof String text ? text : "the name";
    String reason;
    if (why == NAME_STALE) {
      // Code that only adds declarations, for example a new script, is no problem of the code
      // that searches for the name, so it gives no finding.
      if (probe.changedEpoch != Scopes.bindingEpoch(realm) || probe.change == CHANGE_DECLARATION)
        return;
      reason = Messages.nameChanged(name, probe.change, probe.changeDetail);
    } else
      reason =
          switch (why) {
            // The report puts the names of one with statement in one finding.
            case NAME_WITH -> WITH + name;
            case NAME_SPECIAL -> Messages.nameSpecial(name);
            case NAME_CONSTANT -> Messages.nameConstant(name);
            case NAME_GLOBAL -> Messages.nameGlobal(name);
            default -> Messages.nameStopped(name);
          };
    probe.record(code, DiagnosticKind.NAME_CACHE_MISS, pc, reason);
  }

  /// The variables changed because of new declarations.
  static final int CHANGE_DECLARATION = 0;

  /// The variables changed because a call made a scope on the heap.
  public static final int CHANGE_SCOPE = 1;

  /// The variables changed because a delete removed a variable.
  public static final int CHANGE_DELETE = 2;

  /// The variables changed because a sloppy assignment made a global variable.
  public static final int CHANGE_GLOBAL = 3;

  /// The variables changed because a direct eval declared a variable.
  public static final int CHANGE_EVAL = 4;

  /// The variables changed because a script declared a global variable again.
  public static final int CHANGE_REDECLARE = 5;

  /// Records why the realm made all the name caches stale. Each change that has no record is a
  /// change of declarations, which gives no finding.
  ///
  /// @param realm the realm, which has a probe
  /// @param change the cause, one of the CHANGE constants
  /// @param name the deleted or new variable, or null
  public static void variablesChanged(RuntimeRealm realm, int change, String name) {
    var probe = realm.probe;
    probe.change = change;
    probe.changeDetail = name;
    probe.changedEpoch = Scopes.bindingEpoch(realm);
  }

  /// Records that a call of a function with a scope on the heap made all the name caches stale.
  ///
  /// @param realm the realm, which has a probe
  /// @param f the frame of the call. The code of a script or a module has no callee.
  public static void scopeEntered(RuntimeRealm realm, Frame f) {
    if (f.callee == null) return;
    var probe = realm.probe;
    probe.registry.callee(f.code, f.callee);
    variablesChanged(realm, CHANGE_SCOPE, probe.registry.name(f.code, Map.of()));
  }
}
