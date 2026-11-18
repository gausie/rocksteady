package scriptajav;

import static scriptajav.Compiler.*;

import java.util.*;
import java.util.function.Supplier;

public final class Engine {
  private Engine() {}

  public enum Undefined {
    INSTANCE;

    public String toString() {
      return "undefined";
    }
  }

  public static final Undefined UNDEFINED = Undefined.INSTANCE;
  private static final Object EMPTY = new Object();

  public static final class Error extends RuntimeException {
    public final String kind;

    Error(String kind, String message) {
      super(kind + ": " + message);
      this.kind = kind;
    }
  }

  public static final class Script {
    private final Code code;

    private Script(Code code) {
      this.code = code;
    }

    public String disassemble() {
      return code.instructions().toString();
    }
  }

  public static Script compile(String source) {
    return new Script(new Compiler(source).compile());
  }

  @FunctionalInterface
  public interface Host {
    Object invoke(Object... args);
  }

  private record Closure(Realm owner, Code code, Env outer) {}

  private record Accessor(Closure read, Closure write) {}

  private static final class Obj {
    final Realm owner;
    Obj prototype;
    boolean array;

    static long index(String key) {
      if (key.isEmpty() || key.length() > 10 || (key.length() > 1 && key.charAt(0) == '0'))
        return -1;
      long n = 0;
      for (int i = 0; i < key.length(); i++) {
        char c = key.charAt(i);
        if (c < '0' || c > '9') return -1;
        n = n * 10 + c - '0';
      }
      return n < 4294967295L ? n : -1;
    }

    void write(String key, Object value) {
      if (array) {
        if (key.equals("length")) {
          double size = number(value);
          if (!(size >= 0 && size <= 4294967295L && size == Math.floor(size)))
            throw new Error("RangeError", "Invalid array length");
          properties.keySet().removeIf(k -> index(k) >= size);
          value = size + 0d;
        } else {
          long i = index(key);
          if (i >= (double) properties.get("length")) properties.put("length", i + 1d);
        }
      }
      properties.put(key, value);
    }

    final Map<String, Object> properties = new LinkedHashMap<>();

    Obj(Realm owner, Obj prototype) {
      this.owner = owner;
      this.prototype = prototype;
    }

    Object get(String key) {
      for (Obj current = this; current != null; current = current.prototype)
        if (current.properties.containsKey(key)) return current.properties.get(key);
      return UNDEFINED;
    }

    public String toString() {
      return "[object Object]";
    }
  }

  private record Namespace(Map<String, Host> methods) {}

  private static final class Cell {
    boolean variable;
    final boolean constant;
    Object value;

    Cell(boolean constant, Object value) {
      this.constant = constant;
      this.value = value;
    }
  }

  private static final class Env {
    final Env parent;
    final Map<String, Cell> cells = new HashMap<>();

    Env(Env parent) {
      this.parent = parent;
    }

    Cell resolve(String id) {
      for (Env e = this; e != null; e = e.parent) {
        Cell c = e.cells.get(id);
        if (c != null) {
          if (c.value == EMPTY) throw new Error("ReferenceError", "Uninitialized " + id);
          return c;
        }
      }
      throw new Error("ReferenceError", "Unknown " + id);
    }
  }

  private static final class Frame {
    // Nonnegative destinations name the caller register for a JS-to-JS call.
    static final int DISCARD = -3;
    static final int SCRIPT = -2;
    static final int HOST_CALL = -1;
    final Code code;
    final Object[] regs;
    final int dest;
    Env env;
    int pc;
    Object result = UNDEFINED;
    Object receiver = UNDEFINED;

    Frame(Code code, Env env, int dest) {
      this.code = code;
      this.env = env;
      this.dest = dest;
      regs = new Object[code.registers()];
    }
  }

  public static final class Realm {
    private final Thread owner = Thread.currentThread();
    private final Obj objectPrototype = new Obj(this, null);
    private final Env globals = new Env(null);
    private final long budget;
    private long remaining;
    private int nesting;
    private boolean retired;

    public Realm() {
      this(1_000_000);
    }

    public Realm(long budget) {
      if (budget < 1) throw new IllegalArgumentException();
      this.budget = budget;
      globals.cells.put("undefined", new Cell(true, UNDEFINED));
      globals.cells.put("NaN", new Cell(true, Double.NaN));
      globals.cells.put("Infinity", new Cell(true, Double.POSITIVE_INFINITY));
    }

    private void check() {
      if (owner != Thread.currentThread()) throw new IllegalStateException("Wrong owner thread");
      if (retired) throw new Error("Cancelled", "Realm retired");
    }

    public void export(String name, Host host) {
      bind(name, Objects.requireNonNull(host));
    }

    public void namespace(String name, Map<String, Host> methods) {
      bind(name, new Namespace(Map.copyOf(methods)));
    }

