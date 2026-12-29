package ie.gaus.rocksteady.internal.diagnostics;

import ie.gaus.rocksteady.internal.bytecode.Explanation;
import ie.gaus.rocksteady.internal.ir.Instructions.Code;
import ie.gaus.rocksteady.internal.ir.Instructions.Instruction;
import ie.gaus.rocksteady.internal.ir.Instructions.Op;
import ie.gaus.rocksteady.internal.ir.Operator;
import ie.gaus.rocksteady.internal.objects.CachePolicy;
import ie.gaus.rocksteady.internal.runtime.Limits;
import ie.gaus.rocksteady.internal.runtime.Values;
import java.util.List;

/// The text of each finding. A JavaScript developer must understand it without knowledge of the
/// engine, so the text uses the terms of JavaScript and tells what to change where it can. All the
/// text is here, so that the words stay the same in all findings.
final class Messages {
  private Messages() {}

  // ------------------------------------------------------------ parts of a sentence

  /// What the instruction does, in the terms of JavaScript, for example "the read of property `x`".
  /// The text starts with a lowercase letter.
  static String instruction(Code code, int pc) {
    List<Instruction> body = code.instructions();
    if (pc < 0 || pc >= body.size()) return "the end of the function";
    Instruction i = body.get(pc);
    Object data = i.data();
    return switch (i.op()) {
      case GET, GET_RESOLVED, READ_LOCAL ->
          data instanceof String name ? "the read of `" + name + "`" : "the read of a variable";
      case SET, WRITE_LOCAL, INIT ->
          data instanceof String name ? "the write to `" + name + "`" : "the write to a variable";
      case PROPERTY ->
          i.right() == 0 && data instanceof String name
              ? "the read of property `" + name + "`"
              : "the read of an element";
      case PUT ->
          i.dest() == 0 && data instanceof String name
              ? "the write to property `" + name + "`"
              : "the write to an element";
      case CALL -> "the call";
      case EVAL -> "the direct `eval`";
      case CONSTRUCT -> "the `new` expression";
      case ADD, BINARY, LESS ->
          data instanceof Operator o ? "the `" + token(o) + "` operation" : "the operation";
      case UNARY, UPDATE ->
          data instanceof Operator o ? "the `" + token(o) + "` operation" : "the operation";
      case DELETE -> "the `delete`";
      case TRY -> "the `try` statement";
      case THROW -> "the `throw` statement";
      case THIS -> "the read of `this`";
      case KEYS, NEXT -> "the `for`-`in` loop";
      case ITER, STEP, ITER_READY, CLOSE -> "the loop over an iterable";
      case SPREAD, APPEND -> "the spread (`...`)";
      case YIELD -> "the `yield`";
      case RESUME -> "the `await`";
      case CLASS -> "the class";
      case FUNCTION -> "the function expression";
      case TEMPLATE -> "the template literal";
      case REGEXP -> "the regular expression";
      case OBJECT, DEFINE, GETTER, SETTER, PROTO -> "the object literal";
      case ARRAY -> "the array literal";
      case TYPE_NAME -> "the `typeof`";
      case SUPER -> "the use of `super`";
      case IMPORT -> "the `import`";
      default -> "this expression";
    };
  }

  /// The source text of an operator.
  static String token(Operator o) {
    return switch (o) {
      case ADD, PLUS -> "+";
      case SUBTRACT, NEGATE -> "-";
      case MULTIPLY -> "*";
      case DIVIDE -> "/";
      case REMAINDER -> "%";
      case POWER -> "**";
      case AND -> "&";
      case OR -> "|";
      case XOR -> "^";
      case SHIFT_LEFT -> "<<";
      case SHIFT_RIGHT -> ">>";
      case SHIFT_RIGHT_UNSIGNED -> ">>>";
      case LESS -> "<";
      case LESS_EQUAL -> "<=";
      case GREATER -> ">";
      case GREATER_EQUAL -> ">=";
      case LOOSE_EQUALS -> "==";
      case LOOSE_NOT_EQUALS -> "!=";
      case STRICT_EQUALS -> "===";
      case STRICT_NOT_EQUALS -> "!==";
      case IN -> "in";
      case INSTANCEOF -> "instanceof";
      case BIT_NOT -> "~";
      case NOT -> "!";
      case TYPEOF -> "typeof";
      case VOID -> "void";
      case STRING -> "${}";
      case INCREMENT -> "++";
      case DECREMENT -> "--";
    };
  }

  /// The type of a value with an article, for example "a string".
  static String type(Object value) {
    if (value == null) return "null";
    if (value == Values.EMPTY) return "a value of a different type";
    String type = Values.typeOf(value);
    return switch (type) {
      case "undefined" -> "undefined";
      case "object", "undefined object" -> "an object";
      case "bigint" -> "a BigInt";
      default -> "a " + type;
    };
  }

  private static String capital(String text) {
    return Character.toUpperCase(text.charAt(0)) + text.substring(1);
  }

  private static final String AGAIN =
      " The engine optimized the function for numbers and must do the work again.";

  // ------------------------------------------------------------ findings

  static String parameterFailed(String name, Object value) {
    return "Parameter `"
        + name
        + "` was a number on earlier calls and is now "
        + type(value)
        + "."
        + AGAIN;
  }

  static String resultFailed(Code code, int pc, Object value) {
    return "The result of "
        + instruction(code, pc)
        + " was a number on earlier runs and is now "
        + type(value)
        + "."
        + AGAIN;
  }

  static String exit(Code code, int pc) {
    return "The engine cannot optimize "
        + instruction(code, pc)
        + ", so the function continues in slower code from here.";
  }

  static String calleeLeft() {
    return "The function that this call calls changed to slower code, so this function also"
        + " continues in slower code after the call.";
  }

  /// The text of a change to slower code at an instruction. The position of the cause is for a
  /// cause at a different instruction, as the explanation tells.
  static String handover(Code code, int pc, Explanation.Handover why, String at) {
    if (why == null)
      return capital(instruction(code, pc)) + " changes the function to slower code.";
    if (why.entry()) {
      if (why.at() < 0) return "Each call to the function runs slower code.";
      return "Each call to the function runs slower code, because of "
          + instruction(code, why.at())
          + " at "
          + at
          + ": "
          + cause(code, why.at(), why.cause());
    }
    return capital(instruction(code, pc))
        + " changes the function to slower code: "
        + cause(code, pc, why.cause());
  }

  private static String cause(Code code, int pc, Explanation.Cause cause) {
    return switch (cause) {
      case IN_TRY -> "code in a `try` block runs more slowly. Move hot loops out of `try` blocks.";
      case TRY -> "a `try` statement needs slower code. Move hot code out of `try` blocks.";
      case SCOPE -> "the block has variables that a closure can see.";
      case EXIT -> "the engine cannot optimize this expression.";
      case ARGUMENTS ->
          "the function uses the `arguments` object. Use rest parameters (`...args`).";
      case ARROW_THIS -> "an arrow function reads `this` from the function around it.";
      case KEY -> "the property key is of a kind that the fast code does not support.";
      case CALL, CONSTRUCT -> "the fast code does not support this kind of call.";
      case DECLINED -> "the fast path did not apply to the values here.";
      case PART -> "the function is large, so only a part of it runs in the fastest code.";
      case OTHER ->
          code.instructions().get(pc).op() == Op.DELETE
              ? "`delete` needs slower code. Set the property to `undefined` instead."
              : capital(instruction(code, pc)) + " needs slower code.";
    };
  }