    private void bind(String name, Object value) {
      check();
      if (globals.cells.putIfAbsent(name, new Cell(true, value)) != null)
        throw new IllegalArgumentException(name);
    }

    private Object boundary(Supplier<Object> action) {
      check();
      if (nesting == 0) remaining = budget;
      if (nesting >= 48) cancel();
      nesting++;
      try {
        Object v = action.get();
        check();
        return v;
      } finally {
        nesting--;
      }
    }

    private void cancel() {
      retired = true;
      throw new Error("Cancelled", "Execution limit exceeded");
    }

    public Object run(Script script) {
      return boundary(() -> execute(new Frame(script.code, globals, Frame.SCRIPT)));
    }

    public Object call(Object function, Object... args) {
      return boundary(
          () -> {
            Object[] values = Arrays.stream(args).map(this::importValue).toArray();
            return execute(frame(function, values, Frame.HOST_CALL));
          });
    }

    private Object importValue(Object v) {
      if (v == null
          || v == UNDEFINED
          || v instanceof String
          || v instanceof Boolean
          || v instanceof Obj o && o.owner == this
          || v instanceof Closure c && c.owner == this) return v;
      if (v instanceof Number n) return n.doubleValue();
      throw new IllegalArgumentException("Unsupported or foreign value");
    }

    private Frame frame(Object fn, Object[] args, int dest) {
      if (!(fn instanceof Closure c) || c.owner != this)
        throw new Error("TypeError", "Expected local function");
      Env params = new Env(c.outer);
      for (int i = 0; i < c.code.params().size(); i++)
        params.cells.put(
            c.code.params().get(i), new Cell(false, i < args.length ? args[i] : UNDEFINED));
      return new Frame(c.code, params, dest);
    }

    @SuppressWarnings("unchecked")
    private Object execute(Frame first) {
      var stack = new ArrayDeque<Frame>();
      stack.push(first);
      while (true) {
        if (--remaining < 0
            || retired
            || stack.size() > 4096
            || Thread.currentThread().isInterrupted()) cancel();
        Frame f = stack.peek();
        Object[] r = f.regs;
        if (f.pc == f.code.instructions().size()) {
          stack.pop();
          if (stack.isEmpty()) return f.result;
          if (f.dest != Frame.DISCARD) stack.peek().regs[f.dest] = f.result;
          continue;
        }
        var i = f.code.instructions().get(f.pc++);
        Object data = i.data();
        int d = i.dest(), a = i.left(), b = i.right();
        switch (i.op()) {
          case ENTER -> {
            if (f.pc != 1) f.env = new Env(f.env);
            var bindings = (Map<String, Binding>) data;
            for (var entry : bindings.entrySet()) {
              var existing = f.env.cells.get(entry.getKey());
              if (existing != null && !(entry.getValue().function() != null && existing.variable))
                throw new Error("SyntaxError", "Duplicate " + entry.getKey());
            }
            if (f.pc == 1) {
              for (String id : f.code.vars()) {
                var prior = f.env.cells.get(id);
                if (f.env == globals && prior != null && !prior.variable)
                  throw new Error("SyntaxError", "Duplicate " + id);
              }
              for (String id : f.code.vars())
                f.env.cells.computeIfAbsent(id, k -> new Cell(false, UNDEFINED)).variable = true;
            }
            for (var entry : bindings.entrySet()) {
              Binding binding = entry.getValue();
              Object v =
                  binding.function() == null ? EMPTY : new Closure(this, binding.function(), f.env);
              var cell = new Cell(binding.constant(), v);
              cell.variable = binding.function() != null;
              f.env.cells.put(entry.getKey(), cell);
            }
          }
          case LEAVE -> {
            f.env = f.env.parent;
          }
          case VALUE -> r[d] = data;
          case INIT -> f.env.cells.get(data).value = r[a];
          case GET -> r[d] = f.env.resolve((String) data).value;
          case SET -> {
            var cell = f.env.resolve((String) data);
            if (cell.constant) throw new Error("TypeError", "Assignment to constant " + data);
            cell.value = r[a];
          }
          case ARRAY -> {
            Obj array = new Obj(this, objectPrototype);
            array.array = true;
            array.properties.put("length", ((Integer) data).doubleValue());
            r[d] = array;
          }
          case OBJECT -> r[d] = new Obj(this, objectPrototype);
          case THIS -> r[d] = f.receiver;
          case DEFINE -> ((Obj) r[a]).properties.put((String) data, r[b]);
          case GETTER, SETTER -> {
            var props = ((Obj) r[a]).properties;
            Accessor prior =
                props.get(data) instanceof Accessor acc ? acc : new Accessor(null, null);
            Closure fn = (Closure) r[b];
            props.put(
                (String) data,
                i.op() == Op.GETTER ? new Accessor(fn, prior.write) : new Accessor(prior.read, fn));
          }
          case PUT -> {
            String key = data instanceof Integer slot ? display(r[slot]) : (String) data;
            if (!(r[a] instanceof Obj o)) throw new Error("TypeError", "Expected object");
            if (o.get(key) instanceof Accessor acc) {
              if (acc.write == null) throw new Error("TypeError", "No setter");
              Frame setter = frame(acc.write, new Object[] {r[b]}, Frame.DISCARD);
              setter.receiver = o;
              stack.push(setter);
            } else o.write(key, r[b]);
          }
          case PROTO -> {
            if (r[b] == null || r[b] instanceof Obj) ((Obj) r[a]).prototype = (Obj) r[b];
          }
          case PROPERTY -> {
            String key = data instanceof Integer slot ? display(r[slot]) : (String) data;
            if (r[a] instanceof String text) {
              long index = Obj.index(key);
              if (key.equals("length")) r[d] = (double) text.length();
              else
                r[d] =
                    index >= 0 && index < text.length()
                        ? String.valueOf(text.charAt((int) index))
                        : UNDEFINED;
              break;
            }
            if (r[a] instanceof Obj o) {
              Object value = o.get(key);
              if (value instanceof Accessor acc) {
                if (acc.read == null) r[d] = UNDEFINED;
                else {
                  Frame getter = frame(acc.read, new Object[0], d);
                  getter.receiver = o;
                  stack.push(getter);
                }
              } else r[d] = value;
              break;
            }
            if (!(r[a] instanceof Namespace ns))
              throw new Error("TypeError", "Expected host namespace");
            r[d] = ns.methods.get(key);
            if (r[d] == null) r[d] = UNDEFINED;
          }
          case FUNCTION -> r[d] = new Closure(this, (Code) data, f.env);
          case CALL -> {
            var indices = (List<Integer>) data;
            Object[] args = new Object[indices.size()];
            for (int k = 0; k < args.length; k++) args[k] = r[indices.get(k)];
            if (r[a] instanceof Host h) {
              try {
                r[d] = importValue(h.invoke(args));
              } catch (Error e) {
                throw e;
              } catch (RuntimeException ex) {
                throw new Error("HostError", ex.toString());
              }
            } else {
              var called = frame(r[a], args, d);
              if (b >= 0) called.receiver = r[b];
              stack.push(called);
            }
          }
          case RESULT -> {
            if (f.dest == Frame.SCRIPT) f.result = r[a];
          }
          case RETURN -> {
            f.result = r[a];
            f.pc = f.code.instructions().size();
          }
          case JUMP -> f.pc = (Integer) data;
          case FALSE -> {
            if (!truth(r[a])) f.pc = (Integer) data;
          }
          case BINARY -> r[d] = binary((String) data, r[a], r[b]);
          case UNARY ->
              r[d] =
                  switch ((String) data) {
                    case "!" -> !truth(r[a]);
                    case "-" -> -number(r[a]);
                    default -> number(r[a]);
                  };
        }
      }
    }
  }