  static String frameless(Explanation.Refusal refusal) {
    String why =
        switch (refusal) {
          case NO_SPECIALIZATION -> "the engine does not optimize for the types of values.";
          case HEAP_SCOPE -> "the function keeps its variables in an object.";
          case MAPPED_ARGUMENTS ->
              "the function uses `arguments` in sloppy mode, so `arguments` and the parameters"
                  + " stay linked. Use rest parameters (`...args`) or strict mode.";
          case ASYNC -> "the function is async.";
          case GENERATOR -> "the function is a generator.";
          case PARAMETERS -> "the function has many parameters. Pass an object instead.";
          case PARAMETER_STORAGE -> "the engine keeps some parameters in an object.";
          case CLASS_SIZE -> "the function is too large. Split it into smaller functions.";
        };
    return "Each call to the function runs slower code, because " + why;
  }

  static String property(boolean write, String key, int shapes, boolean many) {
    String text =
        "The "
            + (write ? "write to" : "read of")
            + " property `"
            + key
            + "` sees objects of "
            + (shapes == Limits.DIAGNOSTIC_SHAPES ? "at least " : "")
            + shapes
            + " different shapes";
    if (many)
      text +=
          ". More than "
              + CachePolicy.SITE_ENTRIES
              + " shapes make it much slower. Give these objects the same properties in the same"
              + " order.";
    else text += ". Give these objects the same properties in the same order.";
    return text;
  }

  static String element(Code code, int pc, String reason) {
    return capital(instruction(code, pc)) + " is slow: " + reason;
  }

  static String polymorphicCall(int functions) {
    return "The call calls " + functions + " different functions, which makes it slower.";
  }

  /// Why a call site no longer links callees.
  static String callClosed(int why, int limit, String callee) {
    return switch (why) {
      case Probes.CALL_MISSES ->
          "The engine stopped optimizing the call after "
              + limit
              + " calls to functions that it cannot call fast, for example "
              + callee(callee)
              + ".";
      case Probes.CALL_TARGETS ->
          "The call calls more than "
              + limit
              + " different functions, so the engine stopped optimizing it. Call fewer different"
              + " functions from one place.";
      default ->
          "The function at this call changed more than "
              + limit
              + " times, so the engine stopped optimizing the call.";
    };
  }

  // The kind of a callee that a call site cannot link, from HandoverStats.callee.
  private static String callee(String kind) {
    return switch (kind) {
      case "foreign" -> "a function of a different realm";
      case "class", "derived class" -> "a class constructor";
      case "async/generator" -> "an async function or a generator";
      case "not lowered" -> "a function that keeps its variables in an object";
      case "mapped arguments" -> "a function that uses `arguments` in sloppy mode";
      default -> "a built-in function or a function that the engine did not optimize";
    };
  }

  static String boxed(int boxes) {
    return boxes == 1
        ? "The call passes numbers, but the function that it calls cannot take numbers directly."
            + " So each call allocates an object for each number."
        : "The call does not pass a number for each parameter that the function that it calls"
            + " expects to be a number. So each call allocates an object for each number.";
  }

  static final String NO_TYPED =
      "Calls pass numbers to this function, but the function cannot take them directly. So each"
          + " call allocates an object for each number.";

  static String typed(Explanation.Typed typed, String parameter) {
    String name = parameter == null ? "a parameter" : "parameter `" + parameter + "`";
    return switch (typed) {
      case COLLECTS ->
          "The function reads its arguments through `arguments` or a rest parameter. Use named"
              + " parameters.";
      case BOOLEAN_PARAMETER -> capital(name) + " is a boolean.";
      case BOXED_PARAMETER ->
          capital(name) + " is a number, but the function also puts other values in it.";
      case NUMBER_LOCAL, NOTHING ->
          "No parameter is always a number, and the function does not always return a number.";
      case CLASS_SIZE -> "The function is too large. Split it into smaller functions.";
    };
  }

  static final String MIXED_RETURN =
      "The function returns a number on some paths and a value of a different type on others, so"
          + " its callers cannot get the number directly. Return values of one type.";