  private static boolean truth(Object v) {
    return v != null
        && v != UNDEFINED
        && !Boolean.FALSE.equals(v)
        && !"".equals(v)
        && (!(v instanceof Double n) || n != 0 && !n.isNaN());
  }

  private static double number(Object v) {
    if (v == null) return 0;
    if (v instanceof Double n) return n;
    if (v instanceof Boolean b) return b ? 1 : 0;
    if (v instanceof String s) {
      if (s.isBlank()) return 0;
      try {
        return Double.parseDouble(s);
      } catch (NumberFormatException ignored) {
      }
    }
    return Double.NaN;
  }

  public static String display(Object v) {
    if (v instanceof Double n && Math.abs(n) < 1e16 && n == n.longValue())
      return Long.toString(n.longValue());
    if (v instanceof Closure || v instanceof Host) return "[function]";
    return String.valueOf(v);
  }

  private static Object binary(String op, Object x, Object y) {
    if (op.equals("===") || op.equals("!==")) {
      boolean same =
          x instanceof Double a && y instanceof Double b
              ? a.doubleValue() == b.doubleValue()
              : x instanceof String ? x.equals(y) : x == y;
      return same == op.equals("===");
    }
    if (op.equals("+") && (x instanceof String || y instanceof String))
      return display(x) + display(y);
    double a = number(x), b = number(y);
    if (x instanceof String s
        && y instanceof String t
        && Set.of("<", ">", "<=", ">=").contains(op)) {
      a = s.compareTo(t);
      b = 0;
    }
    return switch (op) {
      case "+" -> a + b;
      case "-" -> a - b;
      case "*" -> a * b;
      case "/" -> a / b;
      case "%" -> a % b;
      case "<" -> a < b;
      case "<=" -> a <= b;
      case ">" -> a > b;
      case ">=" -> a >= b;
      default -> throw new AssertionError(op);
    };
  }
}