  static String heapScope(String reason) {
    return "The engine keeps the variables of the function in an object, because "
        + reason
        + ". Access to the variables and calls to the function are slower.";
  }

  static String keptGeneric(int attempts, boolean limit, List<String> guards) {
    String text;
    if (limit)
      text =
          "Values of new types reached the function many times, so the engine stopped after "
              + attempts
              + " attempts and optimized it for all types";
    else if (!guards.isEmpty())
      text = "Values of new types reached the function, so the engine optimized it for all types";
    else text = "The code for the types that the function saw was too large";
    if (!guards.isEmpty()) text += ". The values with new types: " + String.join(", ", guards);
    return text + ".";
  }

  static String guardParameter(String name) {
    return "parameter `" + name + "`";
  }

  static String guardResult(Code code, int pc, String at) {
    return "the result of " + instruction(code, pc) + " at " + at;
  }

  static String tooLarge(long cost, long limit) {
    return "The engine does not optimize the function, because it is too large ("
        + cost
        + " units of work, more than the limit of "
        + limit
        + "). Split it into smaller functions.";
  }

  static final String JVM_TOO_LARGE =
      "The engine does not optimize the function, because the optimized code is too large for"
          + " the JVM. Split it into smaller functions.";

  static final String BASELINE_MODE =
      "The realm does not optimize code, because it uses ExecutionMode.BASELINE.";

  // ------------------------------------------------------------ name lookups

  static String nameWith(List<String> names) {
    var quoted = names.stream().map(n -> "`" + n + "`").toList();
    String list =
        quoted.size() == 1
            ? quoted.getFirst()
            : String.join(", ", quoted.subList(0, quoted.size() - 1)) + " and " + quoted.getLast();
    return "The `with` statement prevents fast lookup of " + list + ". Do not use `with`.";
  }

  static String nameSpecial(String name) {
    return "`"
        + name
        + "` is a parameter linked to the `arguments` object, or a property of a `with` object."
        + " So each access to it is slow.";
  }

  static String nameConstant(String name) {
    return "The assignment to `"
        + name
        + "` fails, because `"
        + name
        + "` is a constant or an"
        + " import.";
  }

  static String nameGlobal(String name) {
    return "No declaration of `"
        + name
        + "` exists, so each access looks for a property of the global object. Declare the"
        + " variable.";
  }

  static String nameStopped(String name) {
    return "The lookup of `"
        + name
        + "` found a different variable more than "
        + CachePolicy.NAME_MISSES
        + " times, so the engine stopped remembering it.";
  }

  /// A name lookup that must search again because the variables changed.
  static String nameChanged(String name, int cause, String detail) {
    return switch (cause) {
      case Probes.CHANGE_SCOPE ->
          "Each call to `"
              + detail
              + "` makes the engine look for `"
              + name
              + "` again, because `"
              + detail
              + "` keeps its variables in an object. The findings of `"
              + detail
              + "` tell why.";
      case Probes.CHANGE_DELETE ->
          "A `delete` of the variable `"
              + detail
              + "` makes the engine look for `"
              + name
              + "` again. Do not delete variables.";
      case Probes.CHANGE_GLOBAL ->
          "An assignment to the undeclared variable `"
              + detail
              + "` made a new global variable, so the engine must look for `"
              + name
              + "` again. Declare `"
              + detail
              + "` with `var`, `let` or `const`.";
      case Probes.CHANGE_REDECLARE ->
          "A script declared the global variable `"
              + detail
              + "` again, so the engine must look for `"
              + name
              + "` again. Declare each global variable in one script only.";
      default ->
          "A direct `eval` declared a variable, so the engine must look for `"
              + name
              + "` again. Do not declare variables in `eval` code.";
    };
  }

  // ------------------------------------------------------------ the report

  static String tier(boolean refused, boolean specialized, boolean generic) {
    if (refused) return "not optimized";
    if (specialized) return "optimized for the types it saw";
    return generic ? "optimized for all types" : "not optimized";
  }
}
