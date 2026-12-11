package scriptajav;

import static scriptajav.Compiler.*;

import java.io.IOException;
import java.lang.invoke.*;
import java.math.BigInteger;
import java.nio.file.*;
import java.util.*;
import java.util.function.*;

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

    // A specific language violation, distinct from unsupported syntax and host failures.
    enum Origin {
      UNSPECIFIED,
      EARLY,
      LINKAGE,
      UNINITIALIZED,
      UNBOUND_READ,
      UNBOUND_WRITE,
      GLOBAL_DECLARATION,
      GUEST_ERROR
    }

    final Origin origin;
    Object thrown = this;
    Obj failedConstructor;

    Error completionOf(Obj constructor) {
      failedConstructor = constructor;
      return this;
    }

    static Error guest(Object value) {
      if (value instanceof Error e) return e;
      Error error =
          new Error(
              value instanceof ErrorValue v ? v.kind : "Throw",
              display(value),
              value instanceof ErrorValue ? Origin.GUEST_ERROR : Origin.UNSPECIFIED);
      error.thrown = value;
      return error;
    }

    Error(String kind, String message) {
      this(kind, message, Origin.UNSPECIFIED);
    }

    Error(String kind, String message, Origin origin) {
      super(kind + ": " + message);
      this.origin = origin;
      this.kind = kind;
    }
  }

  public static final class Script {
    private final Code code;

    private final boolean dynamicImport;

    private Script(Compiler compiler) {
      this.code = compiler.compile();
      dynamicImport = compiler.dynamicImport;
    }

    public String disassemble() {
      return code.instructions().toString();
    }
  }

  public static Script compile(String source) {
    return new Script(new Compiler(source));
  }

  public static Script compileTypeScript(String source) {
    return new Script(new Compiler(source, true));
  }

  @FunctionalInterface
  public interface Host {
    Object invoke(Object... args);
  }

  static final class NumericHost implements Host {
    private final DoubleUnaryOperator body;

    NumericHost(DoubleUnaryOperator body) {
      this.body = Objects.requireNonNull(body);
    }

    public Object invoke(Object... args) {
      return apply(number(args.length == 0 ? UNDEFINED : args[0]));
    }

    double apply(double value) {
      try {
        return body.applyAsDouble(value);
      } catch (Error e) {
        throw e;
      } catch (RuntimeException ex) {
        throw new Error("HostError", ex.toString());
      }
    }
  }

  @FunctionalInterface
  interface NativeBody {
    Object apply(Object receiver, Object[] args);
  }

  static final class Bound extends Builtin {
    final Object target;
    final java.util.function.Function<Object[], Object[]> combine;

    Bound(
        Realm r,
        Object target,
        java.util.function.Function<Object[], Object[]> combine,
        NativeBody body) {
      super(r, "bound", 0, body);
      this.target = target;
      this.combine = combine;
    }
  }

  // These constructors need the derived prototype before they process arguments.
  interface TargetConstructor extends NativeBody {}

  static sealed class Builtin extends Obj permits Bound {
    final String initialName;
    final NativeBody body;
    NativeBody construct;

    Builtin(Realm realm, String name, int length, NativeBody body) {
      super(
          realm, realm.functionPrototype == null ? realm.objectPrototype : realm.functionPrototype);
      this.initialName = name;
      this.body = body;
      properties.put("length", (double) length);
      properties.put("name", name);
    }
  }

  static Object arg(Object[] args, int index) {
    return index < args.length ? args[index] : UNDEFINED;
  }

  static int integer(Object value) {
    double n = number(value);
    return Double.isNaN(n) ? 0 : (int) n;
  }

  static long relative(Object value, long size) {
    long index = (long) number(value);
    return index < 0 ? Math.max(0, size + index) : Math.min(size, index);
  }

  static int relative(Object value, int size) {
    int index = integer(value);
    return index < 0 ? Math.max(0, size + index) : Math.min(size, index);
  }

  private static String characters(Object[] args, boolean points) {
    var result = new StringBuilder(args.length);
    for (Object input : args) {
      double n = number(input);
      if (points) {
        if (n != (int) n || !Character.isValidCodePoint((int) n))
          throw new Error("RangeError", "Invalid code point");
        result.appendCodePoint((int) n);
      } else result.append((char) (int) (n % 65536));
    }
    return result.toString();
  }

  static final class ErrorValue extends Obj {
    final String kind;

    String stack;

    void capture(Frame frame) {
      StringBuilder text = new StringBuilder(kind);
      if (properties.get("message") instanceof String message && !message.isEmpty())
        text.append(": ").append(message);
      for (int depth = 0; frame != null && depth < 32; frame = frame.caller, depth++) {
        Object name = frame.callee == null ? "<script>" : frame.callee.properties.get("name");
        text.append("\n    at ")
            .append(name instanceof String id && !id.isEmpty() ? id : "<anonymous>");
        if (frame.code.span() != null)
          text.append(" (offset ").append(frame.code.span().start()).append(')');
      }
      stack = text.toString();
    }

    ErrorValue(Realm realm, Obj proto, String kind) {
      super(realm, proto);
      this.kind = kind;
      stack = kind;
    }

    void detail(String name, Object value) {
      properties.put(name, value);
      setAttributes(name, Attributes.METHOD);
    }
  }

  private static final class ErrorConstructor extends Obj implements Host {
    final String kind;
    final Obj proto;

    ErrorConstructor(Realm realm, String name, ErrorConstructor base) {
      super(realm, base == null ? realm.functionPrototype : base);
      kind = name;
      properties.put("length", name.equals("SuppressedError") ? 3d : 1d);
      properties.put("name", name);
      proto = new Obj(realm, base == null ? realm.objectPrototype : base.proto);
      properties.put("prototype", proto);
      proto.properties.put("constructor", this);
      proto.properties.put("name", name);
      proto.properties.put("message", "");
      for (String k : List.of("constructor", "name", "message"))
        proto.setAttributes(k, Attributes.METHOD);
    }

    public Object invoke(Object... args) {
      ErrorValue e = new ErrorValue(owner, proto, kind);
      boolean suppressed = kind.equals("SuppressedError");
      Object message = arg(args, suppressed ? 2 : 0);
      if (message != UNDEFINED) e.detail("message", string(message));
      if (suppressed) {
        e.detail("error", arg(args, 0));
        e.detail("suppressed", arg(args, 1));
      } else if (arg(args, 1) instanceof Obj opts && opts.has("cause"))
        e.detail("cause", owner.read(opts, "cause"));
      return e;
    }
  }

  private static final class Brand {}

  private static final class DerivedThis {
    final Closure constructor;
    final Obj target;
    Object value = EMPTY;

    DerivedThis(Closure constructor, Obj target) {
      this.constructor = constructor;
      this.target = target;
    }
  }

  private record Element(Object key, Op kind, Object fn, List<Object> transforms) {
    Element(Object key, Op kind, Object fn) {
      this(key, kind, fn, List.of());
    }
  }

  private static final class Closure extends Obj {
    final Code code;
    final Env outer;
    Baseline program;
    Jvm compiled;
    boolean attempted;
    int calls;

    Object lexicalThis;
    Object lexicalTarget;
    boolean classConstructor, method, derived, implicit;
    Obj home;
    List<Element> initializers;

    Closure(Realm owner, Code code, Env outer) {
      super(
          owner,
          code.async()
              ? owner.asyncPrototype(code.generator())
              : code.generator() ? owner.generatorFunctionPrototype() : owner.functionPrototype);
      this.code = code;
      this.outer = outer;
      if (code.generator()) {
        owner.generatorPrototypes(code.async());
        properties.put(
            "prototype",
            new Obj(owner, code.async() ? owner.generatorPrototype : owner.syncGeneratorPrototype));
        setAttributes("prototype", Attributes.LENGTH);
      }
      int arity = 0;
      for (String param : code.params()) {
        if (param.startsWith("@=") || param.startsWith("...")) break;
        arity++;
      }
      properties.put("length", (double) arity);
      properties.put("name", "");
    }

    @Override
    Object get(Object key) {
      // Function.prototype restricts both reading and writing these legacy properties.
      // PUT performs the same lookup before dispatching a setter.
      if ((key.equals("caller") || key.equals("arguments")) && !properties.containsKey(key))
        throw new Error("TypeError", "Restricted function property");
      if (!method
          && !code.arrow()
          && !code.async()
          && key.equals("prototype")
          && !properties.containsKey(key)) {
        boolean generator = code.generator() && !code.async();
        Obj proto =
            new Obj(owner, generator ? owner.syncGeneratorPrototype : owner.objectPrototype);
        if (!generator) {
          proto.properties.put("constructor", this);
          proto.setAttributes("constructor", Attributes.METHOD);
        }
        properties.put(key, proto);
        setAttributes(key, Attributes.LENGTH);
      }

      return super.get(key);
    }
  }

  static final class Symbol {
    final String description;
    boolean registered;

    Symbol(String description) {
      this.description = description;
    }

    public String toString() {
      return "Symbol(" + (description == null ? "" : description) + ")";
    }
  }

  static String functionName(Object key) {
    if (key instanceof Symbol sym)
      return sym.description == null ? "" : "[" + sym.description + "]";
    return String.valueOf(key);
  }

  static Object propertyKey(Object value) {
    if (value instanceof Obj o) value = primitive(o, "string");
    return value instanceof Symbol ? value : display(value);
  }

  private enum Padding {
    START,
    END;

    Object apply(Object receiver, Object[] args) {
      if (receiver == null || receiver == UNDEFINED)
        throw new Error("TypeError", "Missing string receiver");
      String text = string(receiver);
      double target = args.length == 0 ? 0 : Math.floor(number(args[0]));
      if (!(target > text.length())) return text;
      String fill = args.length < 2 || args[1] == UNDEFINED ? " " : string(args[1]);
      if (fill.isEmpty()) return text;
      if (target > 16_777_216) throw new Error("RangeError", "String length limit");
      int extra = (int) target - text.length();
      String padding =
          fill.repeat(extra / fill.length()) + fill.substring(0, extra % fill.length());
      return this == START ? padding + text : text + padding;
    }
  }

  private static Object primitive(Obj obj, boolean stringFirst) {
    return primitive(obj, stringFirst ? "string" : "number");
  }

  static Object primitive(Obj obj, String hint) {
    Object fn = obj.owner.read(obj, obj.owner.primitiveKey);
    if (fn != null && fn != UNDEFINED) {
      Object result = obj.owner.invokeCallback(fn, obj, hint);
      if (result instanceof Obj || result instanceof Host || result instanceof Error)
        throw new Error("TypeError", "Expected primitive");
      return result;
    }
    return ordinaryPrimitive(obj, hint.equals("string"));
  }

  static Object ordinaryPrimitive(Obj obj, boolean stringFirst) {
    for (int i = 0; i < 2; i++) {
      String key = (i == 0) == stringFirst ? "toString" : "valueOf";
      Object fn = obj.owner.read(obj, key);
      if (!typeOf(fn).equals("function")) continue;
      Object result = obj.owner.invokeCallback(fn, obj);
      if (!(result instanceof Obj || result instanceof Host || result instanceof Error))
        return result;
    }
    throw new Error("TypeError", "Cannot convert object to primitive");
  }

  static String string(Object value) {
    if (value instanceof Obj obj) value = primitive(obj, true);
    if (value instanceof Symbol) throw new Error("TypeError", "Cannot convert a Symbol to string");
    return display(value);
  }

  record Accessor(Object read, Object write) {}

  record Attributes(boolean writable, boolean enumerable, boolean configurable) {
    static final Attributes DEFAULT = new Attributes(true, true, true);
    static final Attributes METHOD = new Attributes(true, false, true);
    static final Attributes INFO = new Attributes(false, false, true);
    static final Attributes FIXED = new Attributes(false, false, false);
    static final Attributes LENGTH = new Attributes(true, false, false);
  }

  // Only literal objects participate. A shape describes ordered own string keys.
  // The per-site cache retains no object, property value or realm.
  private record Layout(List<String> keys, Object[] values) {}

  private record Hit(List<String> keys, String key, int slot) {}

  private static final class Literal extends Obj {
    Layout layout;
    int reads;

    void invalidate() {
      layout = null;
      reads = 0;
    }

    Literal(Realm owner) {
      super(owner, owner.objectPrototype);
    }

    Layout layout() {
      if (layout != null) return layout;
      // A single lookup costs less than materializing the ordered slots.
      if (properties.size() > 16 || reads > 2) return null;
      if (reads++ < 2) return null;
      List<String> names = new ArrayList<>();
      for (Object k : properties.keySet()) {
        if (!(k instanceof String name) || name.length() > 128) return null;
        names.add(name);
      }
      var keys = owner.shapes.computeIfAbsent(List.copyOf(names), x -> x);
      if (owner.shapes.size() > 256) owner.shapes.pollFirstEntry();
      return layout = new Layout(keys, properties.values().toArray());
    }

    @Override
    void write(Object key, Object value) {
      invalidate();
      super.write(key, value);
    }

    @Override
    void remove(Object key) {
      invalidate();
      super.remove(key);
    }
  }

  static CallSite linkRead(MethodHandles.Lookup ignored, String name, MethodType type)
      throws ReflectiveOperationException {
    var target = MethodHandles.lookup().findVirtual(ReadSite.class, "read", type);
    return new ConstantCallSite(target.bindTo(new ReadSite()));
  }

  private static final class SmallKeys {
    static final String[] indices = new String[256], characters = new String[256];

    static {
      for (int i = 0; i < 256; i++) {
        indices[i] = Integer.toString(i);
        characters[i] = String.valueOf((char) i);
      }
    }
  }

  private static final class ReadSite {
    private volatile Hit last;

    void read(Realm realm, Frame f) {
      var i = f.code.instructions().get(f.pc);
      Object receiver = f.regs[i.left()];
      Object raw = i.data() instanceof Integer slot ? f.regs[slot] : i.data();
      if (raw instanceof Double n) {
        int index = n.intValue();
        if (index >= 0 && index == n) {
          if (receiver instanceof String text && index < text.length()) {
            realm.next(f);
            char ch = text.charAt(index);
            f.regs[i.dest()] = ch < 256 ? SmallKeys.characters[ch] : String.valueOf(ch);
            return;
          }
          if (receiver instanceof BinaryData.Typed typed && index < typed.count()) {
            realm.next(f);
            f.regs[i.dest()] = typed.readIndex(index);
            return;
          }
          if (index < 256) raw = SmallKeys.indices[index];
        }
      }
      if (raw instanceof String key
          && receiver instanceof Obj obj
          && (obj.array && obj.getClass() == Obj.class
              || obj instanceof Literal && i.data() instanceof Integer)) {
        // Computed keys can alternate on every iteration. Avoid populating a shape
        // cache on each key change. Missing properties and getters need full lookup.
        Object item = obj.properties.get(key);
        if (item != null && !(item instanceof Accessor || item instanceof Cell)) {
          realm.next(f);
          f.regs[i.dest()] = item;
          return;
        }
      }
      if (i.data() instanceof String key && receiver instanceof Literal obj) {
        Layout layout = obj.layout();
        if (layout != null) {
          Hit hit = last;
          int slot;
          if (hit != null && hit.keys == layout.keys && hit.key.equals(key)) {
            slot = hit.slot;
            realm.cacheHits++;
          } else {
            slot = layout.keys.indexOf(key);
            if (slot >= 0) last = new Hit(layout.keys, key, slot);
          }
          if (slot >= 0
              && !(layout.values[slot] instanceof Accessor
                  || layout.values[slot] instanceof Cell)) {
            realm.next(f);
            f.regs[i.dest()] = layout.values[slot];
            return;
          }
        }
      }
      realm.opPROPERTY(f);
    }
  }

  private static final class Arguments extends Obj {
    Arguments(Realm owner) {
      super(owner, owner.objectPrototype);
    }
  }

  static class Obj {
    private Map<Object, Attributes> flags;

    void setAttributes(Object key, Attributes attr) {
      if (flags == null) flags = new HashMap<>();
      flags.put(key, attr);
    }

    Attributes attributes(Object key) {
      if (flags != null && flags.containsKey(key)) return flags.get(key);
      if (array && key.equals("length")) return Attributes.LENGTH;
      if (this instanceof Closure && (key.equals("name") || key.equals("length")))
        return Attributes.INFO;
      if (this instanceof Builtin || this instanceof ErrorConstructor) {
        if (key.equals("length") || key.equals("name")) return Attributes.INFO;
        if (key.equals("prototype")) return Attributes.FIXED;
      }
      if (properties.get(key) instanceof Cell c && c.constant) return Attributes.FIXED;
      return Attributes.DEFAULT;
    }

    void materializePrototype(Object key) {
      if (this instanceof Closure && key.equals("prototype")) get(key);
    }

    boolean owns(Object key) {
      return this instanceof BinaryData.Typed typed && typed.indexed(key)
          ? typed.validIndex(key)
          : properties.containsKey(key);
    }

    boolean writable(Object key) {
      for (Obj current = this; current != null; current = current.prototype)
        if (current instanceof BinaryData.Typed t && t.indexed(key)) return !t.buffer.immutable;
        else if (current.properties.containsKey(key)) return current.attributes(key).writable;
      return true;
    }

    void remove(Object key) {
      properties.remove(key);
      if (flags != null) flags.remove(key);
    }

    final Realm owner;
    Obj prototype;
    boolean array;
    boolean extensible = true;

    static long index(Object value) {
      if (!(value instanceof String key)) return -1;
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

    void write(Object key, Object value) {
      write(key, value, true);
    }

    void write(Object key, Object value, boolean strict) {
      if (this instanceof Builtin && key.equals("prototype") && !properties.containsKey(key))
        setAttributes(key, Attributes.DEFAULT);
      if (array) {
        if (key.equals("length")) {
          if (!writeLength(value, strict) && strict)
            throw new Error("TypeError", "Read-only length");
          return;
        } else {
          long i = index(key);
          if (i >= (double) properties.get("length")) properties.put("length", i + 1d);
        }
      }
      properties.put(key, value);
    }

    boolean writeLength(Object value, boolean strict) {
      double length = arrayLength(value);
      if (!attributes("length").writable) return false;
      setLength(length, strict, false);
      return true;
    }

    private static double arrayLength(Object value) {
      if (value instanceof Double d && d >= 0 && d <= 4294967295L && d == Math.floor(d))
        return d + 0d;
      double size = Integer.toUnsignedLong(Realm.int32(number(value)));
      if (size != number(value)) throw new Error("RangeError", "Invalid array length");
      return size;
    }

    private void setLength(Object value, boolean strict, boolean lock) {
      double size = (double) value;
      if (size < (double) properties.get("length")) {
        long barrier = -1;
        if (flags != null)
          for (var attr : flags.entrySet())
            if (!attr.getValue().configurable) barrier = Math.max(barrier, index(attr.getKey()));
        double limit = Math.max(size, barrier + 1);
        properties.keySet().removeIf(k -> index(k) >= limit);
        if (flags != null) flags.keySet().removeIf(k -> index(k) >= limit);
        if (limit > size) {
          properties.put("length", limit);
          if (lock) setAttributes("length", Attributes.FIXED);
          if (strict) throw new Error("TypeError", "Cannot delete array element");
          return;
        }
      }
      properties.put("length", size + 0d);
    }

    final Map<Object, Object> properties = new LinkedHashMap<>();

    Obj(Realm owner, Obj prototype) {
      this.owner = owner;
      this.prototype = prototype;
    }

    List<String> ownNames() {
      if (this instanceof Closure) get("prototype");
      List<String> names = new ArrayList<>();
      for (Object key : properties.keySet()) if (key instanceof String name) names.add(name);
      names.sort(Comparator.comparingLong(k -> index(k) < 0 ? Long.MAX_VALUE : index(k)));
      return names;
    }

    boolean enumerable(Object key) {
      return properties.containsKey(key) && attributes(key).enumerable;
    }

    Iterator<String> enumerate() {
      Set<String> seen = new HashSet<>();
      List<String> result = new ArrayList<>();
      for (Obj o = this; o != null; o = o.prototype)
        for (String name : o.ownNames()) if (seen.add(name) && o.enumerable(name)) result.add(name);
      return result.stream().filter(this::has).iterator();
    }

    boolean has(Object key) {
      for (Obj current = this; current != null; current = current.prototype) {
        if (current instanceof Realm.ModuleNamespace ns) ns.observe(key);
        if (current instanceof Reflection proxy) return proxy.has(key);
        if (current.properties.containsKey(key)) return true;
      }
      return false;
    }

    Object get(Object key) {
      return lookup(key, this);
    }

    Object lookup(Object key, Object receiver) {
      for (Obj current = this; current != null; current = current.prototype) {
        if (current instanceof Realm.ModuleNamespace ns) ns.observe(key);
        if (current instanceof BinaryData.Typed t && t.indexed(key)) return t.get(key);
        if (current instanceof Reflection proxy) return proxy.fetch(key, receiver);
        if (current.properties.containsKey(key)) return current.properties.get(key);
      }
      return UNDEFINED;
    }

    public String toString() {
      return "[object Object]";
    }
  }

  private record Namespace(Map<String, ?> methods) {}

  private record Deferred(Runnable init) {}

  private static class Cell {
    Object get() {
      if (value == EMPTY)
        throw new Error("ReferenceError", "Uninitialized export", Error.Origin.UNINITIALIZED);
      if (value instanceof Deferred lazy) lazy.init.run();
      return value;
    }

    boolean variable, intrinsic;
    final boolean constant;
    Object value;

    void set(Object next, boolean strict) {
      value = next;
    }

    Cell(boolean constant, Object value) {
      this.constant = constant;
      this.value = value;
    }
  }

  private record ModuleSource(String id, String source) {}

  @FunctionalInterface
  public interface ModuleResolver {
    String source(String id);

    /** Opt in to an opaque source object for a host-defined module. */
    default boolean hasSourceObject(String id) {
      return false;
    }

    default byte[] bytes(String id) {
      String text = source(id);
      return text == null ? null : text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    default String resolve(String from, String specifier) {
      return specifier;
    }
  }

  private static final class Env {
    Set<String> imports = Set.of();
    final Env parent;
    final Map<String, Cell> cells;

    Env(Env parent) {
      this(parent, new HashMap<>());
    }

    Env(Env parent, Map<String, Cell> cells) {
      this.parent = parent;
      this.cells = cells;
    }

    Cell writable(String id) {
      for (Env e = this; e != null; e = e.parent) {
        Cell c = e.cells.get(id);
        if (c == null) continue;
        if (e.imports.contains(id)) throw new Error("TypeError", "Cannot assign import");
        if (c.value == EMPTY)
          throw new Error("ReferenceError", "Uninitialized " + id, Error.Origin.UNINITIALIZED);
        return c;
      }
      return null;
    }

    Cell resolve(String id) {
      Cell cell = find(id);
      if (cell == null) throw new Error("ReferenceError", "Unknown " + id);
      return cell;
    }

    Cell find(String id) {
      for (Env e = this; e != null; e = e.parent) {
        Cell c = e.cells.get(id);
        if (c != null) {
          if (c.value == EMPTY)
            throw new Error("ReferenceError", "Uninitialized " + id, Error.Origin.UNINITIALIZED);
          return c;
        }
      }
      return null;
    }
  }

  private static final class ActiveTry {
    final Handler handler;
    final Env outer;
    final ActiveTry parent;
    boolean caught, cleaning;
    Object pendingReturn = EMPTY, completion;
    Error pendingError;
    Instruction pendingJump;
    int remainingHandlers;

    ActiveTry(Frame f, Handler h) {
      handler = h;
      outer = f.env;
      parent = f.active;
    }
  }

  static final class Frame {
    Frame caller, child;
    Baseline program;

    // The program counter already identifies the suspension and its live registers.
    Instruction suspension() {
      return code.instructions().get(pc - 1);
    }

    ActiveTry active;
    // Nonnegative destinations name the caller register for a JS-to-JS call.
    static final int DISCARD = -3;
    static final int SCRIPT = -2;
    static final int HOST_CALL = -1;
    final Code code;
    final Object[] regs;
    int dest;
    Env env;
    int pc;
    int depth;
    Object result = UNDEFINED;
    Closure callee;
    Obj evalHome;

    Obj home() {
      return callee == null ? evalHome : callee.home;
    }

    int yieldSlot = -1;
    boolean constructing;
    Object newTarget;
    Object receiver = UNDEFINED;

    Frame(Code code, Env env, int dest) {
      this.code = code;
      this.env = env;

      this.dest = dest;
      regs = new Object[code.registers()];
    }
  }

  private static final class Generator extends Obj {
    Frame suspended;
    ArrayDeque<Runnable> requests;
    boolean draining, busy;
    boolean running, started, async;

    Generator(Realm owner, Frame frame) {
      super(owner, frame.code.async() ? owner.generatorPrototype : owner.syncGeneratorPrototype);
      suspended = frame;
      async = frame.code.async();
    }
  }

  public enum Execution {
    BASELINE,
    TIERED,
    EAGER
  }

  public static final class Realm {
    private final Execution execution;
    private long compiledCalls, cacheHits;
    private final LinkedHashMap<List<String>, List<String>> shapes = new LinkedHashMap<>();

    public long propertyCacheHits() {
      check();
      return cacheHits;
    }

    public long compiledCalls() {
      check();
      return compiledCalls;
    }

    void tick() {
      charge(1);
    }

    void charge(int count) {
      if ((remaining -= count) < 0 || retired || Thread.currentThread().isInterrupted()) cancel();
    }

    final Obj objectPrototype = new Obj(this, null);
    private Obj iteratorPrototype;

    Obj iterators() {
      if (iteratorPrototype == null) {
        iteratorPrototype = new Obj(this, objectPrototype);
        Iterators.install(this, iteratorPrototype);
      }
      return iteratorPrototype;
    }

    static final Symbol disposeKey = new Symbol("Symbol.dispose"),
        asyncDisposeKey = new Symbol("Symbol.asyncDispose");
    static final Symbol hasInstanceKey = new Symbol("Symbol.hasInstance");
    static final Symbol unscopablesKey = new Symbol("Symbol.unscopables");
    static final Symbol primitiveKey = new Symbol("Symbol.toPrimitive");
    static final Symbol matchKey = new Symbol("Symbol.match"),
        searchKey = new Symbol("Symbol.search"),
        matchAllKey = new Symbol("Symbol.matchAll");
    Obj regexPrototype;
    Builtin regexpConstructor;
    Regex.Legacy regexLegacy;

    void regexes() {
      if (regexPrototype == null) {
        regexPrototype = new Obj(this, objectPrototype);
        Regex.install(this, regexPrototype);
      }
    }

    static final Symbol splitKey = new Symbol("Symbol.split"),
        replaceKey = new Symbol("Symbol.replace");
    static final Symbol tagKey = new Symbol("Symbol.toStringTag");
    final Obj functionPrototype = new Builtin(this, "", 0, (self, args) -> UNDEFINED);
    final Obj globalObject = new Obj(this, objectPrototype);
    private final ArrayDeque<Runnable> jobs = new ArrayDeque<>();
    final Obj promisePrototype = new Obj(this, objectPrototype);
    private Builtin promiseConstructor;

    /** Runs a complete FIFO microtask checkpoint on the owning thread. */
    public void drainJobs() {
      check();
      if (nesting != 0) throw new IllegalStateException("Checkpoint during evaluation");
      boundary(
          () -> {
            if (finalizers != null) finalizers.enqueue(this, jobs);
            do {
              while (!jobs.isEmpty()) {
                if (--remaining < 0 || Thread.currentThread().isInterrupted()) cancel();
                jobs.removeFirst().run();
              }
            } while (binary != null && binary.pollWaiters());
            if (keptTargets != null) keptTargets.clear();
            return UNDEFINED;
          });
    }

    final class Promise extends Obj {
      final List<Runnable> reactions = new ArrayList<>();
      boolean settled, rejected, locked;
      Object result;

      Promise() {
        super(Realm.this, promisePrototype);
        if (promiseConstructor == null) promises();
      }

      void observe(Runnable action) {
        if (settled) jobs.addLast(action);
        else reactions.add(action);
      }

      void settle(Object value, boolean failed) {
        if (settled) return;
        settled = true;
        result = value;
        rejected = failed;
        jobs.addAll(reactions);
        reactions.clear();
      }

      void resolve(Object value, boolean failed) {
        if (locked) return;
        locked = true;
        adopt(value, failed);
      }

      void adopt(Object value, boolean failed) {
        if (!failed && value == this) {
          settle(reason(new Error("TypeError", "Promise cycle")), true);
          return;
        }
        if (!failed && value instanceof Obj obj) {
          Object then;
          try {
            then = read(obj, "then");
          } catch (Error e) {
            if (e.kind.equals("Cancelled")) throw e;
            settle(reason(e), true);
            return;
          }
          if (typeOf(then).equals("function")) {
            jobs.addLast(
                () -> {
                  boolean[] used = {false};
                  Builtin yes =
                      new Builtin(
                          Realm.this,
                          "",
                          1,
                          (s, a) -> {
                            if (!used[0]) {
                              used[0] = true;
                              adopt(arg(a, 0), false);
                            }
                            return UNDEFINED;
                          });
                  Builtin no =
                      new Builtin(
                          Realm.this,
                          "",
                          1,
                          (s, a) -> {
                            if (!used[0]) {
                              used[0] = true;
                              settle(arg(a, 0), true);
                            }
                            return UNDEFINED;
                          });
                  try {
                    invokeCallback(then, obj, yes, no);
                  } catch (Error e) {
                    if (e.kind.equals("Cancelled")) throw e;
                    if (!used[0]) settle(reason(e), true);
                  }
                });
            return;
          }
        }
        settle(value, failed);
      }

      Object chain(Object yes, Object no) {
        Obj ctor = promiseSpecies(this);
        Promise direct = ctor == promiseConstructor ? new Promise() : null;
        Capability custom = direct == null ? capability(ctor) : null;
        observe(
            () -> {
              Object action = rejected ? no : yes;
              Object value = result;
              boolean failure = rejected;
              if (typeOf(action).equals("function")) {
                try {
                  value = callback(action, result);
                  failure = false;
                } catch (Error e) {
                  value = reason(e);
                  failure = true;
                }
              }
              if (direct != null) direct.resolve(value, failure);
              else callback(failure ? custom.reject : custom.resolve, value);
            });
        return direct != null ? direct : custom.result;
      }
    }

    private Obj promiseSpecies(Obj promise) {
      Object c = read(promise, "constructor");
      if (c == UNDEFINED) return promiseConstructor;
      Object species = read(requireObject(c), speciesKey);
      if (species == null || species == UNDEFINED) return promiseConstructor;
      if (!(species instanceof Obj ctor) || !constructor(ctor))
        throw new Error("TypeError", "Invalid Promise species");
      return ctor;
    }

    private Object reason(Error error) {
      if (error.kind.equals("Cancelled")) throw error;
      if (error.thrown != error) return error.thrown;
      errors();
      Obj proto = errorPrototypes.get(error.kind);
      if (proto == null) return error;
      ErrorValue value = new ErrorValue(this, proto, error.kind);
      value.detail("message", error.getMessage().substring(error.kind.length() + 2));
      return value;
    }

    private void reject(Promise pending, Error e) {
      pending.resolve(reason(e), true);
    }

    private Object callback(Object fn, Object... args) {
      return invokeCallback(fn, UNDEFINED, args);
    }

    Object invokeCallback(Object fn, Object receiver, Object... args) {
      if (fn instanceof Obj foreign && foreign.owner != this && !(fn instanceof Reflection))
        return callRelated(foreign, receiver, args, false);
      if (fn instanceof Reflection proxy)
        return boundary(() -> proxy.invoke(this, receiver, args, false, proxy));
      if (fn instanceof Builtin nativeFn)
        return boundary(() -> nativeFn.body.apply(receiver, args));
      if (fn instanceof Host h) return importValue(h.invoke(args));
      return boundary(
          () -> {
            Frame called = frame(fn, args, Frame.DISCARD);
            if (!called.code.arrow()) called.receiver = receiver;
            return start(called);
          });
    }

    Promise resolved(Object value) {
      if (value instanceof Promise p && read(p, "constructor") == promiseConstructor) return p;
      Promise promise = new Promise();
      promise.resolve(value, false);
      return promise;
    }

    private void installMethod(Obj target, Element member) {
      Object key = member.key;
      Object fn = member.fn;
      if (key instanceof Brand) {
        Object old = target.properties.get(key);
        if (!target.extensible
            || old != null
                && !(old instanceof Accessor a
                    && (member.kind == Op.GETTER && a.read == null
                        || member.kind == Op.SETTER && a.write == null)))
          throw new Error("TypeError", "Cannot install private member");
      }
      if (member.kind == Op.DEFINE) target.properties.put(key, fn);
      else {
        Accessor prior =
            target.properties.get(key) instanceof Accessor acc ? acc : new Accessor(null, null);
        target.properties.put(
            key,
            member.kind == Op.GETTER
                ? new Accessor(fn, prior.write)
                : new Accessor(prior.read, fn));
      }
      target.setAttributes(
          key,
          key instanceof Brand && member.kind == Op.DEFINE ? Attributes.FIXED : Attributes.METHOD);
    }

    private void initialize(Obj target, List<Element> fields) {
      if (fields == null) return;
      if (target instanceof ModuleNamespace
          && fields.stream().anyMatch(e -> e.key instanceof Brand))
        throw new Error("TypeError", "Cannot install private elements on a module namespace");
      for (Element e : fields)
        if (e.kind != Op.INIT && e.kind != Op.ENTER) installMethod(target, e);
      for (Element e : fields) {
        if (e.kind == Op.ENTER) invokeCallback(e.fn, target);
        if (e.kind == Op.INIT) {
          Object v = e.fn == null ? UNDEFINED : invokeCallback(e.fn, target);
          for (Object transform : e.transforms) v = invokeCallback(transform, target, v);
          if (e.key instanceof Brand) {
            if (!target.extensible || target.properties.containsKey(e.key))
              throw new Error("TypeError", "Cannot install private field");
            target.properties.put(e.key, v);
            target.setAttributes(e.key, new Attributes(true, false, false));
          } else if (target instanceof Reflection
              || target instanceof ModuleNamespace
              || target.properties.containsKey(e.key)) {
            Obj descriptor = new Obj(this, null);
            describeNumber(descriptor, v);
            define(target, e.key, descriptor);
          } else {
            if (!target.extensible) throw new Error("TypeError", "Cannot add field");
            target.properties.put(e.key, v);
          }
        }
      }
    }

    private Object nameKey(Frame frame, Object key) {
      if (key == InferredName.FIELD) return frame.callee.properties.get("name");
      return key instanceof Integer slot ? propertyKey(frame.regs[slot]) : key;
    }

    private Object checkedDecoratorFunction(Object value) {
      if (!typeOf(value).equals("function"))
        throw new Error("TypeError", "Expected decorator function");
      return value;
    }

    private Object decorate(
        Decorator decorator,
        Object[] registers,
        Object value,
        String kind,
        Object name,
        ClassMethod member,
        Object key,
        List<Element> extra) {
      Obj context = new Obj(this, objectPrototype);
      context.write("kind", kind);
      context.write("name", name);
      if (member != null) {
        context.write("static", member.isStatic());
        boolean hidden = key instanceof Brand;
        context.write("private", hidden);
        Obj access = new Obj(this, objectPrototype);
        context.write("access", access);
        method(
            access,
            "has",
            1,
            (self, args) -> {
              Obj o = requireObject(arg(args, 0));
              return hidden ? o.properties.containsKey(key) : o.has(key);
            });
        if (!kind.equals("setter"))
          method(
              access,
              "get",
              1,
              (self, args) -> {
                Obj o = requireObject(arg(args, 0));
                if (!hidden) return read(o, key);
                if (!o.properties.containsKey(key))
                  throw new Error("TypeError", "Invalid private receiver");
                Object v = o.properties.get(key);
                return v instanceof Accessor a ? invokeCallback(a.read, o) : v;
              });
        if (!kind.equals("method") && !kind.equals("getter"))
          method(
              access,
              "set",
              2,
              (self, args) -> {
                Obj o = requireObject(arg(args, 0));
                Object v = arg(args, 1);
                if (!hidden) assign(o, key, v);
                else if (!o.properties.containsKey(key))
                  throw new Error("TypeError", "Invalid private receiver");
                else if (o.properties.get(key) instanceof Accessor a) invokeCallback(a.write, o, v);
                else o.properties.put(key, v);
                return UNDEFINED;
              });
      }
      boolean[] open = {true};
      method(
          context,
          "addInitializer",
          1,
          (self, args) -> {
            if (!open[0]) throw new Error("TypeError", "Decorator has returned");
            extra.add(new Element(null, Op.ENTER, checkedDecoratorFunction(arg(args, 0))));
            return UNDEFINED;
          });
      try {
        return invokeCallback(
            registers[decorator.function()],
            decorator.receiver() < 0 ? UNDEFINED : registers[decorator.receiver()],
            value,
            context);
      } finally {
        open[0] = false;
      }
    }

    private void decoratedMember(
        ClassMethod spec,
        Object[] registers,
        Object key,
        String name,
        Closure fn,
        Obj home,
        List<Element> fields,
        List<Element> leading) {
      boolean field = spec.kind() == Op.INIT;
      String kind =
          spec.accessor()
              ? "accessor"
              : switch (spec.kind()) {
                case GETTER -> "getter";
                case SETTER -> "setter";
                case INIT -> "field";
                default -> "method";
              };
      List<Element> extra = field ? new ArrayList<>() : leading;
      List<Object> transforms = new ArrayList<>();
      Object current = field ? UNDEFINED : fn;
      Object storage = key;
      Obj pair = null;
      if (spec.accessor()) {
        Brand slot = new Brand();
        storage = slot;
        pair = new Obj(this, objectPrototype);
        method(
            pair,
            "get",
            0,
            (self, args) -> {
              Obj o = requireObject(self);
              if (!o.properties.containsKey(slot))
                throw new Error("TypeError", "Invalid accessor receiver");
              return o.properties.get(slot);
            });
        method(
            pair,
            "set",
            1,
            (self, args) -> {
              Obj o = requireObject(self);
              if (!o.properties.containsKey(slot))
                throw new Error("TypeError", "Invalid accessor receiver");
              o.properties.put(slot, arg(args, 0));
              return UNDEFINED;
            });
        current = pair;
      }
      for (Decorator dec : spec.decorators()) {
        Object replacement =
            decorate(
                dec, registers, current, kind, key instanceof Brand ? name : key, spec, key, extra);
        if (replacement == UNDEFINED) continue;
        if (spec.accessor()) {
          Obj result = requireObject(replacement);
          for (String prop : List.of("get", "set", "init")) {
            Object v = read(result, prop);
            if (v == UNDEFINED) continue;
            checkedDecoratorFunction(v);
            if (prop.equals("init")) transforms.addFirst(v);
            else pair.write(prop, v);
          }
        } else if (field) transforms.addFirst(checkedDecoratorFunction(replacement));
        else current = checkedDecoratorFunction(replacement);
      }
      if (pair != null) {
        for (Op op : List.of(Op.GETTER, Op.SETTER)) {
          Element e = new Element(key, op, pair.get(op == Op.GETTER ? "get" : "set"));
          if (key instanceof Brand) fields.add(e);
          else installMethod(home, e);
        }
      }
      if (field) {
        fields.add(new Element(storage, Op.INIT, fn, List.copyOf(transforms)));
        fields.addAll(extra);
      } else {
        Element e = new Element(key, spec.kind(), current);
        if (key instanceof Brand) fields.add(e);
        else installMethod(home, e);
      }
    }

    private Object createClass(ClassBody body, Frame frame, boolean privateScope) {
      Env outer = frame.env;
      Object[] registers = frame.regs;
      Env scope = new Env(outer);
      Closure ctor = new Closure(this, body.constructor(), scope);
      ctor.classConstructor = true;
      if (body.name() != null)
        (privateScope ? outer.parent : outer).cells.get(body.name()).value = ctor;
      Object keyName =
          body.inferredName() == null ? body.name() : nameKey(frame, body.inferredName());
      ctor.properties.put("name", keyName == null ? "" : functionName(keyName));
      ctor.setAttributes("name", Attributes.INFO);
      Obj prototype = (Obj) ctor.get("prototype");
      ctor.home = prototype;
      if (body.base() >= 0) {
        ctor.derived = true;
        ctor.implicit = body.implicit();
        Object base = registers[body.base()];
        if (base == null) prototype.prototype = null;
        else {
          if (!(base instanceof Obj candidate && constructor(candidate)))
            throw new Error("TypeError", "Invalid superclass");
          Obj parent = (Obj) base;
          Object proto = read(parent, "prototype");
          if (proto != null && !(proto instanceof Obj))
            throw new Error("TypeError", "Invalid superclass prototype");
          prototype.prototype = (Obj) proto;
          ctor.prototype = parent;
        }
      }
      ctor.setAttributes("prototype", Attributes.FIXED);
      prototype.setAttributes("constructor", Attributes.METHOD);
      var statics = new ArrayList<Element>();
      ctor.initializers = new ArrayList<>();
      List<Element> beforeStatic = null, beforeInstance = null;
      for (ClassMethod spec : body.methods()) {
        Object key = spec.name();
        String name;
        if (key instanceof PrivateName p) {
          name = p.id();
          key = scope.resolve(name).value;
        } else {
          if (key instanceof Integer slot) key = propertyKey(registers[slot]);
          if (spec.isStatic() && "prototype".equals(key))
            throw new Error("TypeError", "Invalid static class element");
          name = functionName(key);
        }
        Closure fn = spec.code() == null ? null : new Closure(this, spec.code(), scope);
        if (fn != null) {
          fn.method = true;
          fn.home = spec.isStatic() ? ctor : prototype;
          fn.properties.put(
              "name",
              (spec.kind() == Op.GETTER ? "get " : spec.kind() == Op.SETTER ? "set " : "") + name);
          fn.setAttributes("name", Attributes.INFO);
        }
        if (spec.accessor() || !spec.decorators().isEmpty()) {
          if (beforeStatic == null) {
            beforeStatic = new ArrayList<>();
            beforeInstance = new ArrayList<>();
          }
          decoratedMember(
              spec,
              registers,
              key,
              name,
              fn,
              spec.isStatic() ? ctor : prototype,
              spec.isStatic() ? statics : ctor.initializers,
              spec.isStatic() ? beforeStatic : beforeInstance);
          continue;
        }
        Element e = new Element(key, spec.kind(), fn);
        if (spec.kind() == Op.INIT || spec.kind() == Op.ENTER || key instanceof Brand)
          (spec.isStatic() ? statics : ctor.initializers).add(e);
        else installMethod(spec.isStatic() ? ctor : prototype, e);
      }
      if (beforeStatic != null) {
        statics.addAll(0, beforeStatic);
        ctor.initializers.addAll(0, beforeInstance);
      }
      Obj result = ctor;
      if (body.decorators().isEmpty()) {
        initialize(ctor, statics);
        return ctor;
      }
      List<Element> extra = new ArrayList<>();
      for (Decorator dec : body.decorators()) {
        Object replacement =
            decorate(dec, registers, result, "class", ctor.get("name"), null, null, extra);
        if (replacement != UNDEFINED) result = requireObject(checkedDecoratorFunction(replacement));
      }
      initialize(ctor, statics);
      initialize(result, extra);
      return result;
    }

    private Map<String, Obj> intrinsicPrototypes;

    void recordPrototype(String name, Obj prototype) {
      if (intrinsicPrototypes == null) intrinsicPrototypes = new HashMap<>();
      intrinsicPrototypes.put(name, prototype);
    }

    Obj intrinsicPrototype(String name) {
      if (intrinsicPrototypes == null || !intrinsicPrototypes.containsKey(name)) {
        switch (name) {
          case "Date" -> DateValue.install(this);
          case "DisposableStack", "AsyncDisposableStack" -> Resources.install(this);
          default -> Keyed.install(this, name);
        }
      }
      return intrinsicPrototypes.get(name);
    }

    static Realm functionRealm(Obj target) {
      while (true) {
        if (target instanceof Bound b && b.target instanceof Obj o) target = o;
        else if (target instanceof Reflection p) target = p.functionTarget();
        else return target.owner;
      }
    }

    boolean constructor(Obj o) {
      if (o.owner != this) return o.owner.constructor(o);
      if (o instanceof Reflection proxy) return proxy.constructible();
      if (o instanceof Closure c)
        return !c.method && !c.code.arrow() && !c.code.async() && !c.code.generator();
      return o instanceof ErrorConstructor
          || o instanceof Builtin b
              && (b.construct != null
                  || b == promiseConstructor
                  || b == arrayConstructor
                  || b == objectConstructor
                  || b.get("prototype") == functionPrototype
                  || iteratorPrototype != null && b.get("prototype") == iteratorPrototype);
    }

    Object constructReflect(Obj fn, Object[] args, Obj newTarget) {
      if (fn instanceof Reflection p)
        return boundary(() -> p.invoke(this, UNDEFINED, args, true, newTarget));
      if (fn.owner != this) return callRelated(fn, UNDEFINED, args, newTarget);
      if (fn instanceof Bound bound && bound.target instanceof Obj target)
        return constructReflect(
            target, bound.combine.apply(args), newTarget == bound ? target : newTarget);
      Object value;
      if (fn instanceof ErrorConstructor error) {
        if (fn == newTarget) return error.invoke(args);
        Object proto = read(newTarget, "prototype");
        if (!(proto instanceof Obj)) {
          Realm fallback = functionRealm(newTarget);
          fallback.errors();
          proto = fallback.errorPrototypes.get(error.kind);
        }
        Obj result = (Obj) error.invoke(args);
        result.prototype = (Obj) proto;
        return result;
      } else if (fn instanceof Builtin b) {
        if (b == objectConstructor && fn != newTarget) value = new Obj(this, objectPrototype);
        else if (fn != newTarget && binary != null && binary.isBufferConstructor(b))
          return b.construct.apply(newTarget, args);
        else if (b.construct instanceof TargetConstructor)
          return b.construct.apply(newTarget, args);
        else if (b.construct != null) value = b.construct.apply(UNDEFINED, args);
        else if (b == arrayConstructor || b == objectConstructor)
          value = b.body.apply(UNDEFINED, args);
        else if (b == promiseConstructor) value = constructPromise(arg(args, 0));
        else if (b.get("prototype") == iteratorPrototype
            && iteratorPrototype != null
            && fn != newTarget) value = new Obj(this, functionRealm(newTarget).iterators());
        else throw new Error("TypeError", "Invalid constructor");
      } else return constructWithTarget(fn, args, newTarget);
      if (fn == newTarget || !(value instanceof Obj o)) return value;
      if (read(newTarget, "prototype") instanceof Obj proto && o != proto) {
        for (Obj a = proto; a != null; a = a.prototype)
          if (a == o) throw new Error("TypeError", "Prototype cycle");
        o.prototype = proto;
      } else {
        Realm fallback = functionRealm(newTarget);
        if (fn == objectConstructor) o.prototype = fallback.objectPrototype;
        else if (value instanceof DateValue d) {
          d.prototype = fallback.intrinsicPrototype("Date");
        } else if (value instanceof Keyed k) {
          k.prototype = fallback.intrinsicPrototype(k.intrinsicName());
        } else if (value instanceof Resources stack) {
          stack.prototype = fallback.intrinsicPrototype(stack.intrinsicName());
        } else if (value instanceof Regex regex) {
          Realm realm = fallback;
          realm.regexes();
          regex.prototype = realm.regexPrototype;
        } else if (value instanceof Closure closure) {
          Realm realm = fallback;
          closure.prototype =
              closure.code.async()
                  ? realm.asyncPrototype(closure.code.generator())
                  : closure.code.generator()
                      ? realm.generatorFunctionPrototype()
                      : realm.functionPrototype;
        } else if (fn == arrayConstructor && value instanceof Obj array) {
          fallback.arrays();
          array.prototype = fallback.arrayPrototype;
        } else if (value instanceof BinaryData.View view) {
          view.prototype = fallback.binaryData().prototypeFor(view);
        } else if (value instanceof ErrorValue error) {
          Realm realm = fallback;
          if (error.kind.equals("AggregateError")) {
            realm.promises();
            error.prototype = realm.aggregatePrototype;
          } else {
            realm.errors();
            error.prototype = realm.errorPrototypes.get(error.kind);
          }
        } else if (Finalizers.isRegistry(o)) {
          o.prototype = fallback.finalizers().prototype;
        } else if (value instanceof WeakTarget target) {
          target.prototype = fallback.weakRefs();
        } else if (value instanceof Box wrapper) {
          wrapper.prototype =
              wrapper.value instanceof String
                  ? fallback.stringPrototype
                  : wrapper.value instanceof Boolean
                      ? fallback.booleanPrototype
                      : fallback.numberPrototype;
        } else if (value instanceof Promise promise) {
          fallback.promises();
          promise.prototype = fallback.promisePrototype;
        } else if (value instanceof Intl.Value formatted) {
          formatted.prototype = fallback.international().prototypes.get(formatted.kind);
        } else if (value instanceof Shadow shadow) {
          shadow.prototype = fallback.shadowRealms();
        }
      }
      if (fn != newTarget && value instanceof BinaryData.View v && !(v instanceof BinaryData.Typed))
        v.revalidateConstruction();
      return value;
    }

    private Object constructUser(Object fn, Object... args) {
      return constructWithTarget(fn, args, null);
    }

    private Object constructWithTarget(Object fn, Object[] args, Obj target) {
      if (!(fn instanceof Closure c)
          || c.method
          || c.code.async()
          || c.code.generator()
          || c.code.arrow()) throw new Error("TypeError", "Expected constructor");
      return boundary(
          () -> {
            Frame called = frame(fn, args, Frame.DISCARD);
            prepareConstruction(called, args, target == null ? c : target);
            return execute(called);
          });
    }

    private Object promiseCapability(Object receiver, Object value, boolean failure) {
      if (!(receiver instanceof Obj ctor))
        throw new Error("TypeError", "Expected promise constructor");
      if (!failure && value instanceof Promise p && read(p, "constructor") == ctor) return p;
      if (ctor == promiseConstructor) {
        Promise result = new Promise();
        result.resolve(value, failure);
        return result;
      }
      Capability cap = capability(ctor);
      callback(failure ? cap.reject : cap.resolve, value);
      return cap.result;
    }

    private Object arrayOf(Object ctor, Object[] args) {
      if (!(ctor instanceof Obj c) || !constructor(c) || c == arrayConstructor)
        return elements(args);
      Obj target = requireObject(constructReflect(c, new Object[] {(double) args.length}, c));
      for (int i = 0; i < args.length; i++) createIndex(target, i, args[i]);
      assign(target, "length", (double) args.length);
      return target;
    }

    private record Capability(Object result, Object resolve, Object reject) {}

    private Capability capability(Object ctor) {
      if (!(ctor instanceof Obj obj) || !constructor(obj))
        throw new Error("TypeError", "Expected promise constructor");
      Object[] pair = {UNDEFINED, UNDEFINED};
      Builtin executor =
          new Builtin(
              this,
              "",
              2,
              (s, a) -> {
                if (pair[0] != UNDEFINED || pair[1] != UNDEFINED)
                  throw new Error("TypeError", "Executor already called");
                pair[0] = arg(a, 0);
                pair[1] = arg(a, 1);
                return UNDEFINED;
              });
      Object result = constructReflect(obj, new Object[] {executor}, obj);
      if (!typeOf(pair[0]).equals("function") || !typeOf(pair[1]).equals("function"))
        throw new Error("TypeError", "Expected resolvers");
      return new Capability(result, pair[0], pair[1]);
    }

    private Object combine(Object ctor, String name, Object input) {
      Capability cap = capability(ctor);
      boolean keyed = name.endsWith("Keyed"),
          settled = name.startsWith("allSettled"),
          any = name.equals("any"),
          race = name.equals("race");
      Cursor it = null;
      try {
        Object resolve = read((Obj) ctor, "resolve");
        if (!typeOf(resolve).equals("function")) throw new Error("TypeError", "Expected resolve");
        Obj out = keyed ? new Obj(this, null) : array(0);
        int[] remaining = {1};
        Runnable finish =
            () -> {
              if (--remaining[0] == 0 && !race) {
                if (any) {
                  Obj error = new ErrorValue(this, aggregatePrototype, "AggregateError");
                  error.write("errors", out);
                  error.write("message", "All promises were rejected");
                  callback(cap.reject, error);
                } else callback(cap.resolve, out);
              }
            };
        Obj bag = keyed ? requireObject(input) : null;
        Iterator<Object> names = keyed ? Reflection.keys(bag).iterator() : null;
        if (!keyed) it = new Cursor(input, false);
        for (int i = 0; ; i++) {
          tick();
          Object value, key;
          if (keyed) {
            if (!names.hasNext()) break;
            key = names.next();
            if (!bag.enumerable(key)) continue;
            value = read(bag, key);
          } else {
            key = Integer.toString(i);
            value = it.step(false);
            if (it.done) break;
          }
          if (!race) out.write(key, UNDEFINED);
          Obj p = requireObject(invokeCallback(resolve, ctor, value));
          boolean[] used = {false};
          remaining[0]++;
          Object[] callbacks = {cap.resolve, cap.reject};
          for (int j = 0; j < 2 && !race; j++) {
            boolean failure = j == 1;
            if (!settled && failure != any) continue;
            callbacks[j] =
                new Builtin(
                    this,
                    "",
                    1,
                    (s, a) -> {
                      if (used[0]) return UNDEFINED;
                      used[0] = true;
                      Object v = arg(a, 0);
                      if (settled) {
                        Obj record = new Obj(this, objectPrototype);
                        record.write("status", failure ? "rejected" : "fulfilled");
                        record.write(failure ? "reason" : "value", v);
                        v = record;
                      }
                      out.write(key, v);
                      finish.run();
                      return UNDEFINED;
                    });
          }
          invokeCallback(read(p, "then"), p, callbacks);
        }
        finish.run();
      } catch (Error e) {
        if (e.kind.equals("Cancelled")) throw e;
        if (it != null) it.closeAbrupt(e);
        callback(cap.reject, reason(e));
      }
      return cap.result;
    }

    private Obj aggregatePrototype;

    private void promises() {
      if (promiseConstructor != null) return;
      promiseConstructor =
          new Builtin(
              this,
              "Promise",
              1,
              (self, args) -> {
                throw new Error("TypeError", "Promise requires new");
              });
      install("Promise", promiseConstructor);
      errors();
      aggregatePrototype = new Obj(this, baseError.proto);
      aggregatePrototype.write("name", "AggregateError");
      Builtin aggregate =
          new Builtin(
              this,
              "AggregateError",
              2,
              (s, a) -> {
                ErrorValue error = new ErrorValue(this, aggregatePrototype, "AggregateError");
                if (arg(a, 1) != UNDEFINED) error.detail("message", string(a[1]));
                if (arg(a, 2) instanceof Obj opts && opts.has("cause"))
                  error.detail("cause", read(opts, "cause"));
                error.write("errors", arrayFrom(UNDEFINED, new Object[] {arg(a, 0)}));
                error.setAttributes("errors", Attributes.METHOD);
                return error;
              });
      aggregate.prototype = baseError;
      aggregate.construct = aggregate.body;
      aggregate.properties.put("prototype", aggregatePrototype);
      aggregatePrototype.write("constructor", aggregate);
      aggregatePrototype.write("message", "");
      for (String key : List.of("message", "name", "constructor"))
        aggregatePrototype.setAttributes(key, Attributes.METHOD);
      install("AggregateError", aggregate);
      promisePrototype.properties.put(tagKey, "Promise");
      promisePrototype.setAttributes(tagKey, Attributes.INFO);
      promisePrototype.setAttributes("constructor", Attributes.METHOD);
      promiseConstructor.properties.put(
          speciesKey,
          new Accessor(new Builtin(this, "get [Symbol.species]", 0, (s, a) -> s), null));
      promiseConstructor.setAttributes(speciesKey, Attributes.INFO);
      for (String name : List.of("all", "any", "race", "allSettled", "allKeyed", "allSettledKeyed"))
        method(promiseConstructor, name, 1, (s, a) -> combine(s, name, arg(a, 0)));
      method(
          promiseConstructor,
          "withResolvers",
          0,
          (s, a) -> {
            Capability c = capability(s);
            Obj record = new Obj(this, objectPrototype);
            record.write("promise", c.result);
            record.write("resolve", c.resolve);
            record.write("reject", c.reject);
            return record;
          });
      method(
          promiseConstructor,
          "try",
          1,
          (s, a) -> {
            requireObject(s);
            Object value;
            try {
              value =
                  callback(
                      arg(a, 0), a.length < 2 ? new Object[0] : Arrays.copyOfRange(a, 1, a.length));
            } catch (Error e) {
              return promiseCapability(s, reason(e), true);
            }
            return promiseCapability(s, value, false);
          });
      method(
          promisePrototype,
          "finally",
          1,
          (s, a) -> {
            Obj self = requireObject(s);
            Obj ctor = promiseSpecies(self);
            Object fn = arg(a, 0);
            Object[] pair = {fn, fn};
            if (typeOf(fn).equals("function"))
              for (int j = 0; j < 2; j++) {
                boolean failure = j == 1;
                pair[j] =
                    new Builtin(
                        this,
                        "",
                        1,
                        (ignored, args) -> {
                          Object value = arg(args, 0);
                          Obj result = requireObject(promiseCapability(ctor, callback(fn), false));
                          return invokeCallback(
                              read(result, "then"),
                              result,
                              new Builtin(
                                  this,
                                  "",
                                  0,
                                  (receiver, unused) -> {
                                    if (failure) throw Error.guest(value);
                                    return value;
                                  }));
                        });
              }
            return invokeCallback(read(self, "then"), self, pair);
          });

      promiseConstructor.properties.put("prototype", promisePrototype);
      promisePrototype.properties.put("constructor", promiseConstructor);
      method(
          promiseConstructor,
          "resolve",
          1,
          (self, args) -> promiseCapability(self, arg(args, 0), false));
      method(
          promiseConstructor,
          "reject",
          1,
          (self, args) -> promiseCapability(self, arg(args, 0), true));
      method(
          promisePrototype,
          "then",
          2,
          (self, args) -> {
            if (!(self instanceof Promise p)) throw new Error("TypeError", "Expected promise");
            return p.chain(arg(args, 0), arg(args, 1));
          });
      method(
          promisePrototype,
          "catch",
          1,
          (self, args) -> {
            return invokeCallback(read(box(self), "then"), self, UNDEFINED, arg(args, 0));
          });
    }

    private Promise constructPromise(Object executor) {
      if (!typeOf(executor).equals("function")) throw new Error("TypeError", "Expected executor");
      Promise p = new Promise();
      Builtin resolve =
          new Builtin(
              this,
              "",
              1,
              (self, args) -> {
                p.resolve(arg(args, 0), false);
                return UNDEFINED;
              });
      Builtin reject =
          new Builtin(
              this,
              "",
              1,
              (self, args) -> {
                p.resolve(arg(args, 0), true);
                return UNDEFINED;
              });
      try {
        callback(executor, resolve, reject);
      } catch (Error e) {
        reject(p, e);
      }
      return p;
    }

    private Object start(Frame f) {
      if (f.code.generator()) return generator(f);
      if (!f.code.async()) return execute(f);
      Promise result = new Promise();
      runAsync(f, result);
      return result;
    }

    private void runAsync(Frame f, Promise result) {
      try {
        Object value = execute(f);
        if (f.yieldSlot < 0) {
          result.resolve(value, false);
          return;
        }
        int dest = f.yieldSlot;
        f.yieldSlot = -1;
        Promise awaited = resolved(value);
        awaited.observe(
            () -> {
              if (awaited.rejected) {
                if (!unwind(f, EMPTY, Error.guest(awaited.result))) {
                  result.resolve(awaited.result, true);
                  return;
                }
              } else f.regs[dest] = awaited.result;
              runAsync(f, result);
            });
      } catch (Error e) {
        reject(result, e);
      }
    }

    private Obj generatorPrototype, syncGeneratorPrototype;
    private Obj generatorFunctionPrototype, asyncFunctionPrototype, asyncGeneratorFunctionPrototype;

    private Obj asyncPrototype(boolean generator) {
      Obj proto = generator ? asyncGeneratorFunctionPrototype : asyncFunctionPrototype;
      if (proto != null) return proto;
      proto = new Obj(this, functionPrototype);
      Builtin ctor = dynamicConstructor(generator, true);
      ctor.properties.put("prototype", proto);
      proto.properties.put("constructor", ctor);
      proto.setAttributes("constructor", Attributes.INFO);
      proto.properties.put(tagKey, ctor.get("name"));
      proto.setAttributes(tagKey, Attributes.INFO);
      if (generator) {
        generatorPrototypes(true);
        proto.properties.put("prototype", generatorPrototype);
        generatorPrototype.properties.put("constructor", proto);
        generatorPrototype.setAttributes("constructor", Attributes.INFO);
        generatorPrototype.properties.put(tagKey, "AsyncGenerator");
        generatorPrototype.setAttributes(tagKey, Attributes.INFO);
        proto.setAttributes("prototype", Attributes.INFO);
        asyncGeneratorFunctionPrototype = proto;
      } else asyncFunctionPrototype = proto;
      return proto;
    }

    private Obj generatorFunctionPrototype() {
      if (generatorFunctionPrototype == null) {
        generatorPrototypes(false);
        generatorFunctionPrototype = new Obj(this, functionPrototype);
        Builtin ctor = dynamicConstructor(true, false);
        ctor.properties.put("prototype", generatorFunctionPrototype);
        generatorFunctionPrototype.properties.put("constructor", ctor);
        generatorFunctionPrototype.setAttributes("constructor", Attributes.INFO);
        generatorFunctionPrototype.properties.put("prototype", syncGeneratorPrototype);
        syncGeneratorPrototype.properties.put("constructor", generatorFunctionPrototype);
        syncGeneratorPrototype.setAttributes("constructor", Attributes.INFO);
        generatorFunctionPrototype.setAttributes("prototype", Attributes.INFO);
        generatorFunctionPrototype.properties.put(tagKey, "GeneratorFunction");
        generatorFunctionPrototype.setAttributes(tagKey, Attributes.INFO);
      }
      return generatorFunctionPrototype;
    }

    private void generatorPrototypes(boolean async) {
      if (generatorPrototype == null) {
        Obj asyncIteratorPrototype = new Obj(this, objectPrototype);
        asyncIteratorPrototype.properties.put(
            asyncIteratorKey, new Builtin(this, "[Symbol.asyncIterator]", 0, (self, args) -> self));
        asyncIteratorPrototype.setAttributes(asyncIteratorKey, Attributes.METHOD);
        asyncIteratorPrototype.properties.put(
            asyncDisposeKey,
            new Builtin(
                this,
                "[Symbol.asyncDispose]",
                0,
                (self, args) -> {
                  Promise response = new Promise();
                  try {
                    Object fn = read(box(self), "return");
                    if (fn == null || fn == UNDEFINED) response.resolve(UNDEFINED, false);
                    else {
                      Promise result = resolved(invokeCallback(fn, self));
                      result.observe(
                          () ->
                              response.resolve(
                                  result.rejected ? result.result : UNDEFINED, result.rejected));
                    }
                  } catch (Error error) {
                    reject(response, error);
                  }
                  return response;
                }));
        asyncIteratorPrototype.setAttributes(asyncDisposeKey, Attributes.METHOD);
        generatorPrototype = new Obj(this, asyncIteratorPrototype);
        for (String operation : List.of("next", "return", "throw"))
          method(
              generatorPrototype,
              operation,
              1,
              (receiver, args) -> {
                Promise response = new Promise();
                if (!(receiver instanceof Generator g) || !g.async || g.owner != this) {
                  reject(response, new Error("TypeError", "Invalid async generator"));
                  return response;
                }
                if (g.requests == null) g.requests = new ArrayDeque<>();
                g.requests.add(
                    () -> {
                      Object input = arg(args, 0);
                      if (operation.equals("return")) {
                        try {
                          Promise awaited = resolved(input);
                          awaited.observe(
                              () ->
                                  resumeAsync(
                                      g,
                                      awaited.rejected ? "throw" : "return",
                                      awaited.result,
                                      response));
                        } catch (Error e) {
                          resumeAsync(g, "throw", reason(e), response);
                        }
                      } else resumeAsync(g, operation, input, response);
                    });
                drainGenerator(g);
                return response;
              });
      }
      if (!async && syncGeneratorPrototype == null) {
        syncGeneratorPrototype = new Obj(this, iterators());
        syncGeneratorPrototype.properties.put(tagKey, "Generator");
        syncGeneratorPrototype.setAttributes(tagKey, Attributes.INFO);
        for (String name : List.of("next", "return", "throw")) {
          method(
              syncGeneratorPrototype,
              name,
              1,
              (receiver, args) -> {
                if (!(receiver instanceof Generator g) || g.async || g.owner != this || g.running)
                  throw new Error("TypeError", "Invalid or executing generator");
                return boundary(() -> resume(g, name, arg(args, 0)));
              });
        }
      }
    }

    private Generator generator(Frame frame) {
      generatorPrototypes(frame.code.async());
      if (!frame.code.params().isEmpty()
          && (frame.code.params().getFirst().startsWith("@")
              || frame.code.params().getFirst().startsWith("..."))) {
        boundary(() -> execute(frame));
        frame.yieldSlot = -1;
      }
      Generator result = new Generator(this, frame);
      if (frame.callee.get("prototype") instanceof Obj proto) result.prototype = proto;
      return result;
    }

    Obj iteration(Object value, boolean done) {
      Obj result = new Obj(this, objectPrototype);
      result.properties.put("value", value);
      result.properties.put("done", done);
      return result;
    }

    private void drainGenerator(Generator g) {
      if (g.draining) return;
      g.draining = true;
      try {
        while (!g.busy && !g.requests.isEmpty()) {
          g.busy = true;
          g.requests.remove().run();
        }
      } finally {
        g.draining = false;
      }
    }

    private void resumeAsync(Generator g, String operation, Object input, Promise response) {
      try {
        Obj item = (Obj) boundary(() -> resume(g, operation, input));
        Frame frame = g.suspended;
        Object value = item.get("value");
        if (frame != null && "await".equals(frame.suspension().data())) {
          Promise awaited = resolved(value);
          awaited.observe(
              () -> resumeAsync(g, awaited.rejected ? "throw" : "next", awaited.result, response));
          return;
        }
        response.resolve(item, false);
      } catch (Error e) {
        reject(response, e);
      }
      g.busy = false;
      drainGenerator(g);
    }

    private Obj resume(Generator g, String operation, Object input) {
      Frame frame = g.suspended;
      g.suspended = null;
      if (frame == null || !g.started && !operation.equals("next")) {
        if (operation.equals("throw")) throw Error.guest(input);
        return iteration(operation.equals("return") ? input : UNDEFINED, true);
      }
      g.started = true;
      g.running = true;
      try {
        int slot = frame.yieldSlot;
        frame.yieldSlot = -1;
        if (slot >= 0 && "delegate".equals(frame.suspension().data())) {
          Cursor delegate = (Cursor) frame.regs[frame.suspension().right()];
          delegate.operation = operation;
          delegate.input = input;
        } else if (slot >= 0)
          switch (operation) {
            case "return" -> unwind(frame, input, null);
            case "throw" -> {
              Error error = Error.guest(input);
              if (!unwind(frame, EMPTY, error)) throw error;
            }
            default -> frame.regs[slot] = input;
          }
        Object result = execute(frame);
        if (frame.yieldSlot >= 0) g.suspended = frame;
        if (!g.async && g.suspended != null && "delegate".equals(frame.suspension().data()))
          return requireObject(result);
        return iteration(result, g.suspended == null);
      } finally {
        g.running = false;
      }
    }

    private final Thread owner = Thread.currentThread();

    final Obj stringPrototype = new Obj(this, objectPrototype);

    void method(Obj obj, String name, int length, NativeBody body) {
      obj.properties.put(name, new Builtin(this, name, length, body));
      obj.setAttributes(name, Attributes.METHOD);
    }

    private Builtin objectConstructor;

    Obj requireObject(Object value) {
      if (!(value instanceof Obj o)) throw new Error("TypeError", "Expected object");
      return o;
    }

    Obj descriptor(Obj target, Object key) {
      var desc = new Obj(this, objectPrototype);
      Object value = target.properties.get(key);
      Attributes flags = target.attributes(key);
      if (value instanceof Accessor a) {
        desc.properties.put("get", a.read == null ? UNDEFINED : a.read);
        desc.properties.put("set", a.write == null ? UNDEFINED : a.write);
      } else {
        desc.properties.put("value", value instanceof Cell c ? c.get() : value);
        desc.properties.put("writable", flags.writable);
      }
      desc.properties.put("enumerable", flags.enumerable);
      desc.properties.put("configurable", flags.configurable);
      return desc;
    }

    private Object accessor(Object value) {
      if (value == UNDEFINED) return null;
      if (typeOf(value).equals("function")) return value;
      throw new Error("TypeError", "Expected accessor function");
    }

    private record Description(
        Object value,
        Object getter,
        Object setter,
        Boolean writable,
        Boolean enumerable,
        Boolean configurable) {}

    Obj copyDescriptor(Obj input) {
      Description d = description(input);
      Obj copy = new Obj(this, objectPrototype);
      if (d.value != EMPTY) copy.write("value", d.value);
      if (d.writable != null) copy.write("writable", d.writable);
      if (d.getter != EMPTY) copy.write("get", d.getter == null ? UNDEFINED : d.getter);
      if (d.setter != EMPTY) copy.write("set", d.setter == null ? UNDEFINED : d.setter);
      if (d.enumerable != null) copy.write("enumerable", d.enumerable);
      if (d.configurable != null) copy.write("configurable", d.configurable);
      return copy;
    }

    private Description description(Obj obj) {
      Boolean enumerable = obj.has("enumerable") ? truth(read(obj, "enumerable")) : null;
      Boolean configurable = obj.has("configurable") ? truth(read(obj, "configurable")) : null;
      Object value = obj.has("value") ? read(obj, "value") : EMPTY;
      Boolean writable = obj.has("writable") ? truth(read(obj, "writable")) : null;
      Object getter = obj.has("get") ? accessor(read(obj, "get")) : EMPTY;
      Object setter = obj.has("set") ? accessor(read(obj, "set")) : EMPTY;
      if ((getter != EMPTY || setter != EMPTY) && (value != EMPTY || writable != null))
        throw new Error("TypeError", "Mixed descriptor");
      return new Description(value, getter, setter, writable, enumerable, configurable);
    }

    void define(Obj target, Object key, Obj desc) {
      if (target instanceof Reflection proxy) {
        if (!proxy.defineKey(this, key, desc))
          throw new Error("TypeError", "Proxy rejected definition");
        return;
      }
      applyDescription(target, key, description(desc));
    }

    void describeNumber(Obj desc, Object value) {
      desc.write("value", value);
      desc.write("enumerable", true);
      desc.write("configurable", true);
      desc.write("writable", true);
    }

    private void applyDescription(Obj target, Object key, Description desc) {
      if (target instanceof ModuleNamespace ns && key instanceof String) {
        if (!ns.owns(key)
            || desc.getter != EMPTY
            || desc.setter != EMPTY
            || Boolean.TRUE.equals(desc.configurable)
            || Boolean.FALSE.equals(desc.enumerable)
            || Boolean.FALSE.equals(desc.writable)
            || desc.value != EMPTY && !Objects.equals(desc.value, read(ns, key)))
          throw new Error("TypeError", "Cannot redefine module export");
        return;
      }
      if (target instanceof BinaryData.Typed t && t.indexed(key)) {
        if (t.buffer.immutable) {
          if (!t.validIndex(key)
              || desc.getter != EMPTY
              || desc.setter != EMPTY
              || Boolean.FALSE.equals(desc.enumerable)
              || Boolean.TRUE.equals(desc.configurable)
              || Boolean.TRUE.equals(desc.writable)
              || desc.value != EMPTY && !java.util.Objects.equals(desc.value, t.get(key)))
            throw new Error("TypeError", "Invalid numeric property");
          return;
        }
        if (!t.validIndex(key)
            || desc.getter != EMPTY
            || desc.setter != EMPTY
            || Boolean.FALSE.equals(desc.enumerable)
            || Boolean.FALSE.equals(desc.configurable)
            || Boolean.FALSE.equals(desc.writable))
          throw new Error("TypeError", "Invalid numeric property");
        if (desc.value != EMPTY) t.write(key, desc.value);
        return;
      }
      if (target.array && key.equals("length") && desc.value != EMPTY)
        desc =
            new Description(
                Obj.arrayLength(desc.value),
                desc.getter,
                desc.setter,
                desc.writable,
                desc.enumerable,
                desc.configurable);
      boolean exists = target.properties.containsKey(key);
      if (!exists && !target.extensible) throw new Error("TypeError", "Non-extensible object");
      Object previous = target.properties.get(key);
      Attributes old = exists ? target.attributes(key) : Attributes.FIXED;
      boolean enumerable = desc.enumerable == null ? old.enumerable : desc.enumerable;
      boolean configurable = desc.configurable == null ? old.configurable : desc.configurable;
      boolean writable = desc.writable == null ? old.writable : desc.writable;
      boolean access = desc.getter != EMPTY || desc.setter != EMPTY;
      boolean data = desc.value != EMPTY || desc.writable != null;
      Object value;
      if (access || !data && previous instanceof Accessor) {
        Accessor prior = previous instanceof Accessor ac ? ac : new Accessor(null, null);
        value =
            new Accessor(
                desc.getter == EMPTY ? prior.read : desc.getter,
                desc.setter == EMPTY ? prior.write : desc.setter);
        writable = false;
      } else
        value =
            desc.value != EMPTY
                ? desc.value
                : exists && !(previous instanceof Accessor) ? previous : UNDEFINED;
      if (exists
          && !old.configurable
          && (configurable
              || enumerable != old.enumerable
              || (previous instanceof Accessor) != (value instanceof Accessor)
              || !old.writable && (writable || !Objects.equals(previous, value))))
        throw new Error("TypeError", "Cannot redefine property");
      if (target.array
          && Obj.index(key) >= (double) target.properties.get("length")
          && !target.attributes("length").writable)
        throw new Error("TypeError", "Read-only array length");
      if (target.array && key.equals("length")) target.setLength(value, true, !writable);
      else target.write(key, value);
      target.setAttributes(key, new Attributes(writable, enumerable, configurable));
    }

    private List<Object> keys(Obj o) {
      return Reflection.keys(o);
    }

    private Obj defineMany(Obj target, Object descriptors) {
      Obj obj = box(descriptors);
      Map<Object, Description> pending = new LinkedHashMap<>();
      for (Object key : keys(obj))
        if (obj.enumerable(key)) pending.put(key, description(requireObject(read(obj, key))));
      pending.forEach((key, d) -> applyDescription(target, key, d));
      return target;
    }

    private Object integrity(Object value, boolean freeze, boolean test) {
      if (!(value instanceof Obj o)) return test ? true : value;
      if (o instanceof Reflection || o instanceof BinaryData.Typed) {
        boolean result = Reflection.extensions(o, !test);
        if (test && result) return false;
        if (!test && !result) throw new Error("TypeError", "Cannot prevent extensions");
        if (o instanceof BinaryData.Typed t && t.count() > 0) {
          if (test) return false;
          throw new Error("TypeError", "Cannot reconfigure typed array elements");
        }
        for (Object key : keys(o)) {
          Object current = test || freeze ? Reflection.desc(o, key) : UNDEFINED;
          if ((test || freeze) && current == UNDEFINED) continue;
          if (test) {
            Obj desc = (Obj) current;
            if (truth(desc.get("configurable")) || freeze && truth(desc.get("writable")))
              return false;
          } else {
            Obj desc = new Obj(this, null);
            desc.properties.put("configurable", false);
            if (freeze && ((Obj) current).owns("value")) desc.properties.put("writable", false);
            define(o, key, desc);
          }
        }
        return test ? true : o;
      }
      if (test && o.extensible) return false;
      o.extensible = false;
      for (Object key : keys(o)) {
        if (o instanceof ModuleNamespace && freeze && !test && key instanceof String)
          throw new Error("TypeError", "Cannot freeze namespace with exports");
        var attr = o.attributes(key);
        boolean data = !(o.properties.get(key) instanceof Accessor);
        if (test) {
          if (attr.configurable || freeze && data && attr.writable) return false;
        } else
          o.setAttributes(key, new Attributes(!freeze && attr.writable, attr.enumerable, false));
      }
      return test ? true : o;
    }

    void assign(Obj obj, Object key, Object value) {
      if (obj instanceof Reflection) {
        obj.write(key, value);
        return;
      }
      Object current = obj.get(key);
      if (current instanceof Accessor acc) {
        if (acc.write == null) throw new Error("TypeError", "Missing setter");
        invokeCallback(acc.write, obj, value);
        return;
      }
      if (!obj.writable(key) || !obj.extensible && !obj.properties.containsKey(key))
        throw new Error("TypeError", "Read-only property");
      obj.write(key, value);
    }

    private void moreObjects() {
      method(
          objectConstructor,
          "defineProperties",
          2,
          (self, a) -> defineMany(requireObject(arg(a, 0)), arg(a, 1)));
      for (String name : List.of("seal", "freeze", "isSealed", "isFrozen"))
        method(
            objectConstructor,
            name,
            1,
            (self, a) ->
                integrity(
                    arg(a, 0),
                    name.equals("freeze") || name.equals("isFrozen"),
                    name.startsWith("is")));
      method(
          objectConstructor,
          "setPrototypeOf",
          2,
          (self, a) -> {
            Object v = arg(a, 0), proto = arg(a, 1);
            if (v == null || v == UNDEFINED || proto != null && !(proto instanceof Obj))
              throw new Error("TypeError", "Invalid prototype");
            if (v instanceof Obj object && !Reflection.setProto(object, proto))
              throw new Error("TypeError", "Invalid prototype");
            return v;
          });
      method(
          objectPrototype,
          "toLocaleString",
          0,
          (s, a) -> {
            Object value = box(s).get("toString");
            if (value instanceof Accessor acc)
              value = acc.read() == null ? UNDEFINED : invokeCallback(acc.read(), s);
            return invokeCallback(value, s);
          });
      method(
          objectPrototype,
          "isPrototypeOf",
          1,
          (self, a) -> {
            if (!(arg(a, 0) instanceof Obj obj)) return false;
            Obj proto = box(self);
            for (Obj p = Reflection.proto(obj); p != null; p = Reflection.proto(p)) {
              tick();
              if (p == proto) return true;
            }
            return false;
          });
      method(
          objectConstructor,
          "assign",
          2,
          (self, a) -> {
            Obj target = box(arg(a, 0));
            for (int i = 1; i < a.length; i++)
              if (a[i] != null && a[i] != UNDEFINED) {
                Obj src = box(a[i]);
                for (Object key : keys(src))
                  if (src.enumerable(key)) assign(target, key, read(src, key));
              }
            return target;
          });
      method(
          objectConstructor,
          "getOwnPropertySymbols",
          1,
          (self, a) ->
              elements(keys(box(arg(a, 0))).stream().filter(Symbol.class::isInstance).toArray()));
      method(
          objectConstructor,
          "getOwnPropertyDescriptors",
          1,
          (self, a) -> {
            Obj src = box(arg(a, 0)), out = new Obj(this, objectPrototype);
            for (Object key : keys(src)) {
              Object desc = Reflection.desc(src, key);
              if (desc != UNDEFINED) out.properties.put(key, desc);
            }
            return out;
          });
      for (String name : List.of("entries", "values"))
        method(
            objectConstructor,
            name,
            1,
            (self, a) -> {
              Obj src = box(arg(a, 0));
              List<Object> values = new ArrayList<>();
              for (String key : src.ownNames())
                if (src.enumerable(key)) {
                  Object v = read(src, key);
                  values.add(name.equals("entries") ? elements(new Object[] {key, v}) : v);
                }
              return elements(values.toArray());
            });
      method(objectConstructor, "groupBy", 2, (s, args) -> Keyed.group(this, null, args));
      method(
          objectConstructor,
          "fromEntries",
          1,
          (self, a) -> {
            Obj target = new Obj(this, objectPrototype);
            Cursor iter = new Cursor(arg(a, 0), false);
            try {
              while (!iter.done) {
                Object item = iter.step(false);
                if (!iter.done) {
                  Obj pair = requireObject(item);
                  Object key = read(pair, "0"), value = read(pair, "1");
                  target.properties.put(propertyKey(key), value);
                }
              }
            } catch (Error e) {
              iter.closeAbrupt(e);
              throw e;
            }
            return target;
          });
    }

    final class Box extends Obj {
      final Object value;

      Box(Obj proto, Object value) {
        super(Realm.this, proto);
        this.value = value;
        if (value instanceof String text) {
          properties.put("length", (double) text.length());
          setAttributes("length", Attributes.FIXED);
          for (int i = 0; i < text.length(); i++) {
            tick();
            String key = Integer.toString(i);
            properties.put(key, String.valueOf(text.charAt(i)));
            setAttributes(key, new Attributes(false, true, false));
          }
        }
      }
    }

    final Obj numberPrototype = new Obj(this, objectPrototype),
        booleanPrototype = new Obj(this, objectPrototype),
        symbolPrototype = new Obj(this, objectPrototype);

    Obj box(Object v) {
      if (v instanceof Obj o) return o;
      if (v == null || v == UNDEFINED) throw new Error("TypeError", "Nullish value");
      if (v instanceof String) strings();
      else if (v instanceof Symbol) symbols();
      else numbers();
      return new Box(
          v instanceof String
              ? stringPrototype
              : v instanceof Boolean
                  ? booleanPrototype
                  : v instanceof BigInteger
                      ? bigIntPrototype
                      : v instanceof Symbol ? symbolPrototype : numberPrototype,
          v);
    }

    private void wrapper(Builtin ctor, Obj proto, Object empty) {
      ctor.properties.put("prototype", proto);
      proto.properties.put("constructor", ctor);
      proto.setAttributes("constructor", Attributes.METHOD);
      ctor.construct = (self, args) -> box(ctor.body.apply(self, args));
      for (String name : List.of("valueOf", "toString"))
        method(
            proto,
            name,
            name.equals("toString") && empty instanceof Double ? 1 : 0,
            (self, a) -> {
              Object value =
                  self == proto && !(empty instanceof Symbol)
                      ? empty
                      : self instanceof Box b ? b.value : self;
              if (!empty.getClass().isInstance(value))
                throw new Error("TypeError", "Incompatible receiver");
              if (name.equals("valueOf")) return value;
              if (value instanceof Double n && arg(a, 0) != UNDEFINED) {
                int radix = integer(a[0]);
                if (radix < 2 || radix > 36) throw new Error("RangeError", "Invalid radix");
                if (radix != 10 && n == n.longValue()) return Long.toString(n.longValue(), radix);
              }
              return display(value);
            });
    }

    private Map<Template, Obj> templateSites;

    void opTEMPLATE(Frame f) {
      var i = next(f);
      Template t = (Template) i.data();
      if (templateSites == null) templateSites = new IdentityHashMap<>();
      Obj array = templateSites.get(t);
      if (array == null) {
        array = elements(t.cooked().toArray());
        Obj raw = elements(t.raw().toArray());
        integrity(raw, true, false);
        array.properties.put("raw", raw);
        array.setAttributes("raw", Attributes.FIXED);
        integrity(array, true, false);
        templateSites.put(t, array);
      }
      f.regs[i.dest()] = array;
    }

    private Builtin intrinsicFunction, defaultHasInstance;
    // Optional Test262 instrumentation. Absent in normal realms.
    String legacyHarnessForTests;
    BooleanSupplier indirectEvalForTests;
    BooleanSupplier legacyShadowForTests;
    BooleanSupplier legacyDynamicForTests;

    private Builtin dynamicConstructor(boolean generator, boolean async) {
      Builtin functionConstructor =
          new Builtin(
              this,
              (async ? "Async" : "") + (generator ? "GeneratorFunction" : "Function"),
              1,
              (s, a) -> {
                StringJoiner params = new StringJoiner(",");
                for (int i = 0; i < a.length - 1; i++) params.add(string(a[i]));
                String body = a.length == 0 ? "" : string(a[a.length - 1]);
                Code code =
                    Compiler.dynamicFunction(
                        params.toString(),
                        body,
                        generator,
                        async,
                        legacyDynamicForTests != null && legacyDynamicForTests.getAsBoolean());
                Closure fn = new Closure(this, code, globals);
                fn.properties.put("name", "anonymous");
                if (!generator && !async) fn.get("prototype");
                return fn;
              });
      if (generator || async) functionConstructor.prototype = intrinsicFunction;
      functionConstructor.construct = functionConstructor.body;
      return functionConstructor;
    }

    private String objectString(Object self) {
      if (self == null) return "[object Null]";
      if (self == UNDEFINED) return "[object Undefined]";
      Obj target = box(self);
      Object v =
          self == stringPrototype
              ? ""
              : self == numberPrototype
                  ? 0d
                  : self == booleanPrototype ? false : self instanceof Box b ? b.value : self;
      String name =
          Reflection.isArray(target)
              ? "Array"
              : switch (v) {
                case Arguments a -> "Arguments";
                case ErrorValue e -> "Error";
                case Regex re -> "RegExp";
                case DateValue date -> "Date";
                case String text -> "String";
                case Double n -> "Number";
                case Boolean b -> "Boolean";
                default -> typeOf(v).equals("function") ? "Function" : "Object";
              };
      Object tag = read(target, tagKey);
      if (tag instanceof String text) name = text;
      return "[object " + name + "]";
    }

    private void objects() {
      objectConstructor =
          new Builtin(
              this,
              "Object",
              1,
              (self, args) ->
                  arg(args, 0) == null || arg(args, 0) == UNDEFINED
                      ? new Obj(this, objectPrototype)
                      : box(args[0]));
      bind("Object", objectConstructor);
      moreObjects();
      method(
          objectConstructor,
          "preventExtensions",
          1,
          (self, args) -> {
            Object input = arg(args, 0);
            if (input instanceof Obj obj && !Reflection.extensions(obj, true))
              throw new Error("TypeError", "Unable to prevent extensions");
            return input;
          });
      method(
          objectConstructor,
          "isExtensible",
          1,
          (self, args) -> arg(args, 0) instanceof Obj obj && Reflection.extensions(obj, false));
      objectConstructor.properties.put("prototype", objectPrototype);
      objectPrototype.properties.put("constructor", objectConstructor);
      objectPrototype.setAttributes("constructor", Attributes.METHOD);
      method(
          objectPrototype,
          "hasOwnProperty",
          1,
          (self, args) -> {
            Object key = propertyKey(arg(args, 0));
            return box(self).owns(key);
          });
      method(
          objectPrototype,
          "propertyIsEnumerable",
          1,
          (self, args) -> {
            Object key = propertyKey(arg(args, 0));
            return box(self).enumerable(key);
          });
      objectPrototype.properties.put(
          "__proto__",
          new Accessor(
              new Builtin(this, "get __proto__", 0, (s, a) -> Reflection.proto(box(s))),
              new Builtin(
                  this,
                  "set __proto__",
                  1,
                  (s, a) -> {
                    if (s == null || s == UNDEFINED)
                      throw new Error("TypeError", "Missing receiver");
                    Object proto = arg(a, 0);
                    if (s instanceof Obj object
                        && (proto == null || proto instanceof Obj)
                        && !Reflection.setProto(object, proto))
                      throw new Error("TypeError", "Invalid prototype");
                    return UNDEFINED;
                  })));
      objectPrototype.setAttributes("__proto__", Attributes.INFO);
      for (boolean getter : List.of(true, false)) {
        method(
            objectPrototype,
            getter ? "__defineGetter__" : "__defineSetter__",
            2,
            (s, args) -> {
              Obj object = box(s);
              Object fn = arg(args, 1);
              if (!typeOf(fn).equals("function")) throw new Error("TypeError", "Invalid accessor");
              Object key = propertyKey(arg(args, 0));
              Obj desc = new Obj(this, null);
              desc.properties.put(getter ? "get" : "set", fn);
              desc.properties.put("enumerable", true);
              desc.properties.put("configurable", true);
              define(object, key, desc);
              return UNDEFINED;
            });
        method(
            objectPrototype,
            getter ? "__lookupGetter__" : "__lookupSetter__",
            1,
            (self, args) -> {
              Obj object = box(self);
              Object key = propertyKey(arg(args, 0));
              for (Obj proto = object; proto != null; proto = Reflection.proto(proto)) {
                Object descriptor = Reflection.desc(proto, key);
                if (descriptor instanceof Obj desc) return desc.get(getter ? "get" : "set");
              }
              return UNDEFINED;
            });
      }
      method(objectPrototype, "valueOf", 0, (self, args) -> box(self));
      method(
          objectPrototype,
          "toString",
          0,
          (self, args) -> {
            return objectString(self);
          });
      method(objectConstructor, "hasOwn", 2, (s, a) -> box(arg(a, 0)).owns(propertyKey(arg(a, 1))));
      method(objectConstructor, "is", 2, (s, a) -> Objects.equals(arg(a, 0), arg(a, 1)));
      method(objectConstructor, "getPrototypeOf", 1, (s, a) -> Reflection.proto(box(arg(a, 0))));
      method(
          objectConstructor,
          "getOwnPropertyNames",
          1,
          (s, a) -> elements(box(arg(a, 0)).ownNames().toArray()));
      method(
          objectConstructor,
          "keys",
          1,
          (s, a) -> {
            Obj obj = box(arg(a, 0));
            return elements(obj.ownNames().stream().filter(obj::enumerable).toArray());
          });
      method(
          objectConstructor,
          "getOwnPropertyDescriptor",
          2,
          (s, a) -> {
            Obj obj = box(arg(a, 0));
            Object key = propertyKey(arg(a, 1));
            if (obj instanceof BinaryData.Typed t && t.indexed(key)) {
              return t.validIndex(key) ? t.describe(key) : UNDEFINED;
            }
            return Reflection.desc(obj, key);
          });
      method(
          objectConstructor,
          "defineProperty",
          3,
          (s, a) -> {
            Obj obj = requireObject(arg(a, 0));
            define(obj, propertyKey(arg(a, 1)), requireObject(arg(a, 2)));
            return obj;
          });
      method(
          objectConstructor,
          "create",
          2,
          (s, a) -> {
            Object proto = arg(a, 0);
            Obj obj = new Obj(this, proto == null ? null : requireObject(proto));
            if (arg(a, 1) != UNDEFINED) defineMany(obj, a[1]);
            return obj;
          });
      Builtin functionConstructor = intrinsicFunction = dynamicConstructor(false, false);
      Builtin reject =
          new Builtin(
              this,
              "",
              0,
              (self, args) -> {
                throw new Error("TypeError", "Restricted function property");
              });
      reject.extensible = false;
      reject.setAttributes("name", Attributes.FIXED);
      reject.setAttributes("length", Attributes.FIXED);
      restrictedCallee = new Accessor(reject, reject);
      defaultHasInstance =
          new Builtin(
              this,
              "[Symbol.hasInstance]",
              1,
              (self, args) ->
                  typeOf(self).equals("function") && ordinaryHasInstance(self, arg(args, 0)));
      functionPrototype.properties.put(hasInstanceKey, defaultHasInstance);
      functionPrototype.setAttributes(hasInstanceKey, Attributes.FIXED);
      for (String key : List.of("arguments", "caller")) {
        functionPrototype.properties.put(key, restrictedCallee);
        functionPrototype.setAttributes(key, Attributes.INFO);
      }
      method(
          functionPrototype,
          "toString",
          0,
          (s, a) -> {
            if (!typeOf(s).equals("function") && s != functionPrototype)
              throw new Error("TypeError", "Not callable");
            if (s instanceof Closure fn && fn.code.span() != null) return fn.code.span().text();
            String name =
                s instanceof Builtin b && !(b instanceof Bound)
                    ? b.initialName
                    : s instanceof ErrorConstructor e ? e.kind : "";
            if (!name.matches(
                "(?:get |set )?(?:[a-zA-Z_$][a-zA-Z_$0-9]*|\\[Symbol\\.[A-Za-z]+\\])")) name = "";
            return "function " + name + "() { [native code] }";
          });
      bind("Function", functionConstructor);
      functionConstructor.properties.put("prototype", functionPrototype);
      functionPrototype.properties.put("constructor", functionConstructor);
      functionPrototype.setAttributes("constructor", Attributes.METHOD);
      method(
          functionPrototype,
          "apply",
          2,
          (fn, a) -> {
            if (!typeOf(fn).equals("function")) throw new Error("TypeError", "Expected callable");
            Object input = arg(a, 1);
            if (input == null || input == UNDEFINED) return invokeCallback(fn, arg(a, 0));
            Obj list = requireObject(input);
            long length = lengthOf(list);
            if (length > 65536) throw new Error("RangeError", "Too many arguments");
            Object[] args = new Object[(int) length];
            for (int k = 0; k < length; k++) {
              tick();
              args[k] = read(list, Integer.toString(k));
            }
            return invokeCallback(fn, arg(a, 0), args);
          });
      method(
          functionPrototype,
          "call",
          1,
          (fn, args) ->
              invokeCallback(
                  fn,
                  arg(args, 0),
                  args.length < 2 ? new Object[0] : Arrays.copyOfRange(args, 1, args.length)));
      method(
          functionPrototype,
          "bind",
          1,
          (fn, args) -> {
            if (!typeOf(fn).equals("function")) throw new Error("TypeError", "Expected callable");
            Object receiver = arg(args, 0);
            int count = Math.max(0, args.length - 1);
            java.util.function.Function<Object[], Object[]> combine =
                rest -> {
                  Object[] values = new Object[count + rest.length];
                  if (count != 0) System.arraycopy(args, 1, values, 0, count);
                  System.arraycopy(rest, 0, values, count, rest.length);
                  return values;
                };
            Bound bound =
                new Bound(
                    this,
                    fn,
                    combine,
                    (ignored, rest) -> invokeCallback(fn, receiver, combine.apply(rest)));

            double length = 0;
            String name = "";
            if (fn instanceof Obj obj) {
              bound.prototype = Reflection.proto(obj);
              if (obj.owns("length") && read(obj, "length") instanceof Double n && !n.isNaN())
                length = Math.max(0d, Math.floor(n) - count);
              if (read(obj, "name") instanceof String text) name = text;
            }
            bound.properties.put("name", "bound " + name);
            bound.properties.put("length", length);
            if (fn instanceof Obj target && constructor(target))
              bound.construct =
                  (ignored, rest) -> constructReflect(target, combine.apply(rest), target);
            return bound;
          });
    }

    private Object stringMethod(Object key, Object receiver) {
      strings();
      return stringPrototype.lookup(key, receiver);
    }

    private void strings() {
      if (stringsReady) return;
      stringsReady = true;
      var ctor =
          new Builtin(
              this,
              "String",
              1,
              (self, args) ->
                  args.length == 0
                      ? ""
                      : args[0] instanceof Symbol ? display(args[0]) : string(args[0]));
      install("String", ctor);
      StringMethods.install(this, ctor);
      Regex.strings(this, stringPrototype);
      ctor.construct = (self, a) -> box(a.length == 0 ? "" : string(a[0]));
      ctor.properties.put("prototype", stringPrototype);
      stringPrototype.properties.put("constructor", ctor);
      stringPrototype.setAttributes("constructor", Attributes.METHOD);
      stringPrototype.properties.put("length", 0d);
      method(ctor, "fromCharCode", 1, (self, args) -> characters(args, false));
      method(ctor, "fromCodePoint", 1, (self, args) -> characters(args, true));
      for (String name :
          List.of(
              "charAt",
              "charCodeAt",
              "codePointAt",
              "at",
              "slice",
              "substring",
              "includes",
              "startsWith",
              "endsWith",
              "indexOf",
              "toUpperCase",
              "toLowerCase",
              "padStart",
              "padEnd",
              "valueOf",
              "toString")) {
        int arity =
            switch (name) {
              case "slice", "substring" -> 2;
              case "valueOf", "toString", "toUpperCase", "toLowerCase" -> 0;
              default -> 1;
            };
        method(
            stringPrototype,
            name,
            arity,
            (self, args) -> {
              if (self == null || self == UNDEFINED)
                throw new Error("TypeError", "Missing string receiver");
              if (name.equals("valueOf") || name.equals("toString")) {
                if (!(self instanceof String)
                    && !(self instanceof Box b && b.value instanceof String)
                    && self != stringPrototype) throw new Error("TypeError", "Expected string");
              }
              String s =
                  self == stringPrototype
                      ? ""
                      : self instanceof Box b && b.value instanceof String text
                          ? text
                          : string(self);
              int size = s.length();
              Object first = arg(args, 0), second = arg(args, 1);
              if ((name.equals("startsWith") || name.equals("endsWith") || name.equals("includes"))
                  && Regex.isRegExp(this, first))
                throw new Error("TypeError", "Invalid search string");
              return switch (name) {
                case "charAt", "charCodeAt", "codePointAt", "at" -> {
                  int i = integer(first);
                  if (name.equals("at") && i < 0) i += size;
                  if (i < 0 || i >= size)
                    yield switch (name) {
                      case "charAt" -> "";
                      case "charCodeAt" -> Double.NaN;
                      default -> UNDEFINED;
                    };
                  yield switch (name) {
                    case "codePointAt" -> (double) s.codePointAt(i);
                    case "charCodeAt" -> (double) s.charAt(i);
                    default -> String.valueOf(s.charAt(i));
                  };
                }
                case "slice" -> {
                  int start = relative(first, size),
                      end = second == UNDEFINED ? size : relative(second, size);
                  yield s.substring(start, Math.max(start, end));
                }
                case "substring" -> {
                  int start = Math.clamp(integer(first), 0, size),
                      end = second == UNDEFINED ? size : Math.clamp(integer(second), 0, size);
                  yield s.substring(Math.min(start, end), Math.max(start, end));
                }
                case "indexOf" ->
                    (double) s.indexOf(string(first), Math.clamp(integer(second), 0, size));
                case "includes" ->
                    s.indexOf(string(first), Math.clamp(integer(second), 0, size)) >= 0;
                case "startsWith" ->
                    s.startsWith(string(first), Math.clamp(integer(second), 0, size));
                case "endsWith" -> {
                  String needle = string(first);
                  int end = second == UNDEFINED ? size : Math.clamp(integer(second), 0, size);
                  yield s.startsWith(needle, end - needle.length());
                }
                case "toUpperCase" -> StringMethods.upper(s, Locale.ROOT);
                case "toLowerCase" -> StringMethods.lower(s, Locale.ROOT);
                case "padStart" -> Padding.START.apply(s, args);
                case "padEnd" -> Padding.END.apply(s, args);
                default -> {
                  yield s;
                }
              };
            });
      }
    }

    final Obj arrayPrototype = new Obj(this, objectPrototype);
    private Builtin arrayConstructor;

    Obj array(long size) {
      if (size < 0 || size > 4294967295L) throw new Error("RangeError", "Invalid array length");
      if (arrayConstructor == null) arrays();
      Obj result = new Obj(this, arrayPrototype);
      result.array = true;
      result.properties.put("length", (double) size);
      return result;
    }

    Obj elements(Object[] args) {
      Obj result = array(args.length);
      for (int i = 0; i < args.length; i++) result.properties.put(Integer.toString(i), args[i]);
      return result;
    }

    static final Symbol speciesKey = new Symbol("Symbol.species");

    private Obj speciesArray(Obj source, long length) {
      if (Reflection.isArray(source)) {
        Object ctor = read(source, "constructor");
        if (ctor instanceof Builtin b && b.owner != this && b == b.owner.arrayConstructor)
          ctor = UNDEFINED;
        if (ctor instanceof Obj object) {
          ctor = read(object, speciesKey);
          if (ctor == null) ctor = UNDEFINED;
        }
        if (ctor != UNDEFINED && ctor != arrayConstructor) {
          Obj c = requireObject(ctor);
          if (!constructor(c)) throw new Error("TypeError", "Expected constructor");
          return requireObject(constructReflect(c, new Object[] {(double) length}, c));
        }
      }
      if (length > 4294967295L) throw new Error("RangeError", "Invalid array length");
      return array(length);
    }

    void createIndex(Obj out, long index, Object value) {
      String key = Long.toString(index);
      if (out instanceof Reflection proxy) {
        Obj descriptor = new Obj(this, objectPrototype);
        describeNumber(descriptor, value);
        if (!proxy.defineKey(this, key, descriptor))
          throw new Error("TypeError", "Cannot create array element");
        return;
      }
      if (out.properties.containsKey(key) ? !out.attributes(key).configurable : !out.extensible)
        throw new Error("TypeError", "Cannot create array element");
      out.write(key, value);
      if (out.flags != null) out.flags.remove(key);
    }

    long lengthOf(Obj o) {
      return Math.clamp((long) number(read(o, "length")), 0L, 9007199254740991L);
    }

    private void removeIndex(Obj source, long index) {
      String key = Long.toString(index);
      if (source instanceof BinaryData.Typed typed && typed.validIndex(key)
          || !source.attributes(key).configurable)
        throw new Error("TypeError", "Nonconfigurable index");
      source.remove(key);
    }

    private void copyIndex(Obj source, long from, Obj target, long to, boolean holes) {
      tick();
      String key = Long.toString(from);
      if (!holes) createIndex(target, to, read(source, key));
      else if (!source.has(key)) removeIndex(target, to);
      else assign(target, Long.toString(to), read(source, key));
    }

    private Obj stringIteratorPrototype, regexpIteratorPrototype;

    private static final class TextIterator extends Obj {
      final boolean matches;
      final java.util.function.Supplier<Obj> advance;

      TextIterator(Realm r, Obj proto, boolean matches, java.util.function.Supplier<Obj> advance) {
        super(r, proto);
        this.matches = matches;
        this.advance = advance;
      }
    }

    Obj textIterator(boolean matches, java.util.function.Supplier<Obj> advance) {
      Obj proto = matches ? regexpIteratorPrototype : stringIteratorPrototype;
      if (proto == null) {
        proto = new Obj(this, iterators());
        proto.properties.put(tagKey, matches ? "RegExp String Iterator" : "String Iterator");
        proto.setAttributes(tagKey, Attributes.INFO);
        method(
            proto,
            "next",
            0,
            (self, a) -> {
              if (!(self instanceof TextIterator it) || it.matches != matches)
                throw new Error("TypeError", "Invalid iterator receiver");
              return it.advance.get();
            });
        if (matches) regexpIteratorPrototype = proto;
        else stringIteratorPrototype = proto;
      }
      return new TextIterator(this, proto, matches, advance);
    }

    private Obj arrayIteratorPrototype;
    private Object arrayIteratorNext;

    boolean intrinsicArrayIteration(Obj source, Object method) {
      return source.array
          && method == arrayValues
          && (arrayIteratorPrototype == null
              || arrayIteratorPrototype.properties.get("next") == arrayIteratorNext);
    }

    private final class ArrayIterator extends Obj {
      final Obj source;
      final String kind;
      long index;

      ArrayIterator(Obj source, String kind) {
        super(Realm.this, arrayIteratorPrototype);
        this.source = source;
        this.kind = kind;
      }

      Obj advance() {
        if (index >= 0 && source instanceof BinaryData.Typed typed) typed.check();
        long i = index;
        if (i < 0 || i >= (source instanceof BinaryData.Typed t ? t.count() : lengthOf(source))) {
          index = -1;
          return iteration(UNDEFINED, true);
        }
        index = i + 1;
        if (kind.equals("keys")) return iteration((double) i, false);
        Object value = read(source, Long.toString(i));
        return iteration(
            kind.equals("entries") ? elements(new Object[] {(double) i, value}) : value, false);
      }
    }

    Obj arrayIterator(Object self, String kind) {
      if (arrayIteratorPrototype == null) {
        arrayIteratorPrototype = new Obj(this, iterators());
        arrayIteratorPrototype.properties.put(tagKey, "Array Iterator");
        arrayIteratorPrototype.setAttributes(tagKey, Attributes.INFO);
        method(
            arrayIteratorPrototype,
            "next",
            0,
            (receiver, args) -> {
              if (!(receiver instanceof ArrayIterator it))
                throw new Error("TypeError", "Expected array iterator");
              return it.advance();
            });
        arrayIteratorNext = arrayIteratorPrototype.properties.get("next");
      }
      return new ArrayIterator(box(self), kind);
    }

    Object arrayFrom(Object self, Object[] args) {
      Object input = arg(args, 0), map = arg(args, 1);
      if (map != UNDEFINED && !typeOf(map).equals("function"))
        throw new Error("TypeError", "Invalid mapping callback");
      Obj ctor = self instanceof Obj c && constructor(c) && c != arrayConstructor ? c : null;
      Obj src = box(input);
      Object method = read(src, iteratorKey, input);
      boolean iterable = method != UNDEFINED && method != null;
      if (iterable && !typeOf(method).equals("function") && !htmlDda(method))
        throw new Error("TypeError", "Invalid iterator method");
      long length = iterable ? 0 : lengthOf(src);
      if (ctor == null && length > 4294967295L) throw new Error("RangeError", "Array length");
      Obj out =
          ctor == null
              ? array(length)
              : requireObject(
                  constructReflect(
                      ctor, iterable ? new Object[0] : new Object[] {(double) length}, ctor));
      Cursor cursor = iterable ? new Cursor(requireObject(invokeCallback(method, input))) : null;
      long i = 0;
      try {
        while (iterable || i < length) {
          tick();
          String key = Long.toString(i);
          Object v = iterable ? cursor.step(false) : read(src, key);
          if (iterable && cursor.done) break;
          if (map != UNDEFINED) v = invokeCallback(map, arg(args, 2), v, (double) i);
          createIndex(out, i, v);
          i++;
        }
      } catch (Error e) {
        if (iterable && !cursor.stepping && !e.kind.equals("Cancelled")) {
          try {
            cursor.close();
          } catch (Error close) {
            if (close.kind.equals("Cancelled")) throw close;
          }
        }
        throw e;
      }
      assign(out, "length", (double) i);
      return out;
    }

    Object arrayExtra(Obj source, String name, Object[] args, long length) {
      Object first = arg(args, 0), second = arg(args, 1);
      switch (name) {
        case "concat" -> {
          Obj out = speciesArray(source, 0);
          long n = 0;
          for (int a = -1; a < args.length; a++) {
            Object v = a < 0 ? source : args[a];
            Object spread = v instanceof Obj part ? read(part, spreadKey) : UNDEFINED;
            if (v instanceof Obj part
                && (spread == UNDEFINED ? Reflection.isArray(part) : truth(spread))) {
              long count = lengthOf(part);
              if (n + count > 9007199254740991L) throw new Error("TypeError", "Too many items");
              for (long k = 0; k < count; k++, n++) {
                tick();
                String key = Long.toString(k);
                if (part.has(key)) createIndex(out, n, read(part, key));
              }
            } else createIndex(out, n++, v);
          }
          assign(out, "length", (double) n);
          return out;
        }
        case "fill" -> {
          long start = relative(second, length),
              end = arg(args, 2) == UNDEFINED ? length : relative(args[2], length);
          for (long i = start; i < end; i++) {
            tick();
            assign(source, Long.toString(i), first);
          }
          return source;
        }
        case "copyWithin" -> {
          long target = relative(first, length),
              start = relative(second, length),
              end = arg(args, 2) == UNDEFINED ? length : relative(args[2], length);
          long count = Math.min(end - start, length - target);
          for (long k = 0; k < count; k++) {
            long offset = target > start ? count - 1 - k : k;
            copyIndex(source, start + offset, source, target + offset, true);
          }
          return source;
        }
        case "reverse" -> {
          for (long i = 0; i < length / 2; i++) {
            tick();
            long j = length - 1 - i;
            String a = Long.toString(i), b = Long.toString(j);
            boolean hasA = source.has(a);
            Object left = hasA ? read(source, a) : UNDEFINED;
            boolean hasB = source.has(b);
            Object right = hasB ? read(source, b) : UNDEFINED;
            if (hasB) assign(source, a, right);
            else if (hasA) removeIndex(source, i);
            if (hasA) assign(source, b, left);
            else if (hasB) removeIndex(source, j);
          }
          return source;
        }
        case "with", "toReversed" -> {
          if (length > 4294967295L) throw new Error("RangeError", "Array length");
          long change = (long) number(first);
          if (change < 0) change += length;
          boolean reverse = name.equals("toReversed");
          if (!reverse && (change < 0 || change >= length))
            throw new Error("RangeError", "Invalid index");
          Obj out = array(length);
          for (long i = 0; i < length; i++) {
            tick();
            out.write(
                Long.toString(i),
                !reverse && i == change
                    ? second
                    : read(source, Long.toString(reverse ? length - 1 - i : i)));
          }
          return out;
        }
        case "sort", "toSorted" -> {
          if (first != UNDEFINED
              && first != BinaryData.NUMERIC_SORT
              && !typeOf(first).equals("function"))
            throw new Error("TypeError", "Invalid comparator");
          boolean copy = name.equals("toSorted");
          if (!copy && length < 2) return source;
          Obj out = copy ? array(length) : source;
          List<Object> values = new ArrayList<>();
          for (long k = 0; k < length; k++) {
            tick();
            String key = Long.toString(k);
            if (copy || source.has(key)) values.add(read(source, key));
          }
          try {
            values.sort(
                (x, y) -> {
                  tick();
                  if (x == UNDEFINED) return y == UNDEFINED ? 0 : 1;
                  if (y == UNDEFINED) return -1;
                  if (first == BinaryData.NUMERIC_SORT)
                    return x instanceof BigInteger big
                        ? big.compareTo((BigInteger) y)
                        : Double.compare((Double) x, (Double) y);
                  if (first == UNDEFINED) return string(x).compareTo(string(y));
                  return (int) Math.signum(number(callback(first, x, y)));
                });
          } catch (IllegalArgumentException invalid) {
            throw new Error("TypeError", "Inconsistent comparator");
          }
          int i = 0;
          for (Object v : values) assign(out, Integer.toString(i++), v);
          while (i < length) removeIndex(out, i++);
          return out;
        }
        case "flat", "flatMap" -> {
          if (name.equals("flatMap") && !typeOf(first).equals("function"))
            throw new Error("TypeError", "Expected callback");
          Obj out = speciesArray(source, 0);
          flatten(
              source,
              length,
              out,
              name.equals("flatMap") ? 1 : first == UNDEFINED ? 1 : integer(first),
              name.equals("flatMap") ? first : UNDEFINED,
              second,
              0,
              0);
          return out;
        }
        default -> {
          boolean shift = name.equals("shift"),
              unshift = name.equals("unshift"),
              copy = name.equals("toSpliced");
          long start = shift || unshift ? 0 : relative(first, length);
          long removed =
              shift
                  ? Math.min(length, 1)
                  : unshift || args.length == 0
                      ? 0
                      : args.length == 1
                          ? length - start
                          : Math.clamp((long) number(second), 0, length - start);
          int offset = unshift ? 0 : shift ? args.length : Math.min(2, args.length);
          int added = args.length - offset;
          long newSize = length + added - removed;
          if (newSize > 9007199254740991L) throw new Error("TypeError", "Invalid length");
          if (copy && newSize > 4294967295L) throw new Error("RangeError", "Array length");
          Obj out =
              copy
                  ? array(newSize)
                  : shift || unshift ? array(removed) : speciesArray(source, removed);
          if (copy) {
            for (long i = 0; i < start; i++) copyIndex(source, i, out, i, false);
            for (long i = start + removed; i < length; i++)
              copyIndex(source, i, out, i - removed + added, false);
          } else {
            for (long i = 0; i < removed; i++) {
              tick();
              String key = Long.toString(start + i);
              if (shift || source.has(key)) createIndex(out, i, read(source, key));
            }
            assign(out, "length", (double) removed);
            if (added < removed) {
              for (long k = start + removed; k < length; k++)
                copyIndex(source, k, source, k - removed + added, true);
              for (long k = length; k > newSize; ) removeIndex(source, --k);
            } else if (added > removed)
              for (long k = length; k > start + removed; ) {
                k--;
                copyIndex(source, k, source, k - removed + added, true);
              }
          }
          for (int i = 0; i < added; i++)
            if (copy) createIndex(out, start + i, args[offset + i]);
            else assign(source, Long.toString(start + i), args[offset + i]);
          if (copy) return out;
          assign(source, "length", (double) newSize);
          if (shift) return out.get("0");
          if (unshift) return (double) newSize;
          return out;
        }
      }
    }

    private long flatten(
        Obj src,
        long length,
        Obj out,
        int depth,
        Object mapper,
        Object receiver,
        int nesting,
        long index) {
      if (nesting > 128) throw new Error("RangeError", "Flatten depth");
      for (long i = 0; i < length; i++) {
        tick();
        String key = Long.toString(i);
        if (!src.has(key)) continue;
        Object item = read(src, key);
        if (mapper != UNDEFINED) item = invokeCallback(mapper, receiver, item, (double) i, src);
        if (depth > 0 && item instanceof Obj o && Reflection.isArray(o))
          index = flatten(o, lengthOf(o), out, depth - 1, UNDEFINED, UNDEFINED, nesting + 1, index);
        else createIndex(out, index++, item);
      }
      return index;
    }

    private Builtin arrayValues;
    Builtin arrayToString;

    static int arrayArity(String name) {
      return switch (name) {
        case "flat", "values", "keys", "entries", "pop", "reverse", "toReversed", "shift" -> 0;
        case "slice", "copyWithin", "with", "splice", "toSpliced" -> 2;
        default -> 1;
      };
    }

    static final Symbol spreadKey = new Symbol("Symbol.isConcatSpreadable");

    void arrays() {
      if (arrayConstructor != null) return;
      arrayPrototype.array = true;
      arrayPrototype.properties.put("length", 0d);
      Obj unscopables = new Obj(this, null);
      for (String key :
          "at copyWithin entries fill find findIndex findLast findLastIndex flat flatMap includes keys toReversed toSorted toSpliced values"
              .split(" ")) unscopables.write(key, true);
      arrayPrototype.properties.put(unscopablesKey, unscopables);
      arrayPrototype.setAttributes(unscopablesKey, Attributes.INFO);
      arrayConstructor =
          new Builtin(
              this,
              "Array",
              1,
              (receiver, args) -> {
                if (args.length != 1 || !(args[0] instanceof Double)) return elements(args);
                Obj result = array(0);
                result.write("length", args[0]);
                return result;
              });
      install("Array", arrayConstructor);
      arrayConstructor.properties.put(
          speciesKey,
          new Accessor(new Builtin(this, "get [Symbol.species]", 0, (self, a) -> self), null));
      arrayConstructor.setAttributes(speciesKey, Attributes.INFO);
      arrayConstructor.properties.put("prototype", arrayPrototype);
      arrayPrototype.properties.put("constructor", arrayConstructor);
      arrayPrototype.setAttributes("constructor", Attributes.METHOD);
      method(arrayConstructor, "isArray", 1, (self, args) -> Reflection.isArray(arg(args, 0)));
      method(arrayConstructor, "of", 0, this::arrayOf);
      method(arrayConstructor, "from", 1, this::arrayFrom);
      method(
          arrayConstructor, "fromAsync", 1, (s, a) -> new FromAsync(this, a).start(s, arg(a, 0)));
      for (String kind : List.of("keys", "values", "entries"))
        method(arrayPrototype, kind, 0, (self, args) -> arrayIterator(self, kind));
      arrayValues = (Builtin) arrayPrototype.get("values");
      arrayPrototype.properties.put(iteratorKey, arrayValues);
      arrayPrototype.setAttributes(iteratorKey, Attributes.METHOD);
      method(
          arrayPrototype,
          "toString",
          0,
          (self, args) -> {
            Obj o = box(self);
            Object join = read(o, "join");
            return typeOf(join).equals("function") ? invokeCallback(join, o) : objectString(o);
          });
      method(
          arrayPrototype,
          "toLocaleString",
          0,
          (s, a) -> {
            Obj o = box(s);
            return localeJoin(o, lengthOf(o), a);
          });
      arrayToString = (Builtin) arrayPrototype.get("toString");
      for (String name :
          List.of(
              "concat",
              "fill",
              "copyWithin",
              "reverse",
              "toReversed",
              "with",
              "shift",
              "unshift",
              "splice",
              "toSpliced",
              "sort",
              "toSorted",
              "flat",
              "flatMap")) {
        int arity = arrayArity(name);
        method(
            arrayPrototype,
            name,
            arity,
            (self, args) -> {
              Obj o = box(self);
              if ((name.equals("sort") || name.equals("toSorted"))
                  && arg(args, 0) != UNDEFINED
                  && !typeOf(args[0]).equals("function"))
                throw new Error("TypeError", "Invalid comparator");
              return arrayExtra(o, name, args, name.equals("concat") ? 0 : lengthOf(o));
            });
      }

      for (String name :
          List.of(
              "map",
              "filter",
              "forEach",
              "every",
              "some",
              "find",
              "findIndex",
              "includes",
              "indexOf",
              "at",
              "push",
              "pop",
              "join",
              "slice",
              "findLast",
              "findLastIndex",
              "lastIndexOf",
              "reduceRight",
              "reduce")) {
        int arity = arrayArity(name);
        method(
            arrayPrototype,
            name,
            arity,
            (self, args) -> {
              Obj o = box(self);
              return arrayMethod(o, name, args);
            });
      }
    }

    Object localeJoin(Obj source, long length, Object[] args) {
      StringBuilder out = new StringBuilder();
      for (long i = 0; i < length; i++) {
        tick();
        if (i > 0) out.append(',');
        Object value = read(source, Long.toString(i));
        if (value == UNDEFINED || value == null) continue;
        Object fn = read(box(value), "toLocaleString", value);
        out.append(string(invokeCallback(fn, value, arg(args, 0), arg(args, 1))));
        if (out.length() > 16777216) throw new Error("RangeError", "String length limit");
      }
      return out.toString();
    }

    Object arrayMethod(Obj source, String name, Object[] args) {
      return arrayMethod(source, name, args, lengthOf(source), false);
    }

    Object arrayMethod(Obj source, String name, Object[] args, long length, boolean typed) {
      boolean backward =
          switch (name) {
            case "lastIndexOf", "reduceRight", "findLast", "findLastIndex" -> true;
            default -> false;
          };
      name =
          switch (name) {
            case "lastIndexOf" -> "indexOf";
            case "reduceRight" -> "reduce";
            case "findLast" -> "find";
            case "findLastIndex" -> "findIndex";
            default -> name;
          };
      Object first = arg(args, 0), second = arg(args, 1);
      if (name.equals("push")) {
        if (length + args.length > 9007199254740991L) throw new Error("TypeError", "Array length");
        for (Object value : args) assign(source, Long.toString(length++), value);
        assign(source, "length", (double) length);
        return (double) length;
      }
      if (name.equals("pop")) {
        if (!source.writable("length")) throw new Error("TypeError", "Read-only length");
        if (length == 0) {
          assign(source, "length", 0d);
          return UNDEFINED;
        }
        String key = Long.toString(--length);
        Object last = read(source, key);
        if (source instanceof Literal obj) obj.invalidate();
        removeIndex(source, length);
        assign(source, "length", (double) length);
        return last;
      }
      if (name.equals("at")) {
        long i = integer(first);
        if (i < 0) i += length;
        return i < 0 || i >= length ? UNDEFINED : read(source, Long.toString(i));
      }
      boolean slice = name.equals("slice"),
          search = name.equals("includes") || name.equals("indexOf");
      if (search && length == 0) {
        if (name.equals("includes")) return false;
        return -1d;
      }
      if (!slice && !search && !name.equals("join") && !typeOf(first).equals("function"))
        throw new Error("TypeError", "Expected callback");
      long from = slice ? relative(first, length) : 0;
      if (search) {
        long index = (long) number(second);
        if (backward) {
          long last =
              args.length <= 1
                  ? length - 1
                  : index < 0 ? length + index : Math.min(length - 1, index);
          if (last < 0) return -1d;
          from = length - 1 - last;
        } else from = index < 0 ? Math.max(0, length + index) : index;
      }

      long end = slice && second != UNDEFINED ? relative(second, length) : length;
      Obj output =
          switch (name) {
            case "slice" -> speciesArray(source, Math.max(0, end - from));
            case "map" -> speciesArray(source, length);
            case "filter" -> speciesArray(source, 0);
            default -> null;
          };
      StringBuilder joined = name.equals("join") ? new StringBuilder() : null;
      String separator = joined == null || first == UNDEFINED ? "," : string(first);
      Object acc = args.length > 1 ? second : EMPTY;
      boolean visitHoles =
          switch (name) {
            case "includes", "find", "findIndex", "join" -> true;
            default -> false;
          };
      int kept = 0;
      for (long cursor = from; cursor < end; cursor++) {
        long i = backward ? length - 1 - cursor : cursor;
        if (--remaining < 0 || Thread.currentThread().isInterrupted()) cancel();
        String key = Long.toString(i);
        if ((!visitHoles && !typed || name.equals("indexOf")) && !source.has(key)) continue;
        Object value = read(source, key);
        switch (name) {
          case "slice" -> createIndex(output, i - from, value);
          case "indexOf" -> {
            if (strictEqual(value, first)) return (double) i;
          }
          case "includes" -> {
            if (strictEqual(value, first)
                || Objects.equals(Double.NaN, value) && Objects.equals(Double.NaN, first))
              return true;
          }
          case "join" -> {
            if (i != 0) joined.append(separator);
            if (value != null && value != UNDEFINED) joined.append(string(value));
            if (joined.length() > 16_777_216) throw new Error("RangeError", "String length limit");
          }
          case "reduce" ->
              acc = acc == EMPTY ? value : callback(first, acc, value, (double) i, source);
          default -> {
            Object answer = invokeCallback(first, second, value, (double) i, source);
            switch (name) {
              case "map" -> createIndex(output, i, answer);
              case "filter" -> {
                if (truth(answer)) createIndex(output, kept++, value);
              }
              case "every" -> {
                if (!truth(answer)) return false;
              }
              case "some" -> {
                if (truth(answer)) return true;
              }
              case "find" -> {
                if (truth(answer)) return value;
              }
              case "findIndex" -> {
                if (truth(answer)) return (double) i;
              }
            }
          }
        }
      }
      return switch (name) {
        case "join" -> joined.toString();
        case "slice" -> {
          assign(output, "length", (double) Math.max(0, end - from));
          yield output;
        }
        case "map", "filter" -> output;
        case "includes", "some" -> false;
        case "every" -> true;
        case "indexOf", "findIndex" -> -1d;
        case "reduce" -> {
          if (acc == EMPTY) throw new Error("TypeError", "Empty reduction");
          yield acc;
        }
        default -> UNDEFINED;
      };
    }

    final Obj bigIntPrototype = new Obj(this, objectPrototype);

    private boolean numbersReady, stringsReady, symbolsReady;

    private void numbers() {
      if (numbersReady) return;
      numbersReady = true;
      Builtin big =
          new Builtin(
              this,
              "BigInt",
              1,
              (self, args) -> BigInts.from(numericPrimitive(arg(args, 0)), true));
      big.construct =
          (self, a) -> {
            throw new Error("TypeError", "BigInt cannot be constructed");
          };
      install("BigInt", big);
      big.properties.put("prototype", bigIntPrototype);
      bigIntPrototype.properties.put("constructor", big);
      bigIntPrototype.setAttributes("constructor", Attributes.METHOD);
      bigIntPrototype.properties.put(tagKey, "BigInt");
      bigIntPrototype.setAttributes(tagKey, Attributes.INFO);
      method(
          bigIntPrototype,
          "valueOf",
          0,
          (self, args) -> {
            Object value = self instanceof Box b ? b.value : self;
            if (!(value instanceof BigInteger)) throw new Error("TypeError", "Expected BigInt");
            return value;
          });
      method(
          bigIntPrototype,
          "toString",
          0,
          (self, args) -> {
            Object value = self instanceof Box b ? b.value : self;
            if (!(value instanceof BigInteger n)) throw new Error("TypeError", "Expected BigInt");
            int radix = arg(args, 0) == UNDEFINED ? 10 : integer(args[0]);
            if (radix < 2 || radix > 36) throw new Error("RangeError", "Invalid radix");
            return n.toString(radix);
          });
      for (String name : List.of("asIntN", "asUintN"))
        method(
            big,
            name,
            2,
            (self, args) -> {
              double width = number(arg(args, 0));
              if (width <= -1 || width > 9007199254740991d)
                throw new Error("RangeError", "Invalid width");
              return BigInts.truncate(
                  width,
                  BigInts.from(numericPrimitive(arg(args, 1)), false),
                  name.equals("asIntN"));
            });
      Builtin num =
          new Builtin(
              this, "Number", 1, (self, args) -> args.length == 0 ? 0d : explicitNumber(args[0]));
      install("Number", num);
      wrapper(num, numberPrototype, 0d);
      Globals.numbers(this, num);
      for (String format : List.of("toFixed", "toExponential", "toPrecision"))
        method(
            numberPrototype,
            format,
            1,
            (self, args) -> {
              Object value = self == numberPrototype ? 0d : self instanceof Box b ? b.value : self;
              if (!(value instanceof Double n))
                throw new Error("TypeError", "Invalid number receiver");
              if (format.equals("toPrecision")) return Globals.precision(n, arg(args, 0));
              return Globals.formatDecimal(n, arg(args, 0), format.equals("toExponential"));
            });
      for (Obj proto : List.of(numberPrototype, bigIntPrototype))
        method(
            proto,
            "toLocaleString",
            0,
            (s, a) -> {
              Object v = s == numberPrototype ? 0d : s instanceof Box b ? b.value : s;
              if (!(proto == numberPrototype ? v instanceof Double : v instanceof BigInteger))
                throw new Error("TypeError", "Invalid number receiver");
              return international().format(v, a);
            });
      num.properties.put("POSITIVE_INFINITY", Double.POSITIVE_INFINITY);
      num.properties.put("NEGATIVE_INFINITY", Double.NEGATIVE_INFINITY);
      num.properties.put("NaN", Double.NaN);
      num.properties.put("EPSILON", Math.ulp(1d));
      num.properties.put("MAX_VALUE", Double.MAX_VALUE);
      num.properties.put("MIN_VALUE", Double.MIN_VALUE);
      num.properties.put("MAX_SAFE_INTEGER", 9007199254740991d);
      num.properties.put("MIN_SAFE_INTEGER", -9007199254740991d);
      for (var entry : num.properties.entrySet())
        if (entry.getValue() instanceof Double && !entry.getKey().equals("length"))
          num.setAttributes(entry.getKey(), Attributes.FIXED);
      method(num, "isNaN", 1, (s, a) -> arg(a, 0) instanceof Double x && x.isNaN());
      method(num, "isFinite", 1, (s, a) -> arg(a, 0) instanceof Double x && Double.isFinite(x));
      method(
          num,
          "isInteger",
          1,
          (s, a) -> arg(a, 0) instanceof Double x && Double.isFinite(x) && x == Math.floor(x));
      method(
          num,
          "isSafeInteger",
          1,
          (s, a) ->
              arg(a, 0) instanceof Double x
                  && Math.abs(x) <= 9007199254740991d
                  && x == Math.floor(x));
      install(
          "isNaN",
          new Builtin(this, "isNaN", 1, (self, args) -> Double.isNaN(number(arg(args, 0)))));
      install(
          "isFinite",
          new Builtin(this, "isFinite", 1, (self, args) -> Double.isFinite(number(arg(args, 0)))));
      var bool = new Builtin(this, "Boolean", 1, (self, a) -> truth(arg(a, 0)));
      install("Boolean", bool);
      wrapper(bool, booleanPrototype, false);
      Obj math = new Obj(this, objectPrototype);
      install("Math", math);
      math.properties.put("E", Math.E);
      math.properties.put("PI", Math.PI);
      math.properties.put("LN2", Math.log(2));
      math.properties.put("LN10", Math.log(10));
      math.properties.put("LOG2E", 1 / Math.log(2));
      math.properties.put("LOG10E", Math.log10(Math.E));
      math.properties.put("SQRT1_2", Math.sqrt(.5));
      math.properties.put("SQRT2", Math.sqrt(2));
      for (Object key : math.properties.keySet()) math.setAttributes(key, Attributes.FIXED);
      math.properties.put(tagKey, "Math");
      math.setAttributes(tagKey, Attributes.INFO);
      method(math, "random", 0, (self, args) -> Math.random());
      for (String name :
          List.of(
              "abs",
              "acos",
              "asin",
              "atan",
              "cbrt",
              "ceil",
              "clz32",
              "cos",
              "cosh",
              "exp",
              "expm1",
              "floor",
              "fround",
              "f16round",
              "log",
              "log10",
              "log1p",
              "log2",
              "round",
              "sign",
              "sin",
              "asinh",
              "acosh",
              "atanh",
              "sinh",
              "sqrt",
              "tan",
              "tanh",
              "trunc")) {
        method(
            math,
            name,
            1,
            (s, args) -> {
              double x = number(arg(args, 0));
              return switch (name) {
                case "abs" -> Math.abs(x);
                case "acos" -> Math.acos(x);
                case "asin" -> Math.asin(x);
                case "atan" -> Math.atan(x);
                case "cbrt" -> Math.cbrt(x);
                case "ceil" -> Math.ceil(x);
                case "clz32" -> (double) Integer.numberOfLeadingZeros(int32(x));
                case "cos" -> Math.cos(x);
                case "cosh" -> Math.cosh(x);
                case "exp" -> x == 1 ? Math.E : x == -1 ? 1 / Math.E : Math.exp(x);
                case "expm1" -> Math.expm1(x);
                case "floor" -> Math.floor(x);
                case "fround" -> (double) (float) x;
                case "f16round" -> half(x);
                case "log" -> Math.log(x);
                case "log10" -> Math.log10(x);
                case "log1p" -> Math.log1p(x);
                case "log2" -> Math.log(x) / Math.log(2);
                case "round" -> {
                  if (!Double.isFinite(x) || x == 0) yield x;
                  if (x >= -.5 && x < 0) yield -0d;
                  double floor = Math.floor(x);
                  yield x - floor < .5 ? floor : floor + 1;
                }
                case "sign" -> Math.signum(x);
                case "sin" -> Math.sin(x);
                case "sinh" -> Math.sinh(x);
                case "acosh" ->
                    x < 1
                        ? Double.NaN
                        : x > 1e150
                            ? Math.log(x) + Math.log(2)
                            : Math.log1p(x - 1 + Math.sqrt((x - 1) * (x + 1)));
                case "asinh" -> {
                  double t = Math.abs(x);
                  yield Math.copySign(
                      t > 1e150
                          ? Math.log(t) + Math.log(2)
                          : Math.log1p(t + t * t / (1 + Math.hypot(t, 1))),
                      x);
                }
                case "atanh" ->
                    Math.copySign(0.5 * Math.log1p(2 * Math.abs(x) / (1 - Math.abs(x))), x);
                case "sqrt" -> Math.sqrt(x);
                case "tan" -> Math.tan(x);
                case "tanh" -> Math.tanh(x);
                case "trunc" -> x < 0 ? Math.ceil(x) : Math.floor(x);
                default -> throw new AssertionError(name);
              };
            });
      }
      method(math, "pow", 2, (s, a) -> Math.pow(number(arg(a, 0)), number(arg(a, 1))));
      method(math, "atan2", 2, (s, a) -> Math.atan2(number(arg(a, 0)), number(arg(a, 1))));
      method(
          math,
          "imul",
          2,
          (s, a) -> (double) (int32(number(arg(a, 0))) * int32(number(arg(a, 1)))));
      method(
          math,
          "sumPrecise",
          1,
          (s, args) -> {
            Cursor it = new Cursor(arg(args, 0), false);
            // Exact binary64 values accumulated without intermediate rounding or overflow.
            java.math.BigDecimal total = null;
            double partial = 0;
            double special = 0;
            boolean negativeZero = true;
            while (true) {
              Object value = it.step(false);
              if (it.done) break;
              if (!(value instanceof Double d)) {
                Error error = new Error("TypeError", "Expected a Number");
                it.closeAbrupt(error);
                throw error;
              }
              if (Double.doubleToLongBits(d) != Long.MIN_VALUE) negativeZero = false;
              if (!Double.isFinite(d)) special += d;
              else if (special == 0 && d != 0) {
                if (total == null) {
                  // TwoSum gives the roundoff left by a finite addition.
                  double sum = partial + d, delta = sum - partial;
                  if (Double.isFinite(sum) && (partial - (sum - delta)) + (d - delta) == 0) {
                    partial = sum;
                    continue;
                  }
                  total = new java.math.BigDecimal(partial);
                }
                total = total.add(new java.math.BigDecimal(d));
              }
            }
            return special != 0
                ? special
                : negativeZero ? -0d : total == null ? partial : total.doubleValue();
          });
      for (String name : List.of("max", "min", "hypot")) {
        method(
            math,
            name,
            2,
            (s, args) -> {
              double result =
                  name.equals("hypot")
                      ? 0d
                      : name.equals("max") ? Double.NEGATIVE_INFINITY : Double.POSITIVE_INFINITY;
              for (Object v : args) {
                double n = number(v);
                result =
                    switch (name) {
                      case "max" -> Math.max(result, n);
                      case "min" -> Math.min(result, n);
                      default -> Math.hypot(result, n);
                    };
              }
              return result;
            });
      }
    }

    static int int32(double x) {
      return (int) (long) (x % 4294967296d);
    }

    static double half(double x) {
      double magnitude = Math.abs(x);
      if (magnitude >= 65520) return Math.copySign(Double.POSITIVE_INFINITY, x);
      double step = Math.scalb(1d, Math.max(-14, Math.getExponent(magnitude)) - 10);
      return Math.rint(x / step) * step;
    }

    private Builtin evalFunction;

    private Object evaluate(Object source, Frame caller) {
      if (!(source instanceof String text)) return source;
      return boundary(
          () -> {
            Compiler parser =
                new Compiler(
                    text,
                    false,
                    caller == null
                        ? indirectEvalForTests != null && indirectEvalForTests.getAsBoolean()
                        : caller.code.legacyForTests()
                            || legacyHarnessForTests != null
                                && caller.code.span() != null
                                && caller.code.span().source() == legacyHarnessForTests);
            if (caller != null) {
              Set<String> privateNames = new HashSet<>();
              for (Env e = caller.env; e != null; e = e.parent)
                for (var entry : e.cells.entrySet())
                  if (entry.getKey().startsWith("#") && entry.getValue().value instanceof Brand)
                    privateNames.add(entry.getKey());
              parser.evalContext(privateNames, caller.code.classInitializer());
            }
            if (caller != null) {
              parser.directFunctionEval = caller.newTarget != null;
              parser.allowSuperProperty = caller.home() != null;
              parser.allowSuperCall = caller.receiver instanceof DerivedThis;
            }
            Code code = parser.compile();
            Env parent = caller == null ? globals : caller.env;
            boolean persist =
                code.legacyForTests()
                    && ((Map<?, ?>) code.instructions().getFirst().data())
                        .values().stream().allMatch(v -> ((Binding) v).function() != null);
            Env scope = persist ? parent : new Env(parent);
            Frame frame = new Frame(code, scope, Frame.SCRIPT);
            if (caller != null) frame.newTarget = caller.newTarget;
            frame.evalHome = caller == null ? null : caller.home();
            frame.receiver = caller == null ? globalObject : caller.receiver;
            frame.pc = 1;
            enter(frame, code.instructions().getFirst());
            return execute(frame);
          });
    }

    int bufferLimit = BinaryData.MAX;
    private BinaryData binary;
    long blockDeadline;

    Obj sharedBuffer(BinaryData.Shared memory) {
      return binaryData().wrap(memory);
    }

    BinaryData binaryData() {
      if (binary == null) binary = new BinaryData(this);
      return binary;
    }

    private final Env globals = new Env(null);
    private final long budget;
    private long remaining;
    private int nesting;
    private boolean retired;

    public Realm() {
      this(1_000_000);
    }

    public Realm(long budget) {
      this(budget, Execution.TIERED);
    }

    private ErrorConstructor baseError, suppressedError, typeErrorConstructor;
    private Map<String, Obj> errorPrototypes;

    void setIgnoringPrototype(Obj proto, Obj target, Object key, Object value) {
      if (proto == target) throw new Error("TypeError", "Cannot set prototype property");
      if (target.owns(key)) assign(target, key, value);
      else {
        Obj descriptor = new Obj(this, null);
        describeNumber(descriptor, value);
        define(target, key, descriptor);
      }
    }

    void errors() {
      if (baseError != null) return;
      baseError = new ErrorConstructor(this, "Error", null);
      install("Error", baseError);
      errorPrototypes = new HashMap<>();
      errorPrototypes.put("Error", baseError.proto);
      Builtin getStack =
          new Builtin(
              this,
              "get stack",
              0,
              (s, a) -> requireObject(s) instanceof ErrorValue e ? e.stack : UNDEFINED);
      Builtin setStack =
          new Builtin(
              this,
              "set stack",
              1,
              (s, a) -> {
                Obj target = requireObject(s);
                if (!(arg(a, 0) instanceof String stack))
                  throw new Error("TypeError", "Stack must be a string");
                setIgnoringPrototype(baseError.proto, target, "stack", stack);
                return UNDEFINED;
              });
      baseError.proto.properties.put("stack", new Accessor(getStack, setStack));
      baseError.proto.setAttributes("stack", Attributes.INFO);
      method(
          baseError,
          "isError",
          1,
          (s, a) -> arg(a, 0) instanceof ErrorValue || arg(a, 0) instanceof Error);
      method(
          baseError.proto,
          "toString",
          0,
          (s, a) -> {
            if (s instanceof Error error) return error.getMessage();
            Obj obj = requireObject(s);
            Object name = read(obj, "name");
            String n = name == UNDEFINED ? "Error" : string(name);
            Object message = read(obj, "message");
            String m = message == UNDEFINED ? "" : string(message);
            return n.isEmpty() ? m : m.isEmpty() ? n : n + ": " + m;
          });
      for (String name :
          List.of(
              "ReferenceError",
              "SyntaxError",
              "TypeError",
              "RangeError",
              "EvalError",
              "URIError",
              "SuppressedError")) {
        var ctor = new ErrorConstructor(this, name, baseError);
        errorPrototypes.put(name, ctor.proto);
        install(name, ctor);
        if (name.equals("TypeError")) typeErrorConstructor = ctor;
        if (name.equals("SuppressedError")) suppressedError = ctor;
      }
    }

    Object suppress(Object newer, Object older) {
      errors();
      return suppressedError.invoke(newer, older);
    }

    // WeakRef targets are kept alive through the current job checkpoint.
    private Finalizers finalizers;

    private Finalizers finalizers() {
      if (finalizers == null) finalizers = new Finalizers(this);
      return finalizers;
    }

    private Set<Object> keptTargets;

    private static final class WeakTarget extends Obj {
      final java.lang.ref.WeakReference<Object> ref;

      WeakTarget(Realm realm, Obj prototype, Object value) {
        super(realm, prototype);
        ref = new java.lang.ref.WeakReference<>(value);
      }
    }

    private Obj weakRefPrototype;

    private Obj weakRefs() {
      if (weakRefPrototype != null) return weakRefPrototype;
      Obj proto = weakRefPrototype = new Obj(this, objectPrototype);
      Builtin ctor =
          new Builtin(
              this,
              "WeakRef",
              1,
              (s, args) -> {
                throw new Error("TypeError", "WeakRef requires new");
              });
      keptTargets = Collections.newSetFromMap(new IdentityHashMap<>());
      ctor.construct =
          (s, args) -> {
            Object value = arg(args, 0);
            if (!Finalizers.weakable(value)) throw new Error("TypeError", "Invalid WeakRef target");
            keptTargets.add(value);
            return new WeakTarget(this, proto, value);
          };
      ctor.properties.put("prototype", proto);
      proto.properties.put("constructor", ctor);
      proto.setAttributes("constructor", Attributes.METHOD);
      proto.properties.put(tagKey, "WeakRef");
      proto.setAttributes(tagKey, Attributes.INFO);
      method(
          proto,
          "deref",
          0,
          (s, args) -> {
            if (!(s instanceof WeakTarget target))
              throw new Error("TypeError", "Invalid WeakRef receiver");
            Object value = target.ref.get();
            if (value == null) return UNDEFINED;
            keptTargets.add(value);
            return value;
          });
      install("WeakRef", ctor);
      return proto;
    }

    public Realm(long budget, Execution execution) {
      this.execution = Objects.requireNonNull(execution);
      if (budget < 1) throw new IllegalArgumentException();
      this.budget = budget;
      defer(
          "Error ReferenceError SyntaxError TypeError RangeError EvalError URIError"
              + " SuppressedError",
          this::errors);
      defer("DisposableStack AsyncDisposableStack", () -> Resources.install(this));
      objects();
      defer("BigInt Number isNaN isFinite Boolean Math parseInt parseFloat", this::numbers);
      defer(
          "escape unescape encodeURI decodeURI encodeURIComponent decodeURIComponent",
          () -> Globals.install(this));
      defer("Array", this::arrays);
      defer("String", this::strings);
      defer("Promise AggregateError", this::promises);
      evalFunction = new Builtin(this, "eval", 1, (self, args) -> evaluate(arg(args, 0), null));
      Cell evalCell = new Cell(false, evalFunction);
      evalCell.intrinsic = evalCell.variable = true;
      globals.cells.put("eval", evalCell);
      globalObject.properties.put("eval", evalCell);
      globalObject.setAttributes("eval", Attributes.METHOD);
      bind("globalThis", globalObject);
      bind("undefined", UNDEFINED);
      bind("NaN", Double.NaN);
      defer("Symbol", this::symbols);
      defer("Iterator", this::iterators);
      for (String name : List.of("Map", "WeakMap", "Set", "WeakSet"))
        defer(name, () -> Keyed.install(this, name));
      defer("ShadowRealm", this::shadowRealms);
      defer("WeakRef", this::weakRefs);
      defer("FinalizationRegistry", this::finalizers);
      defer("Proxy Reflect", () -> Reflection.install(this));
      defer("JSON", () -> Json.install(this));
      defer("Intl", this::international);
      defer("Temporal", this::temporal);
      defer("RegExp", this::regexes);
      defer("Date", () -> DateValue.install(this));
      bind("Infinity", Double.POSITIVE_INFINITY);
      for (String id : List.of("undefined", "NaN", "Infinity")) {
        globalObject.setAttributes(id, Attributes.FIXED);
        globals.cells.get(id).variable = true;
      }
      defer(
          "ArrayBuffer SharedArrayBuffer DataView Int8Array Uint8Array Uint8ClampedArray Int16Array"
              + " Uint16Array Int32Array Uint32Array Float16Array Float32Array Float64Array"
              + " BigInt64Array BigUint64Array Atomics",
          this::binaryData);
    }

    private void symbols() {
      if (symbolsReady) return;
      symbolsReady = true;
      var symbol =
          new Builtin(
              this,
              "Symbol",
              0,
              (receiver, args) ->
                  new Symbol(args.length == 0 || args[0] == UNDEFINED ? null : string(args[0])));
      install("Symbol", symbol);
      wrapper(symbol, symbolPrototype, new Symbol(""));
      symbolPrototype.properties.put(
          "description",
          new Accessor(
              new Builtin(
                  this,
                  "get description",
                  0,
                  (self, a) -> {
                    Object raw = self instanceof Box box ? box.value : self;
                    if (!(raw instanceof Symbol key))
                      throw new Error("TypeError", "Expected symbol");
                    return key.description == null ? UNDEFINED : key.description;
                  }),
              null));
      symbolPrototype.setAttributes("description", Attributes.INFO);
      symbolPrototype.properties.put(
          primitiveKey,
          new Builtin(
              this,
              "[Symbol.toPrimitive]",
              1,
              (s, a) -> {
                Object raw = s instanceof Box box ? box.value : s;
                if (!(raw instanceof Symbol)) throw new Error("TypeError", "Expected symbol");
                return raw;
              }));
      symbolPrototype.setAttributes(primitiveKey, Attributes.INFO);
      symbolPrototype.properties.put(tagKey, "Symbol");
      symbolPrototype.setAttributes(tagKey, Attributes.INFO);
      symbol.construct =
          (self, args) -> {
            throw new Error("TypeError", "Symbol is not a constructor");
          };
      Map<String, Symbol> registry = symbolRegistry();
      method(
          symbol,
          "for",
          1,
          (s, a) ->
              registry.computeIfAbsent(
                  string(arg(a, 0)),
                  key -> {
                    Symbol v = new Symbol(key);
                    v.registered = true;
                    return v;
                  }));
      method(
          symbol,
          "keyFor",
          1,
          (s, a) -> {
            if (!(arg(a, 0) instanceof Symbol key)) throw new Error("TypeError", "Expected symbol");
            return key.registered ? key.description : UNDEFINED;
          });
      for (Symbol key :
          List.of(
              asyncDisposeKey,
              asyncIteratorKey,
              disposeKey,
              hasInstanceKey,
              spreadKey,
              iteratorKey,
              matchKey,
              matchAllKey,
              replaceKey,
              searchKey,
              speciesKey,
              splitKey,
              primitiveKey,
              tagKey,
              unscopablesKey)) {
        String name = key.description.substring("Symbol.".length());
        symbol.properties.put(name, key);
        symbol.setAttributes(name, Attributes.FIXED);
      }
    }

    private Temporal temporal;

    Temporal temporal() {
      if (temporal == null) temporal = new Temporal(this);
      return temporal;
    }

    private Intl international;

    Intl international() {
      if (international == null) international = new Intl(this);
      return international;
    }

    void defer(String names, Runnable init) {
      var group = new Deferred(init);
      for (String name : names.split(" ")) bind(name, group);
    }

    void install(String name, Object value) {
      Cell cell = globals.cells.get(name);
      if (cell != null && cell.value instanceof Deferred) cell.value = value;
    }

    void check() {
      if (owner != Thread.currentThread()) throw new IllegalStateException("Wrong owner thread");
      if (retired) throw new Error("Cancelled", "Realm retired");
    }

    public void export(String name, Host host) {
      bind(name, Objects.requireNonNull(host));
    }

    public void exportDouble(String name, DoubleUnaryOperator callback) {
      bind(name, new NumericHost(callback));
    }

    private Map<String, Symbol> symbolRegistry;

    private Map<String, Symbol> symbolRegistry() {
      if (symbolRegistry == null) symbolRegistry = new HashMap<>();
      return symbolRegistry;
    }

    private String scriptId;
    private ModuleResolver scriptResolver;
    private Obj shadowPrototype;

    private static final class Shadow extends Obj {
      final Realm child;
      final Graph graph;

      Shadow(Realm parent, Obj proto) {
        super(parent, proto);
        child = new Realm(parent.budget, parent.execution);
        child.symbolRegistry = parent.symbolRegistry();
        child.scriptResolver = parent.scriptResolver;
        child.scriptId = parent.scriptId;
        graph = child.scriptResolver == null ? null : child.new Graph(child.scriptResolver);
      }
    }

    private static Error shadowType() {
      return new Error("TypeError", "Invalid ShadowRealm operation");
    }

    // Only primitives and newly wrapped callables may cross the boundary.
    private Object wrapShadow(Realm source, Object value) {
      try {
        return wrapShadowValue(source, value);
      } catch (Error e) {
        if (e.kind.equals("Cancelled")) throw e;
        throw shadowType();
      }
    }

    private Object wrapShadowValue(Realm source, Object value) {
      if (value == null
          || value == UNDEFINED
          || value instanceof Double
          || value instanceof Boolean
          || value instanceof String
          || value instanceof BigInteger
          || value instanceof Symbol) return value;
      if (!(value instanceof Obj obj) || !typeOf(value).equals("function")) throw shadowType();
      Object size = obj.owns("length") ? source.read(obj, "length") : UNDEFINED;
      double length = size instanceof Double d && d > 0 ? Math.floor(d) : 0;
      Object name = source.read(obj, "name");
      Builtin wrapper =
          new Builtin(
              this,
              name instanceof String s ? s : "",
              0,
              (receiver, args) -> {
                Object self = source.wrapShadow(this, receiver);
                Object[] wrapped = new Object[args.length];
                for (int i = 0; i < args.length; i++) wrapped[i] = source.wrapShadow(this, args[i]);
                return shadowCall(source, () -> source.invokeCallback(obj, self, wrapped));
              });
      wrapper.properties.put("length", length);
      return wrapper;
    }

    private Object shadowCall(Realm other, Supplier<Object> action) {
      int suspended = other.nesting;
      other.nesting = nesting;
      other.remaining = remaining;
      try {
        return other.boundary(() -> wrapShadow(other, action.get()));
      } catch (Error e) {
        if (e.kind.equals("Cancelled")) cancel();

        throw shadowType();
      } finally {
        remaining = other.remaining;
        other.nesting = suspended;
      }
    }

    // Package-private hook for isolated Test262 diagnostics. No public configuration.
    java.util.function.BiPredicate<String, Code> globalEvalForTests;

    private Object shadowEval(Code code, boolean global) {
      Frame frame = new Frame(code, global ? globals : new Env(globals), Frame.SCRIPT);
      frame.receiver = globalObject;
      frame.pc = 1;
      enter(frame, code.instructions().getFirst());
      return execute(frame);
    }

    private Obj shadowRealms() {
      if (shadowPrototype != null) return shadowPrototype;
      Obj proto = shadowPrototype = new Obj(this, objectPrototype);
      Builtin ctor =
          new Builtin(
              this,
              "ShadowRealm",
              0,
              (s, a) -> {
                throw shadowType();
              });
      ctor.construct = (s, a) -> new Shadow(this, proto);
      ctor.properties.put("prototype", proto);
      ctor.setAttributes("prototype", Attributes.FIXED);
      proto.properties.put("constructor", ctor);
      proto.setAttributes("constructor", Attributes.METHOD);
      proto.properties.put(tagKey, "ShadowRealm");
      proto.setAttributes(tagKey, Attributes.INFO);
      method(
          proto,
          "evaluate",
          1,
          (s, a) -> {
            if (!(s instanceof Shadow shadow) || !(arg(a, 0) instanceof String text))
              throw shadowType();
            Code code =
                new Compiler(
                        text,
                        false,
                        legacyShadowForTests != null && legacyShadowForTests.getAsBoolean())
                    .compile();
            boolean global = globalEvalForTests != null && globalEvalForTests.test(text, code);
            return shadowCall(shadow.child, () -> shadow.child.shadowEval(code, global));
          });
      method(
          proto,
          "importValue",
          2,
          (s, a) -> {
            if (!(s instanceof Shadow shadow)) throw shadowType();
            String spec = string(arg(a, 0));
            if (!(arg(a, 1) instanceof String name)) throw shadowType();
            promises();
            Promise result = new Promise();
            jobs.addLast(
                () -> {
                  try {
                    Object value =
                        shadowCall(
                            shadow.child,
                            () -> {
                              if (shadow.graph == null) throw shadowType();
                              String id =
                                  shadow.graph.resolver.resolve(shadow.child.scriptId, spec);
                              ModuleInstance module = shadow.graph.load(id);
                              Cell binding = module.exports.get(name);
                              if (binding == null) throw shadowType();
                              return binding.get();
                            });
                    result.resolve(value, false);
                  } catch (Error e) {
                    if (e.kind.equals("Cancelled")) throw e;
                    errors();
                    result.resolve(typeErrorConstructor.invoke("ShadowRealm import failed"), true);
                  }
                });
            return result;
          });
      install("ShadowRealm", ctor);
      return proto;
    }

    // Only the embedding harness can link realms. Independent Java hosts keep
    // the existing ownership checks for imports, exports and calls.
    private Realm family = this;

    boolean related(Realm realm) {
      return family == realm.family;
    }

    Obj createRelatedRealm() {
      check();
      Realm child = new Realm(budget, execution);
      child.legacyDynamicForTests = legacyDynamicForTests;
      child.globalEvalForTests = globalEvalForTests;
      child.indirectEvalForTests = indirectEvalForTests;
      child.family = family;
      child.namespaceWithAgent(
          "$262",
          Map.of(
              "createRealm",
              a -> child.createRelatedRealm(),
              "detachArrayBuffer",
              a -> BinaryData.detach(arg(a, 0)),
              "evalScript",
              a -> child.run(Engine.compile(string(arg(a, 0))))),
          null);
      child.symbolRegistry = symbolRegistry();
      Obj record = new Obj(this, objectPrototype);
      record.write("global", child.globalObject);
      child.method(
          record, "evalScript", 1, (self, args) -> child.run(Engine.compile(string(arg(args, 0)))));
      return record;
    }

    private Object callRelated(Obj fn, Object receiver, Object[] args, boolean construct) {
      return callRelated(fn, receiver, args, construct ? fn : null);
    }

    private Object callRelated(Obj fn, Object receiver, Object[] args, Obj newTarget) {
      boolean construct = newTarget != null;
      Realm target = fn.owner;
      if (target.family != family) throw new Error("TypeError", "Unrelated realm");
      target.check();
      if (construct && !target.constructor(fn)) throw new Error("TypeError", "Not a constructor");
      // Nested realm calls share the caller's remaining steps and nesting limit,
      // including callbacks that re-enter a suspended realm.
      int suspended = target.nesting;
      target.nesting = nesting;
      target.remaining = remaining;
      try {
        if (construct) return target.boundary(() -> target.constructReflect(fn, args, newTarget));
        return target.invokeCallback(fn, receiver, args);
      } catch (Error e) {
        if (e.kind.equals("Cancelled")) cancel();
        if (e.thrown == e && !(construct && e.failedConstructor == fn)) {
          Cell cell = target.globals.cells.get(e.kind);
          if (cell != null && cell.get() instanceof ErrorConstructor ctor)
            e.thrown = ctor.invoke(e.getMessage());
        }
        throw e;
      } finally {
        remaining = target.remaining;
        target.nesting = suspended;
      }
    }

    private NativeModule.Registry nativeBindings;

    private NativeModule.Registry nativeBindings() {
      check();
      if (nativeBindings == null) nativeBindings = new NativeModule.Registry(this);
      return nativeBindings;
    }

    /** Register an exact resolved module ID. Host exports are instantiated on first import. */
    public Realm nativeModule(String id, NativeModule module) {
      if (nativeBindings()
              .modules
              .putIfAbsent(Objects.requireNonNull(id), Objects.requireNonNull(module))
          != null) throw new IllegalArgumentException("Already registered " + id);
      return this;
    }

    /** Install a read-only namespace as a global without exposing any host class members. */
    public Realm nativeGlobal(String name, NativeModule module) {
      NativeModule.Registry registry = nativeBindings();
      Objects.requireNonNull(name);
      Objects.requireNonNull(module);
      if (globalObject.has(name)) throw new IllegalArgumentException("Already defined " + name);
      bind(name, registry.global(module));
      return this;
    }

    public void namespace(String name, Map<String, Host> methods) {
      bind(name, new Namespace(Map.copyOf(methods)));
    }

    private Builtin sourceConstructor;
    private Obj moduleSourcePrototype;

    private final class ModuleSourceObject extends Obj {
      ModuleSourceObject() {
        super(Realm.this, moduleSourcePrototype);
      }
    }

    private Builtin sourceConstructor() {
      if (sourceConstructor == null) {
        sourceConstructor =
            new Builtin(
                this,
                "AbstractModuleSource",
                0,
                (self, args) -> {
                  throw new Error("TypeError", "Abstract module source");
                });
        Obj proto = new Obj(this, objectPrototype);
        proto.properties.put("constructor", sourceConstructor);
        proto.setAttributes("constructor", Attributes.METHOD);
        proto.properties.put(
            tagKey,
            new Accessor(
                new Builtin(
                    this,
                    "get [Symbol.toStringTag]",
                    0,
                    (s, a) -> s instanceof ModuleSourceObject ? "ModuleSource" : UNDEFINED),
                null));
        proto.setAttributes(tagKey, Attributes.INFO);
        moduleSourcePrototype = new Obj(this, proto);
        sourceConstructor.properties.put("prototype", proto);
      }
      return sourceConstructor;
    }

    void namespaceWithAgent(String name, Map<String, Host> methods, Obj agent) {
      Map<String, Object> entries = new HashMap<>(methods);
      if (agent != null) entries.put("agent", agent);
      entries.put("IsHTMLDDA", new Builtin(this, "", 0, HTML_DDA));
      entries.put("AbstractModuleSource", sourceConstructor());
      // Test262 installs its host namespace as a writable global var.
      Cell cell = new Cell(false, new Namespace(Map.copyOf(entries)));
      cell.variable = true;
      if (globals.cells.putIfAbsent(name, cell) != null) throw new IllegalArgumentException(name);
      globalObject.properties.put(name, cell);
    }

    private void bind(String name, Object value) {
      check();
      boolean intrinsic =
          name.equals("globalThis")
              || value instanceof Deferred
              || value instanceof Builtin
              || value instanceof ErrorConstructor;
      Cell cell = new Cell(!intrinsic, value);
      cell.intrinsic = cell.variable = intrinsic;
      if (intrinsic) globalObject.setAttributes(name, Attributes.METHOD);
      if (globals.cells.putIfAbsent(name, cell) != null) throw new IllegalArgumentException(name);
      globalObject.properties.put(name, globals.cells.get(name));
    }

    private void begin() {
      check();
      if (nesting == 0) remaining = budget;
      if (nesting >= 48) cancel();
      nesting++;
    }

    private Object boundary(Supplier<Object> action) {
      begin();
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
      jobs.clear();
      throw new Error("Cancelled", "Execution limit exceeded");
    }

    @SuppressWarnings("unchecked")
    private void enter(Frame f, Instruction instruction) {
      var bindings = (Map<String, Binding>) instruction.data();
      boolean parameterBody = instruction.left() != 0;
      boolean instantiateVars =
          (parameterBody || f.pc == 1 && instruction.right() == 0) && !f.code.vars().isEmpty();
      if (bindings.isEmpty() && !instantiateVars) return;
      if (f.pc != 1) f.env = new Env(f.env);
      boolean global = f.env.cells == globals.cells;
      for (var entry : bindings.entrySet()) {
        String name = entry.getKey();
        var existing = f.env.cells.get(name);
        if (global) {
          boolean function = entry.getValue().function() != null;
          if (function && !globalObject.extensible && !globalObject.properties.containsKey(name))
            throw new Error(
                "TypeError", "Nonextensible global object", Error.Origin.GLOBAL_DECLARATION);
          if (globalObject.properties.containsKey(name)) {
            Attributes flags = globalObject.attributes(name);
            if (!flags.configurable && (!function || !flags.writable || !flags.enumerable))
              throw new Error(
                  function ? "TypeError" : "SyntaxError",
                  "Restricted global " + name,
                  Error.Origin.GLOBAL_DECLARATION);
          }
          if (existing != null && existing.intrinsic) {
            existing.get();
            continue;
          }
        }
        if (existing != null && !(entry.getValue().function() != null && existing.variable))
          throw new Error("SyntaxError", "Duplicate " + entry.getKey());
      }
      if (instantiateVars) {
        for (String id : f.code.vars()) {
          var prior = f.env.cells.get(id);
          if (global && !globalObject.extensible && !globalObject.properties.containsKey(id))
            throw new Error(
                "TypeError", "Nonextensible global object", Error.Origin.GLOBAL_DECLARATION);
          if (global && prior != null && !prior.variable)
            throw new Error("SyntaxError", "Duplicate " + id);
        }
        for (String id : f.code.vars()) {
          Cell variable = f.env.cells.computeIfAbsent(id, k -> new Cell(false, UNDEFINED));
          if (parameterBody) {
            Cell parameter = f.env.parent.cells.get(id);
            if (parameter != null) variable.value = parameter.value;
          }
          variable.variable = true;
          if (global) {
            if (!globalObject.properties.containsKey(id)) {
              globalObject.properties.put(id, variable);
              globalObject.setAttributes(id, new Attributes(true, true, f.code.legacyForTests()));
            }
          }
        }
      }
      for (var entry : bindings.entrySet()) {
        Binding binding = entry.getValue();
        if (entry.getKey().startsWith("#")) {
          f.env.cells.put(entry.getKey(), new Cell(true, new Brand()));
          continue;
        }
        Object v =
            binding.function() == null ? EMPTY : new Closure(this, binding.function(), f.env);
        if (v instanceof Closure fn)
          fn.properties.put(
              "name", entry.getKey().equals("*default*") ? "default" : entry.getKey());
        var cell = new Cell(binding.constant(), v);
        cell.variable = binding.function() != null;
        f.env.cells.put(entry.getKey(), cell);
        if (global && cell.variable) {
          globalObject.properties.put(entry.getKey(), cell);
          globalObject.setAttributes(entry.getKey(), new Attributes(true, true, false));
        }
      }
    }

    final class ModuleNamespace extends Obj {
      private final ModuleInstance deferred;

      ModuleNamespace(ModuleInstance deferred) {
        super(Realm.this, null);
        this.deferred = deferred;
      }

      void observe(Object key) {
        if (deferred == null || !(key instanceof String name) || name.equals("then")) return;
        if (!deferred.evaluated && !deferred.ready(new HashSet<>()))
          throw new Error("TypeError", "Module cannot be evaluated synchronously");
        if (!deferred.evaluated)
          boundary(
              () -> {
                deferred.evaluateModule();
                return UNDEFINED;
              });
      }

      @Override
      Attributes attributes(Object key) {
        observe(key);
        return super.attributes(key);
      }

      @Override
      boolean enumerable(Object key) {
        return owns(key) && attributes(key).enumerable();
      }

      @Override
      List<String> ownNames() {
        observe("");
        // Namespace keys were inserted in export-name order, including numeric strings.
        List<String> names = new ArrayList<>();
        for (Object key : properties.keySet()) if (key instanceof String name) names.add(name);
        return names;
      }

      @Override
      boolean owns(Object key) {
        observe(key);
        if (properties.get(key) instanceof Cell cell) cell.get();
        return super.owns(key);
      }

      @Override
      boolean writable(Object key) {
        return false;
      }
    }

    private record ModuleEdge(ModuleInstance target, boolean deferred) {}

    private record ImportRef(ModuleInstance module, String name) {}

    private static final Cell AMBIGUOUS = new Cell(true, EMPTY);

    private final class ModuleInstance {
      final Map<String, ImportRef> imports = new LinkedHashMap<>();
      final List<ModuleInstance> stars = new ArrayList<>();
      final Map<String, Cell> exports = new TreeMap<>();
      Cell namespaceBinding;

      // Follow aliases before execution, retaining cell identity through cycles.
      Cell resolveExport(String name, Set<ImportRef> seen) {
        tick();
        if (!seen.add(new ImportRef(this, name))) return null;
        if (seen.size() > 512) throw new Error("RangeError", "Module resolution depth limit");
        String local = source.exports().get(name);
        if (local != null) {
          Cell bound = env.cells.get(local);
          if (bound != null) return bound;
          ImportRef ref = imports.get(local);
          return ref == null ? null : ref.module.resolveExport(ref.name, seen);
        }
        if (name.equals("default")) return null;
        Cell result = null;
        for (var star : stars) {
          Cell next = star.resolveExport(name, seen);
          if (next == null) continue;
          if (result != null && result != next) return AMBIGUOUS;
          result = next;
        }
        return result;
      }

      void collectNames(Set<String> names, Set<ModuleInstance> seen) {
        if (!seen.add(this)) return;
        tick();
        for (String name : source.exports().keySet()) if (!name.equals("default")) names.add(name);
        for (var star : stars) star.collectNames(names, seen);
      }

      void bindImports() {
        imports.forEach(
            (local, ref) -> {
              Cell cell = ref.module.resolveExport(ref.name, new HashSet<>());
              if (cell == null || cell == AMBIGUOUS)
                throw new Error(
                    "SyntaxError",
                    (cell == null ? "Unresolved" : "Ambiguous") + " export " + ref.name,
                    Error.Origin.LINKAGE);
              env.cells.put(local, cell);
            });
        Set<String> names = new HashSet<>(source.exports().keySet());
        if (!stars.isEmpty()) collectNames(names, new HashSet<>());
        for (String name : names) {
          Cell cell = resolveExport(name, new HashSet<>());
          if (cell != null && cell != AMBIGUOUS) exports.put(name, cell);
        }
      }

      Cell namespaceCell() {
        if (namespaceBinding == null) namespaceBinding = new Cell(true, namespaceReference());
        return namespaceBinding;
      }

      final ModuleCode source;
      final List<ModuleEdge> edges = new ArrayList<>();
      final boolean topLevelAwait;
      boolean evaluating;
      Cell deferredBinding;

      Cell deferredCell() {
        if (deferredBinding == null) deferredBinding = new Cell(true, new ModuleNamespace(this));
        return deferredBinding;
      }

      boolean ready(Set<ModuleInstance> seen) {
        if (evaluated || !seen.add(this)) return true;
        if (evaluating || topLevelAwait) return false;
        for (var edge : edges) if (!edge.target.ready(seen)) return false;
        return true;
      }

      // Deferred edges start only the async dependencies. Walk through completed
      // synchronous members too, since their cycle root may still be suspended.
      void collectAsync(Set<ModuleInstance> seen, Set<Promise> waits) {
        if (!seen.add(this)) return;
        if (topLevelAwait || completion != null) {
          Promise wait = evaluateModule();
          if (wait != null) waits.add(wait);
        } else for (var edge : edges) edge.target.collectAsync(seen, waits);
      }

      Obj namespace;
      boolean evaluated;
      Error failed;
      List<ModuleInstance> importers;

      // An already executed member of a cycle shares its root's failure.
      // Only follow eager edges. Deferred importers may never touch this namespace.
      void recordFailure(Error error) {
        if (failed != null) return;
        failed = error;
        if (importers != null)
          for (var importer : importers)
            if (importer.evaluated || importer.evaluating) importer.recordFailure(error);
      }

      Obj namespaceReference() {
        if (namespace == null) namespace = new ModuleNamespace(null);
        return namespace;
      }

      Obj namespace() {
        return populate(namespaceReference(), false);
      }

      Obj deferredNamespace() {
        return populate((Obj) deferredCell().value, true);
      }

      private Obj populate(Obj namespace, boolean deferred) {
        if (namespace.extensible) {
          namespace.properties.put(tagKey, deferred ? "Deferred Module" : "Module");
          namespace.setAttributes(tagKey, Attributes.FIXED);
          for (var entry : exports.entrySet()) {
            String name = entry.getKey();
            if (deferred && name.equals("then")) continue;
            Cell cell = entry.getValue();
            namespace.properties.put(name, cell);
            namespace.setAttributes(name, new Attributes(true, true, false));
          }
          namespace.extensible = false;
        }
        return namespace;
      }

      Promise completion;
      ModuleInstance cycleRoot;
      int discovery, ancestor;
      boolean onStack;

      Promise evaluateModule() {
        return evaluateModule(new ArrayDeque<>());
      }

      // Finish a strongly connected component after its root has visited all
      // dependencies. Imports from outside the cycle wait for that root.
      void finishVisit(ArrayDeque<ModuleInstance> stack) {
        if (ancestor != discovery) return;
        ModuleInstance member;
        do {
          member = stack.pop();
          member.onStack = false;
          member.cycleRoot = this;
        } while (member != this);
      }

      // A back edge during the synchronous DFS sees no completion. Once a module
      // suspends, subsequent importers subscribe to the same completion in order.
      Promise evaluateModule(ArrayDeque<ModuleInstance> stack) {
        if (cycleRoot != null && cycleRoot != this) return cycleRoot.evaluateModule(stack);
        if (failed != null) throw failed;
        if (evaluated) return null;
        if (evaluating) return completion;
        evaluating = true;
        discovery = ancestor = stack.size();
        stack.push(this);
        onStack = true;
        try {
          Set<Promise> waits = new LinkedHashSet<>();
          for (var edge : edges) {
            if (edge.deferred) edge.target.collectAsync(new HashSet<>(), waits);
            else {
              Promise wait = edge.target.evaluateModule(stack);
              if (edge.target.onStack) ancestor = Math.min(ancestor, edge.target.ancestor);
              if (wait != null) waits.add(wait);
            }
          }
          if (waits.isEmpty() && !topLevelAwait) {
            execute(frame);
            finishVisit(stack);
            evaluated = true;
            evaluating = false;
            return null;
          }
          completion = new Promise();
          finishVisit(stack);
          completion.observe(
              () -> {
                evaluating = false;
                if (completion.rejected) recordFailure(Error.guest(completion.result));
                else evaluated = true;
              });
          afterDependencies(
              waits,
              completion,
              () -> {
                if (topLevelAwait) runAsync(frame, completion);
                else {
                  execute(frame);
                  completion.resolve(UNDEFINED, false);
                }
              });
          return completion;
        } catch (Error e) {
          evaluating = false;
          recordFailure(e);
          throw e;
        }
      }

      final Env env = new Env(globals);
      final Frame frame;

      ModuleInstance(ModuleCode source) {
        this.source = source;
        env.imports = new HashSet<>();
        topLevelAwait = source.code().instructions().stream().anyMatch(i -> i.op() == Op.YIELD);
        frame = new Frame(source.code(), env, Frame.DISCARD);
        frame.pc = 1;
        enter(frame, source.code().instructions().getFirst());
      }
    }

    /** Link a graph supplied by the host. No file or network access is implicit. */
    public Map<String, Object> runModule(String entry, ModuleResolver resolver) {
      check();
      String previous = scriptId;
      ModuleResolver saved = scriptResolver;
      try {
        scriptId = entry;
        scriptResolver = resolver;
        return runGraph(entry, resolver);
      } finally {
        scriptId = previous;
        scriptResolver = saved;
      }
    }

    private record DataModule(String id, String type) {}

    // The host entry point alone pumps jobs. An import job must never drain
    // unrelated jobs recursively while its own dependency is suspended.
    private void afterDependencies(Set<Promise> waits, Promise result, Runnable start) {
      if (waits.isEmpty()) {
        start.run();
        return;
      }
      int[] remaining = {waits.size()};
      for (Promise dependency : waits)
        dependency.observe(
            () -> {
              if (result.settled) return;
              if (dependency.rejected) {
                result.resolve(dependency.result, true);
                return;
              }
              if (--remaining[0] == 0) {
                try {
                  start.run();
                } catch (Error e) {
                  reject(result, e);
                }
              }
            });
    }

    private final class Graph {
      private final Map<String, Cell> sources = new HashMap<>();

      Cell sourceBinding(String id) {
        if (id == null) throw new Error("TypeError", "Unresolved module source");
        return sources.computeIfAbsent(
            id,
            key -> {
              if (!resolver.hasSourceObject(key))
                throw new Error(
                    "SyntaxError", "Module has no source representation", Error.Origin.LINKAGE);
              sourceConstructor();
              return new Cell(true, new ModuleSourceObject());
            });
      }

      final Map<DataModule, ModuleInstance> dataModules = new HashMap<>();

      ModuleInstance dataModule(String id, String type) {
        if (id == null) throw new Error("ResolutionError", "Unknown module");
        if (!type.equals("json") && !type.equals("text") && !type.equals("bytes"))
          throw new Error("TypeError", "Unsupported module type " + type);
        DataModule key = new DataModule(id, type);
        var existing = dataModules.get(key);
        if (existing != null) return existing;
        Object value;
        if (type.equals("bytes")) {
          byte[] bytes = resolver.bytes(id);
          if (bytes == null) throw new Error("ResolutionError", "Missing module " + id);
          value = binaryData().immutableBytes(bytes);
        } else {
          String text = resolver.source(id);
          if (text == null) throw new Error("ResolutionError", "Missing module " + id);
          value = text;
          if (type.equals("json")) {
            try {
              value = Json.module(Realm.this, text);
            } catch (Error e) {
              if (!e.kind.equals("SyntaxError")) throw e;
              throw new Error("SyntaxError", "Invalid JSON module " + id, Error.Origin.LINKAGE);
            }
          }
        }
        ModuleInstance module =
            new ModuleInstance(
                new ModuleCode(
                    new Compiler("").compile(), List.of(), Map.of("default", "*default*")));
        Cell cell = new Cell(true, value);
        module.env.cells.put("*default*", cell);
        module.exports.put("default", cell);
        module.evaluated = true;
        dataModules.put(key, module);
        return module;
      }

      final ModuleResolver resolver;
      final Map<String, ModuleInstance> modules = new LinkedHashMap<>();

      Graph(ModuleResolver resolver) {
        this.resolver = resolver;
      }

      void importNamespace(String id, Promise promise, boolean deferred) {
        ModuleInstance root = linked(id);
        Set<Promise> waits = new LinkedHashSet<>();
        if (deferred) root.collectAsync(new HashSet<>(), waits);
        else {
          Promise wait = root.evaluateModule();
          if (wait != null) waits.add(wait);
        }
        afterDependencies(
            waits,
            promise,
            () -> promise.resolve(deferred ? root.deferredNamespace() : root.namespace(), false));
      }

      ModuleInstance load(String id) {
        ModuleInstance root = linked(id);
        Promise wait = root.evaluateModule();
        if (wait != null) {
          while (!wait.settled && !jobs.isEmpty()) {
            tick();
            jobs.removeFirst().run();
          }
          if (!wait.settled) throw new Error("ResolutionError", "Pending top-level await");
          if (wait.rejected) throw Error.guest(wait.result);
        }
        return root;
      }

      ModuleSource input(String id) {
        return new ModuleSource(
            id,
            nativeBindings != null && nativeBindings.modules.containsKey(id)
                ? null
                : resolver.source(id));
      }

      ModuleInstance linked(String id) {
        if (id == null) throw new Error("ResolutionError", "Unknown module");
        ModuleInstance previous = modules.get(id);
        if (previous != null) return previous;
        var order = new ArrayList<ModuleInstance>();
        ModuleInstance root;
        Set<String> existing = new HashSet<>(modules.keySet());
        try {
          root = link(input(id), this, order, 0);
          for (var instance : order) instance.bindImports();
        } catch (Error error) {
          modules.keySet().retainAll(existing);
          throw error;
        }
        // Cyclic namespace imports can refer to bindings linked later in the graph.
        for (ModuleInstance instance : order) {
          for (var edge : instance.edges)
            if (!edge.deferred) {
              if (edge.target.importers == null) edge.target.importers = new ArrayList<>();
              edge.target.importers.add(instance);
            }
          if (instance.namespace != null) instance.namespace();
          if (instance.deferredBinding != null) instance.deferredNamespace();
        }

        return root;
      }
    }

    private final class Origin {
      final Graph graph;
      final String id;
      final Obj meta = new Obj(Realm.this, null);

      Origin(Graph graph, String id) {
        this.graph = graph;
        this.id = id;
        meta.write("url", id);
      }
    }

    void opIMPORT(Frame f) {
      var i = next(f);
      Cell cell = f.env.find("@origin");
      Origin origin = cell == null ? null : (Origin) cell.value;
      if (i.data().equals("meta")) {
        if (origin == null) throw new Error("SyntaxError", "Missing module context");
        f.regs[i.dest()] = origin.meta;
        return;
      }
      Promise p = new Promise();
      f.regs[i.dest()] = p;
      try {
        String spec = string(f.regs[i.left()]);
        String type = null;
        if (i.right() >= 0 && f.regs[i.right()] != UNDEFINED) {
          Obj opts = requireObject(f.regs[i.right()]);
          Object attributes = read(opts, "with");
          if (attributes != UNDEFINED) {
            Obj attrs = requireObject(attributes);
            for (String key : attrs.ownNames()) {
              if (!attrs.enumerable(key)) continue;
              if (!(read(attrs, key) instanceof String attr))
                throw new Error("TypeError", "Invalid import attribute");
              if (key.equals("type")) type = attr;
            }
          }
        }
        String moduleType = type;
        jobs.addLast(
            () -> {
              try {
                if (origin == null) throw new Error("TypeError", "No module resolver");
                String id = origin.graph.resolver.resolve(origin.id, spec);
                if (i.data().equals("source")) {
                  p.resolve(origin.graph.sourceBinding(id).get(), false);
                  return;
                }
                boolean deferred = i.data().equals("defer");
                if (moduleType == null) {
                  origin.graph.importNamespace(id, p, deferred);
                  return;
                }
                ModuleInstance module = origin.graph.dataModule(id, moduleType);
                p.resolve(deferred ? module.deferredNamespace() : module.namespace(), false);
              } catch (Error e) {
                reject(
                    p,
                    e.kind.equals("ResolutionError") ? new Error("TypeError", e.getMessage()) : e);
              } catch (java.nio.file.InvalidPathException e) {
                reject(p, new Error("TypeError", "Invalid module path"));
              }
            });
      } catch (Error e) {
        reject(p, e);
      }
    }

    private Map<String, Object> runGraph(String entry, ModuleResolver resolver) {
      ModuleInstance root = (ModuleInstance) boundary(() -> new Graph(resolver).load(entry));
      Map<String, Object> values = new LinkedHashMap<>();
      root.exports.forEach((key, cell) -> values.put(key, cell.get()));
      return Collections.unmodifiableMap(values);
    }

    private ModuleInstance link(
        ModuleSource input, Graph context, List<ModuleInstance> order, int depth) {
      var graph = context.modules;
      var resolver = context.resolver;
      if (depth > 128) throw new Error("RangeError", "Module depth limit");
      if (graph.containsKey(input.id())) return graph.get(input.id());
      if (input.source() == null) {
        NativeModule nativeModule =
            nativeBindings == null ? null : nativeBindings.modules.get(input.id());
        if (nativeModule == null)
          throw new Error("ResolutionError", "Missing module " + input.id());
        Map<String, Object> values = nativeBindings.exports(nativeModule);
        Map<String, String> names = new LinkedHashMap<>();
        values.keySet().forEach(key -> names.put(key, key));
        var module =
            new ModuleInstance(new ModuleCode(new Compiler("").compile(), List.of(), names));
        values.forEach(
            (key, value) -> {
              var cell = new Cell(true, value);
              module.env.cells.put(key, cell);
              module.exports.put(key, cell);
            });
        module.evaluated = true;
        graph.put(input.id(), module);
        order.add(module);
        return module;
      }
      ModuleCode parsed;
      try {
        parsed = new Compiler(input.source(), isTypeScript(input.id())).module();
      } catch (Error error) {
        if (depth == 0 || error.origin != Error.Origin.EARLY) throw error;
        throw new Error(
            "SyntaxError",
            "Dependency " + input.id() + " failed parsing: " + error.getMessage(),
            Error.Origin.LINKAGE);
      }
      ModuleInstance instance = new ModuleInstance(parsed);
      graph.put(input.id(), instance);
      instance.env.cells.put("@origin", new Cell(true, new Origin(context, input.id())));
      for (Dependency dep : instance.source.dependencies()) {
        String id = resolver.resolve(input.id(), dep.source());
        if (id == null) throw new Error("ResolutionError", "Unknown specifier " + dep.source());
        if (dep.sourcePhase()) {
          String local = dep.imports().keySet().iterator().next();
          instance.env.imports.add(local);
          instance.env.cells.put(local, context.sourceBinding(id));
          continue;
        }
        ModuleInstance target =
            dep.type() == null ? graph.get(id) : context.dataModule(id, dep.type());
        if (target == null) target = link(context.input(id), context, order, depth + 1);
        instance.edges.add(new ModuleEdge(target, dep.deferred()));
        if (dep.star()) instance.stars.add(target);
        for (var spec : dep.imports().entrySet()) {
          String local = spec.getKey();
          instance.env.imports.add(local);
          if (local.equals(dep.namespace())) {
            instance.env.cells.put(
                local, dep.deferred() ? target.deferredCell() : target.namespaceCell());
            if (dep.type() != null) {
              if (dep.deferred()) target.deferredNamespace();
              else target.namespace();
            }
          } else instance.imports.put(local, new ImportRef(target, spec.getValue()));
        }
      }
      order.add(instance);
      return instance;
    }

    private static boolean isTypeScript(String id) {
      return id.endsWith(".ts") || id.endsWith(".mts") || id.endsWith(".cts");
    }

    /** Execute a file, resolving explicit relative module paths inside its directory. */
    public Object run(Path file) throws IOException {
      check();
      var cache = ClassCache.open();
      try {
        return ScopedValue.where(ClassCache.ACTIVE, cache).call(() -> runFile(file));
      } finally {
        cacheHitsOnDisk += cache.hits;
        cacheMissesOnDisk += cache.misses;
      }
    }

    private long cacheHitsOnDisk, cacheMissesOnDisk;

    public long diskCacheHits() {
      check();
      return cacheHitsOnDisk;
    }

    public long diskCacheMisses() {
      check();
      return cacheMissesOnDisk;
    }

    private Object runFile(Path file) throws IOException {
      Path path = file.toRealPath();
      String id = path.toString();
      String source = Files.readString(path);
      if (id.endsWith(".tsx") || id.endsWith(".d.ts"))
        throw new Error("SyntaxError", "Unsupported TypeScript file " + id);
      ModuleResolver resolver =
          new ModuleResolver() {
            public String resolve(String from, String spec) {
              if (!spec.startsWith("./") && !spec.startsWith("../")) return null;
              try {
                Path target = Path.of(from).resolveSibling(spec).toRealPath();
                if (!target.startsWith(path.getParent()) || !Files.isRegularFile(target))
                  return null;
                return target.toString();
              } catch (IOException | InvalidPathException e) {
                return null;
              }
            }

            public byte[] bytes(String name) {
              try {
                return Files.readAllBytes(Path.of(name));
              } catch (IOException e) {
                return null;
              }
            }

            public String source(String name) {
              if (name.equals(id)) return source;
              try {
                return Files.readString(Path.of(name));
              } catch (IOException e) {
                return null;
              }
            }
          };
      if (!id.endsWith(".mts") && !id.endsWith(".mjs")) {
        Compiler parser = new Compiler(source, isTypeScript(id));
        Script script = null;
        try {
          script = new Script(parser);
        } catch (Error e) {
          if (!parser.moduleSyntax) throw e;
        }
        if (script != null) return run(script, id, resolver);
      }
      runModule(id, resolver);
      return UNDEFINED;
    }

    public Object run(Script script, String id, ModuleResolver resolver) {
      check();
      String previous = scriptId;
      ModuleResolver saved = scriptResolver;
      try {
        scriptId = id;
        scriptResolver = resolver;
        if (!script.dynamicImport) return run(script);
        return boundary(
            () -> {
              // Each script captures its own resolver, while global declarations
              // remain visible to other scripts and indirect eval in this realm.
              Env origin = new Env(null);
              origin.cells.put("@origin", new Cell(true, new Origin(new Graph(resolver), id)));
              Env env = new Env(origin, globals.cells);
              Frame f = new Frame(script.code, env, Frame.SCRIPT);
              f.receiver = globalObject;
              return execute(f);
            });
      } finally {
        scriptId = previous;
        scriptResolver = saved;
      }
    }

    public Object run(Script script) {
      return boundary(
          () -> {
            Frame scriptFrame = new Frame(script.code, globals, Frame.SCRIPT);
            scriptFrame.receiver = globalObject;
            return execute(scriptFrame);
          });
    }

    // Avoid constructing a varargs array once a numeric entry point has been linked.
    // Other arguments still take the normal path, including all guest coercions.
    public Object call(Object function, Object x) {
      Jvm code = linkedNumeric(function, 1, x, null);
      if (code == null) return callOne(function, x);
      return invokeNumeric(code, ((Number) x).doubleValue(), 0);
    }

    public Object call(Object function, Object x, Object y) {
      Jvm code = linkedNumeric(function, 2, x, y);
      if (code == null) return callTwo(function, x, y);
      return invokeNumeric(code, ((Number) x).doubleValue(), ((Number) y).doubleValue());
    }

    private Object callOne(Object fn, Object x) {
      return call(fn, new Object[] {x});
    }

    private Object callTwo(Object fn, Object x, Object y) {
      return call(fn, new Object[] {x, y});
    }

    private Jvm linkedNumeric(Object function, int arity, Object x, Object y) {
      check();
      if (!(function instanceof Closure c) || c.owner != this || c.classConstructor) return null;
      Jvm fast = c.compiled;
      if (fast == null || !fast.primitive || fast.arity != arity || !fast.valid()) return null;
      if (!(x instanceof Integer || x instanceof Double)) return null;
      if (arity == 2 && !(y instanceof Integer || y instanceof Double)) return null;
      return fast;
    }

    public Object call(Object function, Object... args) {
      return boundary(
          () -> {
            if (function instanceof Closure c && c.owner == this && !c.classConstructor) {
              Object value = specialized(c, args);
              if (value != EMPTY) return value;
            }
            if (function instanceof Builtin b && b.owner == this) {
              Object[] converted = new Object[args.length];
              for (int i = 0; i < args.length; i++) converted[i] = importValue(args[i]);
              return invokeCallback(b, UNDEFINED, converted);
            }
            Frame start = frame(function, args, Frame.HOST_CALL);
            return start(start);
          });
    }

    private void promote(Closure c) {
      c.compiled =
          Jvm.compile(
              c.code,
              name -> {
                var cell = c.outer.cells.get(name);
                // A linked leaf has no external reads or calls. Checking the binding
                // at entry is sufficient because neither body can reenter guest code.
                if (cell != null
                    && cell.value instanceof Closure target
                    && target != c
                    && !target.classConstructor
                    && target.owner == this) {
                  if (!target.attempted) {
                    var leaf = Jvm.compile(target.code, ignored -> null);
                    if (leaf != null) {
                      target.compiled = leaf;
                      target.attempted = true;
                    }
                  }
                  if (target.compiled != null
                      && target.compiled.primitive
                      && target.compiled.leaf()) {
                    return new Jvm.Link(
                        target.compiled,
                        () -> c.outer.cells.get(name) == cell && cell.value == target);
                  }
                }
                if (c.outer != globals) return null;
                return cell != null
                        && cell.constant
                        && cell.value instanceof Host host
                        && !(host instanceof ErrorConstructor)
                    ? host
                    : null;
              });
      c.attempted = true;
    }

    private Jvm bindNumeric(Object function, int arity) {
      check();
      if (!(function instanceof Closure c) || c.owner != this || c.classConstructor)
        throw new Error("TypeError", "Expected local function");
      if (execution == Execution.BASELINE || c.code.params().size() != arity) return null;
      if (!c.attempted) promote(c);
      return c.compiled != null && c.compiled.primitive && !c.compiled.linked() ? c.compiled : null;
    }

    public DoubleUnaryOperator bindUnary(Object function) {
      Jvm code = bindNumeric(function, 1);
      return code == null ? x -> number(call(function, x)) : x -> invokeNumeric(code, x, 0);
    }

    public DoubleBinaryOperator bindBinary(Object function) {
      Jvm code = bindNumeric(function, 2);
      return code == null
          ? (x, y) -> number(call(function, x, y))
          : (x, y) -> invokeNumeric(code, x, y);
    }

    private double invokeNumeric(Jvm code, double x, double y) {
      begin();
      try {
        compiledCalls++;
        double value = code.direct(this, x, y);
        check();
        return value;
      } finally {
        nesting--;
      }
    }

    private Object specialized(Closure c, Object[] args) {
      if (execution == Execution.BASELINE) return EMPTY;
      if (!c.attempted && (execution == Execution.EAGER || ++c.calls >= 64)) {
        promote(c);
      }
      if (c.compiled == null || !c.compiled.valid() || !c.compiled.accepts(args)) return EMPTY;
      compiledCalls++;
      return c.compiled.run(this, args);
    }

    Object invokeHost(Host h, Object... args) {
      try {
        return importValue(h.invoke(args));
      } catch (Error e) {
        throw e;
      } catch (RuntimeException ex) {
        throw new Error("HostError", ex.toString());
      }
    }

    Object invokeUnary(Host host, double x) {
      return invokeHost(host, x);
    }

    Object importValue(Object v) {
      if (v == null
          || v == UNDEFINED
          || v instanceof String
          || v instanceof Boolean
          || v instanceof BigInteger
          || v instanceof Symbol
          || v instanceof Obj o && o.owner == this) return v;
      if (v instanceof Double) return v;
      if (v instanceof Integer n && n >= 0 && n < 256) return SmallIntegers.values[n];
      if (v instanceof Number n) return n.doubleValue();
      throw new IllegalArgumentException("Unsupported or foreign value");
    }

    private Accessor restrictedCallee;

    private Obj argumentsObject(Object[] args, int dest) {
      arrays();
      Obj result = new Arguments(this);
      result.properties.put("callee", restrictedCallee);
      result.setAttributes("callee", Attributes.FIXED);
      result.properties.put("length", (double) args.length);
      result.setAttributes("length", Attributes.METHOD);
      result.properties.put(iteratorKey, arrayValues);
      result.setAttributes(iteratorKey, Attributes.METHOD);
      for (int i = 0; i < args.length; i++)
        result.properties.put(
            Integer.toString(i), dest == Frame.HOST_CALL ? importValue(args[i]) : args[i]);
      return result;
    }

    private Frame frame(Object fn, Object[] args, int dest) {
      if (!(fn instanceof Closure c) || c.owner != this)
        throw new Error("TypeError", "Expected local function");
      int arity = c.code.params().size();
      Instruction first = c.code.instructions().getFirst();
      if (first.op() == Op.LOCALS) {
        Frame result = new Frame(c.code, c.outer, dest);
        int base = first.left();
        Arrays.fill(result.regs, base + arity, result.regs.length, EMPTY);
        for (int i = 0; i < arity; i++) {
          Object value = arg(args, i);
          result.regs[base + i] = dest == Frame.HOST_CALL ? importValue(value) : value;
        }
        if (dest == Frame.HOST_CALL) for (int i = arity; i < args.length; i++) importValue(args[i]);
        if (c.code.usesArguments()) result.regs[base + arity] = argumentsObject(args, dest);
        return prepare(result, c);
      }
      Env params = new Env(c.outer);
      for (int i = 0; i < arity; i++) {
        Object value = i < args.length ? args[i] : UNDEFINED;
        if (dest == Frame.HOST_CALL) value = importValue(value);
        if (c.code.params().get(i).startsWith("...")) {
          Object[] rest = new Object[Math.max(0, args.length - i)];
          for (int k = 0; k < rest.length; k++)
            rest[k] = dest == Frame.HOST_CALL ? importValue(args[i + k]) : args[i + k];
          value = elements(rest);
        }
        Cell param = new Cell(false, value);
        param.variable = true;
        params.cells.put(c.code.params().get(i), param);
      }
      if (dest == Frame.HOST_CALL) for (int i = arity; i < args.length; i++) importValue(args[i]);
      if (!c.code.arrow()
          && c.code.usesArguments()
          && !params.cells.containsKey("arguments")
          && !((Map<?, ?>) c.code.instructions().getFirst().data()).containsKey("arguments")) {
        params.cells.put("arguments", new Cell(false, argumentsObject(args, dest)));
      }
      return prepare(new Frame(c.code, params, dest), c);
    }

    private Frame prepare(Frame result, Closure c) {
      if (c.code.arrow()) {
        result.receiver = c.lexicalThis;
        result.newTarget = c.lexicalTarget;
      } else result.newTarget = UNDEFINED;
      result.callee = c;
      return result;
    }

    // A cleanup runs once. A new abrupt completion inside it supersedes the saved one.
    private boolean unwind(Frame f, Object returned, Error error) {
      while (f.active != null) {
        var t = f.active;
        Handler h = t.handler;
        f.env = t.outer;
        if (error != null && !t.cleaning && !t.caught && h.catcher() >= 0) {
          t.caught = true;
          f.pc = h.catcher();
          f.result = UNDEFINED;
          if (h.name() != null) {
            f.env = new Env(f.env);
            f.env.cells.put(h.name(), new Cell(false, reason(error)));
          }
          return true;
        }
        if (!t.cleaning && h.cleanup() >= 0) {
          t.cleaning = true;
          t.pendingReturn = returned;
          t.pendingError = error;
          t.completion = f.result;
          f.result = UNDEFINED;
          f.pc = h.cleanup();
          return true;
        }
        f.active = t.parent;
        if (returned == EMPTY && error == null) {
          f.pc = h.end();
          return true;
        }
      }
      if (error != null) return false;
      f.result = returned;
      f.pc = f.code.instructions().size();
      return true;
    }

    private Instruction next(Frame f) {
      tick();
      return f.code.instructions().get(f.pc++);
    }

    void opTRY(Frame f) {
      var i = next(f);
      var data = i.data();

      f.active = new ActiveTry(f, (Handler) data);
      if (i.right() == 0) f.result = UNDEFINED;
    }

    static final Symbol iteratorKey = new Symbol("Symbol.iterator"),
        asyncIteratorKey = new Symbol("Symbol.asyncIterator");

    Object read(Obj object, Object key) {
      return read(object, key, object);
    }

    Object read(Obj object, Object key, Object receiver) {
      Object value = receiver == object ? object.get(key) : object.lookup(key, receiver);
      if (value instanceof Cell cell) return cell.get();
      if (value instanceof Accessor acc)
        return acc.read == null ? UNDEFINED : invokeCallback(acc.read, receiver);
      return value;
    }

    final class Cursor {
      final Object source;
      Obj iterator;
      Object advance;
      int index;
      boolean done;

      boolean async, asyncFromSync;
      boolean stepping;
      String operation;
      Object input;

      Cursor(Obj direct) {
        source = iterator = direct;
        advance = read(direct, "next");
      }

      Cursor(Object source, boolean async) {
        this.async = asyncFromSync = async;
        this.source = source;
        if (source instanceof String) return;
        Obj obj = box(source);
        Object method = async ? read(obj, asyncIteratorKey) : UNDEFINED;
        if (method == UNDEFINED || method == null) method = read(obj, iteratorKey);
        else asyncFromSync = false;
        if (intrinsicArrayIteration(obj, method)) return;
        if (method != UNDEFINED) iterator = requireObject(invokeCallback(method, source));
        else if (obj instanceof Generator g && (async || !g.async)) {
          iterator = obj;
          asyncFromSync = async && !g.async;
        } else throw new Error("TypeError", "Not iterable");
        if (iterator != null) advance = read(iterator, "next");
      }

      Object step(boolean skip) {
        if (done) return UNDEFINED;
        tick();
        if (iterator != null) {
          stepping = true;
          Obj item = requireObject(invokeCallback(advance, iterator));
          done = truth(read(item, "done"));
          Object value = done || skip ? UNDEFINED : read(item, "value");
          stepping = false;
          return value;
        }
        if (source instanceof String text) {
          if (index < text.length()) {
            int start = index;
            index += Character.charCount(text.codePointAt(index));
            return text.substring(start, index);
          }
        } else {
          Obj array = (Obj) source;
          if (index < number(array.get("length"))) {
            String key = Integer.toString(index++);
            return skip ? UNDEFINED : read(array, key);
          }
        }
        done = true;
        return UNDEFINED;
      }

      void closeAbrupt(Error cause) {
        if (stepping || cause.kind.equals("Cancelled")) return;
        closeAfterFailure();
      }

      void closeAfterFailure() {
        try {
          close();
        } catch (Error e) {
          if (e.kind.equals("Cancelled")) throw e;
        }
      }

      void close() {
        if (done || iterator == null) return;
        done = true;
        Object method = read(iterator, "return");
        if (method != null && method != UNDEFINED) requireObject(invokeCallback(method, iterator));
      }
    }

    void opITER(Frame f) {
      var i = next(f);
      f.regs[i.dest()] = new Cursor(f.regs[i.left()], i.right() != 0);
    }

    void opPULL(Frame f) {
      var i = next(f);
      Cursor it = (Cursor) f.regs[i.left()];
      it.stepping = true;
      String op = it.operation;
      it.operation = null;
      Obj item;
      boolean returning = "return".equals(op);
      if ("delegate".equals(i.data())) {
        f.regs[i.right()] = returning;
        // The first delegated next receives one explicit undefined argument.
        if (op == null) {
          op = "next";
          it.input = UNDEFINED;
        }
      }
      if (returning) {
        Object fn = it.iterator == null ? UNDEFINED : read(it.iterator, "return");
        if (it.async && !it.asyncFromSync && (fn == null || fn == UNDEFINED)) {
          Promise input = resolved(it.input), completion = new Promise();
          input.observe(
              () ->
                  completion.resolve(
                      input.rejected ? input.result : iteration(input.result, true),
                      input.rejected));
          f.regs[i.dest()] = completion;
          return;
        }
        item =
            fn == null || fn == UNDEFINED
                ? iteration(it.input, true)
                : requireObject(invokeCallback(fn, it.iterator, it.input));
      } else if ("throw".equals(op)) {
        Object fn = it.iterator == null ? UNDEFINED : read(it.iterator, "throw");
        if (fn == null || fn == UNDEFINED) {
          it.close();
          throw new Error("TypeError", "Missing delegated throw");
        }
        item = requireObject(invokeCallback(fn, it.iterator, it.input));
      } else if (it.iterator == null) item = iteration(it.step(false), it.done);
      else
        item =
            requireObject(
                op == null
                    ? invokeCallback(it.advance, it.iterator)
                    : invokeCallback(it.advance, it.iterator, it.input));
      if (it.asyncFromSync) {
        boolean done = truth(read(item, "done"));
        Promise value, wrapped = new Promise();
        Object raw = read(item, "value");
        try {
          value = resolved(raw);
        } catch (Error error) {
          if (!done && !returning && !error.kind.equals("Cancelled")) it.closeAfterFailure();
          reject(wrapped, error);
          f.regs[i.dest()] = wrapped;
          return;
        }
        value.observe(
            () -> {
              if (value.rejected && !done && !returning) it.closeAfterFailure();
              wrapped.resolve(
                  value.rejected ? value.result : iteration(value.result, done), value.rejected);
            });
        f.regs[i.dest()] = wrapped;
      } else f.regs[i.dest()] = item;
    }

    private record Spread(List<Object> values) {}

    void opSPREAD(Frame f) {
      var i = next(f);
      var it = new Cursor(f.regs[i.left()], false);
      var args = new ArrayList<Object>();
      while (!it.done) {
        var v = it.step(false);
        if (!it.done) args.add(v);
      }
      f.regs[i.dest()] = new Spread(args);
    }

    void opAPPEND(Frame f) {
      var i = next(f);
      Obj array = (Obj) f.regs[i.left()];
      Object value = f.regs[i.right()];
      int index = integer(array.get("length"));
      switch ((int) i.data()) {
        case 0 -> array.write(Integer.toString(index), value);
        case 1 -> {
          Cursor it = new Cursor(value, false);
          while (!it.done) {
            Object item = it.step(false);
            if (!it.done) array.write(Integer.toString(index++), item);
          }
        }
        case 2 -> array.write("length", index + 1d);
      }
    }

    void opSTEP(Frame f) {
      var i = next(f);
      f.regs[i.dest()] = ((Cursor) f.regs[i.left()]).step(i.right() != 0);
    }

    void opREST(Frame f) {
      var i = next(f);
      Cursor it = (Cursor) f.regs[i.left()];
      List<Object> values = new ArrayList<>();
      while (!it.done) {
        Object v = it.step(false);
        if (!it.done) values.add(v);
      }
      f.regs[i.dest()] = elements(values.toArray());
    }

    void opITER_READY(Frame f) {
      var i = next(f);
      ((Cursor) f.regs[i.left()]).stepping = false;
    }

    void opCLOSE(Frame f) {
      var i = next(f);
      Cursor cursor = (Cursor) f.regs[i.left()];
      // A failed next/done/value operation does not trigger IteratorClose.
      if (cursor.stepping) return;
      try {
        cursor.close();
      } catch (Error error) {
        if (error.kind.equals("Cancelled") || f.active.pendingError == null) throw error;
      }
    }

    void opCOERCE(Frame f) {
      var i = next(f);
      Object value = f.regs[i.left()];
      if (value == null || value == UNDEFINED)
        throw new Error("TypeError", "Missing binding source");
    }

    void opCOPY(Frame f) {
      var i = next(f);
      var r = f.regs;
      Set<Object> skip = new HashSet<>();
      for (Object key : (List<?>) i.data())
        skip.add(key instanceof Integer n ? propertyKey(r[n]) : key);
      Obj copy = i.right() == 1 ? (Obj) r[i.dest()] : new Obj(this, objectPrototype);
      Object source = r[i.left()];
      if (source != null && source != UNDEFINED) {
        Obj src = box(source);
        for (Object key : Reflection.keys(src))
          if (!skip.contains(key) && src.enumerable(key)) copy.write(key, read(src, key));
      }
      r[i.dest()] = copy;
    }

    void opYIELD(Frame f) {
      f.yieldSlot = next(f).dest();
    }

    void opTHROW(Frame f) {
      var i = next(f);
      var a = i.left();
      var r = f.regs;
      throw Error.guest(r[a]);
    }

    void opRESOURCE(Frame f) {
      var i = next(f);
      f.regs[i.dest()] = Resources.binding(this, f.regs[i.left()], (boolean) i.data());
    }

    void opDISPOSE(Frame f) {
      var i = next(f);
      f.regs[i.dest()] = ((Resources) f.regs[i.left()]).dispose(f.active.pendingError);
    }

    void opCOMPLETE(Frame f) {
      next(f);
      unwind(f, EMPTY, null);
    }

    void opRESUME(Frame f) {
      next(f);

      var t = f.active;
      f.active = t.parent;
      f.result = t.completion;
      f.env = t.outer;
      if (t.pendingError != null) throw t.pendingError;
      if (t.pendingJump != null) exitLoop(f, t.pendingJump, t.remainingHandlers);
      else if (t.pendingReturn != EMPTY) unwind(f, t.pendingReturn, null);
    }

    // Only the compatibility runner can compile a with statement.
    private Map<String, Cell> objectScope(Obj obj) {
      return new AbstractMap<>() {
        public Set<Entry<String, Cell>> entrySet() {
          return Collections.emptySet();
        }

        public boolean containsKey(Object key) {
          if (!obj.has(key)) return false;
          Object excluded = read(obj, unscopablesKey);
          return !(excluded instanceof Obj list && truth(read(list, key)));
        }

        public Cell get(Object key) {
          if (!containsKey(key)) return null;
          return new Cell(false, UNDEFINED) {
            @Override
            Object get() {
              return read(obj, key);
            }

            @Override
            void set(Object next, boolean strict) {
              if (!Reflection.put(Realm.this, obj, key, next, obj) && strict)
                throw new Error("TypeError", "Read-only property");
            }
          };
        }
      };
    }

    void opENTER(Frame f) {
      Instruction i = next(f);
      if (i.left() < 0) f.env = new Env(f.env, objectScope(box(f.regs[i.right()])));
      else enter(f, i);
    }

    void opREGEXP(Frame f) {
      var i = next(f);
      regexes();
      f.regs[i.dest()] = new Regex(this, (Regex.Literal) i.data());
    }

    void opREBIND(Frame f) {
      next(f);
      Env copy = new Env(f.env.parent);
      f.env.cells.forEach((key, c) -> copy.cells.put(key, new Cell(c.constant, c.value)));
      f.env = copy;
    }

    void opLEAVE(Frame f) {
      next(f);

      f.env = f.env.parent;
    }

    void opVALUE(Frame f) {
      var i = next(f);
      var d = i.dest();
      var data = i.data();
      var r = f.regs;
      r[d] = data;
    }

    void opLOCALS(Frame f) {
      next(f);
    }

    void opREAD_LOCAL(Frame f) {
      var i = next(f);
      var a = i.left();
      var d = i.dest();
      var data = i.data();
      var r = f.regs;

      if (r[a] == EMPTY)
        throw new Error("ReferenceError", "Uninitialized " + data, Error.Origin.UNINITIALIZED);
      r[d] = r[a];
    }

    void opWRITE_LOCAL(Frame f) {
      var i = next(f);
      var a = i.left();
      var b = i.right();
      var d = i.dest();
      var data = i.data();
      var r = f.regs;

      if (r[d] == EMPTY)
        throw new Error("ReferenceError", "Uninitialized " + data, Error.Origin.UNINITIALIZED);
      if (b != 0) throw new Error("TypeError", "Assignment to constant " + data);
      r[d] = r[a];
    }

    void opINIT(Frame f) {
      var i = next(f);
      var a = i.left();
      var data = i.data();
      var r = f.regs;
      f.env.cells.get(data).value = r[a];
    }

    void opTYPE_NAME(Frame f) {
      var i = next(f);
      var d = i.dest();
      var data = i.data();
      var r = f.regs;

      Cell cell = f.env.find((String) data);
      r[d] = typeOf(cell == null ? read(globalObject, data) : cell.get());
    }

    void opMOVE(Frame f) {
      var i = next(f);
      var a = i.left();
      var d = i.dest();
      var r = f.regs;
      r[d] = r[a];
    }

    void opOPTIONAL(Frame f) {
      var i = next(f);
      var a = i.left();
      var b = i.right();
      var d = i.dest();
      var data = i.data();
      var r = f.regs;

      if (r[a] == null || r[a] == UNDEFINED) {
        r[d] = b == 1 ? true : UNDEFINED;
        f.pc = (Integer) data;
      }
    }

    void opPRESENT(Frame f) {
      var i = next(f);
      var a = i.left();
      var data = i.data();
      var r = f.regs;

      if (r[a] != null && r[a] != UNDEFINED) f.pc = (Integer) data;
    }

    void opTRUE(Frame f) {
      var i = next(f);
      var a = i.left();
      var data = i.data();
      var r = f.regs;

      if (truth(r[a])) f.pc = (Integer) data;
    }

    void opGET(Frame f) {
      var i = next(f);
      var d = i.dest();
      var data = i.data();
      var r = f.regs;
      Cell cell = f.env.find((String) data);
      if (cell != null) r[d] = cell.get();
      else if (globalObject.has(data)) r[d] = read(globalObject, data);
      else
        throw new Error(
            "ReferenceError",
            "Unknown " + data + " at offset " + i.offset(),
            Error.Origin.UNBOUND_READ);
    }

    void opRESOLVE(Frame f) {
      var i = next(f);
      String name = (String) i.data();
      for (Env env = f.env; env != null; env = env.parent)
        if (env.cells.containsKey(name)) {
          f.regs[i.dest()] = true;
          return;
        }
      f.regs[i.dest()] = globalObject.has(name);
    }

    void opSET(Frame f) {
      var i = next(f);
      var a = i.left();
      var data = i.data();
      var r = f.regs;

      if (i.right() != 0 && Boolean.FALSE.equals(r[i.right() - 1]) && f.code.legacyForTests()) {
        Reflection.put(this, globalObject, data, r[a], globalObject);
        return;
      }
      if (i.right() != 0 && Boolean.FALSE.equals(r[i.right() - 1]))
        throw new Error(
            "ReferenceError", "Unresolvable assignment " + data, Error.Origin.UNBOUND_WRITE);
      var cell = f.env.writable((String) data);
      if (cell == null) {
        if (!globalObject.has(data)) throw new Error("ReferenceError", "Unknown " + data);
        if (!Reflection.put(this, globalObject, data, r[a], globalObject))
          throw new Error("TypeError", "Global assignment rejected");
        return;
      }
      if (cell.constant) throw new Error("TypeError", "Assignment to constant " + data);
      cell.set(r[a], !f.code.legacyForTests());
    }

    void opARRAY(Frame f) {
      var i = next(f);
      var d = i.dest();
      var data = i.data();
      var r = f.regs;
      r[d] = array((Integer) data);
    }

    void opOBJECT(Frame f) {
      var i = next(f);
      var d = i.dest();
      var r = f.regs;
      r[d] = new Literal(this);
    }

    private void prepareConstruction(Frame f, Object[] args, Obj target) {
      f.constructing = true;
      f.newTarget = target;
      if (f.callee.derived) {
        f.receiver = new DerivedThis(f.callee, target);

        if (f.callee.implicit) superCall(f, args, f.callee.prototype);
      } else {
        Object proto = read(target, "prototype");
        f.receiver =
            new Obj(this, proto instanceof Obj o ? o : functionRealm(target).objectPrototype);
        initialize((Obj) f.receiver, f.callee.initializers);
      }
    }

    private int superDepth;

    private Object superCall(Frame f, Object[] args, Obj base) {
      if (!(f.receiver instanceof DerivedThis binding))
        throw new Error("ReferenceError", "Invalid super call");
      Obj target = binding.target;
      Object value;
      if (base instanceof Reflection
          || base instanceof Bound
          || base != null && base.owner != this) {
        if (!constructor(base)) throw new Error("TypeError", "Invalid base constructor");
        value = constructReflect(base, args, target);
      } else if (base instanceof Closure c) {
        if (superDepth >= 128) cancel();
        superDepth++;
        try {
          Frame call = frame(c, args, Frame.DISCARD);
          prepareConstruction(call, args, target);
          value = execute(call);
        } finally {
          superDepth--;
        }
      } else {
        if (base instanceof Builtin b) {
          if (b.construct instanceof TargetConstructor) value = b.construct.apply(target, args);
          else if (b.construct != null) value = b.construct.apply(UNDEFINED, args);
          else if (b == arrayConstructor) value = b.body.apply(UNDEFINED, args);
          else if (b == promiseConstructor) value = constructPromise(arg(args, 0));
          else if (b == objectConstructor || b.get("prototype") == iteratorPrototype)
            value = new Obj(this, objectPrototype);
          else throw new Error("TypeError", "Invalid base constructor");
        } else if (base instanceof ErrorConstructor error) {
          value = error.invoke(args);
        } else throw new Error("TypeError", "Missing base constructor");
        if (!(base instanceof Builtin b && b.construct instanceof TargetConstructor)
            && value instanceof Obj obj
            && target.get("prototype") instanceof Obj proto) obj.prototype = proto;
      }
      if (binding.value != EMPTY) throw new Error("ReferenceError", "Duplicate super call");
      binding.value = requireObject(value);
      initialize((Obj) value, binding.constructor.initializers);
      return value;
    }

    void opNEW_TARGET(Frame f) {
      var i = next(f);
      f.regs[i.dest()] = f.newTarget == null ? UNDEFINED : f.newTarget;
    }

    void opSUPER(Frame f) {
      var i = next(f);
      if ((boolean) i.data()) {
        if (f.receiver instanceof DerivedThis binding && binding.value == EMPTY)
          throw new Error("ReferenceError", "Missing super call").completionOf(f.callee);
        if (f.home() == null) throw new Error("ReferenceError", "Missing home object");
        f.regs[i.dest()] = f.home().prototype;
      } else {
        Obj base = f.receiver instanceof DerivedThis binding ? binding.constructor.prototype : null;
        f.regs[i.dest()] = new Builtin(this, "super", 0, (s, a) -> superCall(f, a, base));
      }
    }

    void opTHIS(Frame f) {
      Object receiver = f.receiver instanceof DerivedThis binding ? binding.value : f.receiver;
      if (receiver == EMPTY) throw new Error("ReferenceError", "Must call super first");
      var i = next(f);
      var d = i.dest();
      var r = f.regs;
      if (i.data() == Boolean.TRUE && !(receiver instanceof Obj))
        f.receiver =
            receiver = receiver == null || receiver == UNDEFINED ? globalObject : box(receiver);
      r[d] = receiver;
    }

    void opDEFINE(Frame f) {
      var i = next(f);
      var a = i.left();
      var b = i.right();
      var data = i.data();
      var r = f.regs;
      ((Obj) r[a]).write(data instanceof Integer slot ? propertyKey(r[slot]) : data, r[b]);
    }

    void opGETTER(Frame f) {
      var i = next(f);
      var a = i.left();
      var b = i.right();
      var data = i.data();
      var r = f.regs;

      if (r[a] instanceof Literal obj) obj.invalidate();
      if (data instanceof Integer slot) data = propertyKey(r[slot]);
      var props = ((Obj) r[a]).properties;
      Accessor prior = props.get(data) instanceof Accessor acc ? acc : new Accessor(null, null);
      Closure fn = (Closure) r[b];
      props.put(
          data, i.op() == Op.GETTER ? new Accessor(fn, prior.write) : new Accessor(prior.read, fn));
    }

    void opPUT(Frame f) {
      var i = next(f);
      var a = i.left();
      var b = i.right();
      var data = i.data();
      var r = f.regs;

      if (r[a] == null || r[a] == UNDEFINED) throw new Error("TypeError", "Nullish base");
      Object key = data instanceof Integer slot ? propertyKey(r[slot]) : data;
      if (key instanceof PrivateName p) {
        key = f.env.resolve(p.id()).value;
        if (!(r[a] instanceof Obj receiver) || !receiver.properties.containsKey(key))
          throw new Error("TypeError", "Invalid private receiver");
      }
      if (f.code.legacyForTests()
          && !(key instanceof Brand)
          && !(r[a] instanceof Obj mapped && mapped.properties.get(key) instanceof Cell)) {
        Object receiver = i.dest() > 0 ? r[i.dest() - 1] : r[a];
        Reflection.put(this, box(r[a]), key, r[b], receiver);
        return;
      }
      if (i.dest() > 0 || !(r[a] instanceof Obj)) {
        Object receiver = i.dest() > 0 ? r[i.dest() - 1] : r[a];
        Obj base = i.dest() > 0 ? requireObject(r[a]) : box(r[a]).prototype;
        if (!Reflection.put(this, base, key, r[b], receiver))
          throw new Error("TypeError", "Property assignment rejected");
        return;
      }
      Obj o = (Obj) r[a];
      if (!(key instanceof Brand) && o instanceof Reflection proxy) {
        if (!Reflection.put(this, proxy, key, r[b], proxy))
          throw new Error("TypeError", "Proxy rejected assignment");
        return;
      }
      if (o instanceof BinaryData.Typed t && t.indexed(key)) {
        t.write(key, r[b]);
        return;
      }
      if (o instanceof ModuleNamespace) throw new Error("TypeError", "Read-only namespace");
      if (!(key instanceof Brand) && !o.properties.containsKey(key)) {
        for (Obj proto = o.prototype; proto != null; proto = proto.prototype) {
          if (proto instanceof Reflection
              || proto instanceof BinaryData.Typed typed && typed.indexed(key)) {
            if (!Reflection.put(this, proto, key, r[b], o))
              throw new Error("TypeError", "Property assignment rejected");
            return;
          }
          if (proto.properties.containsKey(key)) break;
        }
      }
      Object current = key instanceof Brand ? o.properties.get(key) : o.get(key);
      if (current instanceof Cell mapped) {
        if (mapped.constant) {
          throw new Error("TypeError", "Read-only property");
        }
        if (o.properties.containsKey(key)) mapped.value = r[b];
        else o.write(key, r[b]);
        return;
      }
      if (current instanceof Accessor acc) {
        if (acc.write == null) {
          throw new Error("TypeError", "No setter");
        }
        if (!(acc.write instanceof Closure setterFn) || setterFn.owner != this) {
          invokeCallback(acc.write, o, r[b]);
          return;
        }
        Frame setter = frame(acc.write, new Object[] {r[b]}, Frame.DISCARD);
        setter.receiver = o;
        {
          setter.caller = f;
          f.child = setter;
        }
      } else if (key instanceof Brand) {
        if (!o.attributes(key).writable) throw new Error("TypeError", "Private method");
        o.properties.put(key, r[b]);
      } else if ((o.extensible || o.properties.containsKey(key)) && o.writable(key)) {
        if (o.array) o.write(key, r[b], true);
        else o.write(key, r[b]);
      } else throw new Error("TypeError", "Read-only property");
    }

    void opPROTO(Frame f) {
      var i = next(f);
      var a = i.left();
      var b = i.right();
      var r = f.regs;

      if (r[b] == null || r[b] instanceof Obj) ((Obj) r[a]).prototype = (Obj) r[b];
    }

    void opPROPERTY_KEY(Frame f) {
      var i = next(f);
      Object base = f.regs[i.right()];
      if (base == null || base == UNDEFINED) throw new Error("TypeError", "Nullish base");
      f.regs[i.dest()] = propertyKey(f.regs[i.left()]);
    }

    Object primitiveRead(Object property, Object receiver) {
      if (property instanceof Accessor ac)
        return ac.read() == null ? UNDEFINED : invokeCallback(ac.read(), receiver);
      return property;
    }

    void opPROPERTY(Frame f) {
      var i = next(f);
      var a = i.left();
      var d = i.dest();
      var data = i.data();
      var r = f.regs;

      if (r[a] == null || r[a] == UNDEFINED) throw new Error("TypeError", "Nullish base");
      Object key = data instanceof Integer slot ? propertyKey(r[slot]) : data;
      if (key instanceof PrivateName p) {
        key = f.env.resolve(p.id()).value;
        if (!(r[a] instanceof Obj receiver) || !receiver.properties.containsKey(key))
          throw new Error("TypeError", "Invalid private receiver");
      }
      if ("caller".equals(key) && r[a] instanceof Closure fn && fn.code.legacyForTests()) {
        Frame active = f;
        while (active != null && active.callee != fn) active = active.caller;
        Frame caller = active == null ? null : active.caller;
        r[d] = caller != null && caller.code.legacyForTests() ? caller.callee : null;
        return;
      }
      if (r[a] instanceof Error err) {
        if (key.equals("constructor")) {
          var ctor = globals.cells.get(err.kind);
          r[d] = ctor == null ? UNDEFINED : ctor.get();
          return;
        }
        if (key.equals("name")) r[d] = err.kind;
        else if (key.equals("message")) r[d] = err.getMessage().substring(err.kind.length() + 2);
        else {
          errors();
          r[d] = baseError.proto.get(key);
        }
        return;
      }
      if (r[a] instanceof Double || r[a] instanceof Boolean || r[a] instanceof Symbol) {
        if (r[a] instanceof Symbol) symbols();
        else numbers();
        r[d] =
            primitiveRead(
                (r[a] instanceof Double
                        ? numberPrototype
                        : r[a] instanceof Boolean ? booleanPrototype : symbolPrototype)
                    .lookup(key, r[a]),
                r[a]);
        return;
      }
      if (r[a] instanceof BigInteger) {
        numbers();
        r[d] = primitiveRead(bigIntPrototype.lookup(key, r[a]), r[a]);
        return;
      }
      if (r[a] instanceof String text) {
        long index = Obj.index(key);
        if (key.equals("length")) r[d] = (double) text.length();
        else
          r[d] =
              index >= 0 && index < text.length()
                  ? String.valueOf(text.charAt((int) index))
                  : primitiveRead(stringMethod(key, r[a]), r[a]);
        return;
      }
      if (r[a] instanceof Obj o) {
        Object value =
            key instanceof Brand
                ? o.properties.get(key)
                : i.right() > 0 ? o.lookup(key, r[i.right() - 1]) : o.get(key);
        if (value instanceof Cell mapped) {
          r[d] = mapped.get();
          return;
        }
        if (value instanceof Accessor acc) {
          if (acc.read == null && key instanceof Brand)
            throw new Error("TypeError", "Private accessor has no getter");
          if (acc.read == null) r[d] = UNDEFINED;
          else {
            if (!(acc.read instanceof Closure getterFn) || getterFn.owner != this) {
              r[d] = invokeCallback(acc.read, i.right() > 0 ? r[i.right() - 1] : o);
              return;
            }
            Frame getter = frame(acc.read, new Object[0], d);
            getter.receiver = i.right() > 0 ? r[i.right() - 1] : o;
            {
              getter.caller = f;
              f.child = getter;
            }
          }
        } else r[d] = value;
        return;
      }
      if (!(r[a] instanceof Namespace ns)) throw new Error("TypeError", "Expected host namespace");
      r[d] = ns.methods.get(key);
      if (r[d] == null) r[d] = UNDEFINED;
    }

    void opCLASS(Frame f) {
      var i = next(f);
      var d = i.dest();
      var data = i.data();
      var r = f.regs;
      r[d] = createClass((ClassBody) data, f, i.left() != 0);
      if (i.left() != 0) f.env = f.env.parent;
    }

    void opNAME(Frame f) {
      var i = next(f);
      Closure fn = (Closure) f.regs[i.left()];
      if (!"".equals(fn.properties.get("name"))) return;
      Object key = nameKey(f, i.data());
      String name = functionName(key);
      fn.properties.put("name", (i.right() == 1 ? "get " : i.right() == 2 ? "set " : "") + name);
    }

    void opFUNCTION(Frame f) {
      var i = next(f);
      var d = i.dest();
      var data = i.data();
      var r = f.regs;

      Closure fn;
      if (data instanceof NamedFunction named) {
        Env lexical = new Env(f.env);
        fn = new Closure(this, named.code(), lexical);
        lexical.cells.put(named.id(), new Cell(true, fn));
        fn.properties.put("name", named.id());
      } else fn = new Closure(this, (Code) data, f.env);
      fn.method = i.right() != 0;
      if (fn.method) fn.home = (Obj) r[i.left()];
      if (fn.code.arrow()) {
        fn.lexicalThis = f.receiver;
        fn.lexicalTarget = f.newTarget;
        fn.home = f.home();
      }
      r[d] = fn;
    }

    @SuppressWarnings("unchecked")
    void opEVAL(Frame f) {
      var i = next(f);
      var a = i.left();
      var b = i.right();
      var d = i.dest();
      var data = i.data();
      var r = f.regs;

      var indices = (List<Integer>) data;
      // Keep primitive arguments in registers, including the first call when
      // the compiler can prove the argument expressions numeric.
      if (i.op() == Op.CALL
          && execution != Execution.BASELINE
          && r[a] instanceof Closure fn
          && fn.owner == this
          && !fn.classConstructor
          && f.depth < 4095
          && indices.size() <= 2
          && indices.size() == fn.code.params().size()) {
        Object x = indices.isEmpty() ? 0d : r[indices.getFirst()];
        Object y = indices.size() < 2 ? 0d : r[indices.get(1)];
        if (x instanceof Double left && y instanceof Double right) {
          if (!fn.attempted
              && (execution == Execution.EAGER
                  || fn.calls >= 63
                  || f.program.numericCall(f.pc - 1))) promote(fn);
          Jvm fast = fn.compiled;
          if (fast != null && fast.primitive && fast.valid()) {
            compiledCalls++;
            r[d] = fast.direct(this, left, right);
            return;
          }
        }
      }
      Object[] args = new Object[indices.size()];
      boolean spread = false;
      for (int k = 0; k < args.length; k++) {
        args[k] = r[indices.get(k)];
        spread |= args[k] instanceof Spread;
      }
      if (spread) {
        var all = new ArrayList<Object>();
        for (Object value : args) {
          if (value instanceof Spread list) all.addAll(list.values());
          else all.add(value);
        }
        args = all.toArray();
      }
      if (r[a] instanceof Obj foreign
          && foreign.owner != this
          && !(foreign instanceof Reflection)) {
        r[d] = callRelated(foreign, b < 0 ? UNDEFINED : r[b], args, i.op() == Op.CONSTRUCT);
        return;
      }
      if (r[a] instanceof Closure fn && fn.classConstructor && i.op() != Op.CONSTRUCT)
        throw new Error("TypeError", "Class requires new");
      if (r[a] instanceof Reflection proxy) {
        Object[] actual = args;
        r[d] =
            boundary(
                () ->
                    proxy.invoke(
                        this, b < 0 ? UNDEFINED : r[b], actual, i.op() == Op.CONSTRUCT, proxy));
      } else if (i.op() == Op.EVAL && r[a] == evalFunction) r[d] = evaluate(arg(args, 0), f);
      else if (i.op() == Op.CONSTRUCT && promiseConstructor != null && r[a] == promiseConstructor)
        r[d] = constructPromise(arg(args, 0));
      else if (i.op() == Op.CONSTRUCT && r[a] instanceof Builtin ctor && ctor.construct != null)
        r[d] = ctor.construct.apply(UNDEFINED, args);
      else if (r[a] instanceof Builtin nativeFn
          && (i.op() != Op.CONSTRUCT
              || nativeFn == arrayConstructor
              || nativeFn == objectConstructor))
        r[d] = nativeFn.body.apply(b < 0 ? UNDEFINED : r[b], args);
      else if (r[a] instanceof ErrorConstructor ctor) {
        ErrorValue error = (ErrorValue) ctor.invoke(args);
        error.capture(f);
        r[d] = error;
      } else if (i.op() == Op.CONSTRUCT) {
        Frame called = frame(r[a], args, d);
        if (called.callee.method
            || called.code.arrow()
            || called.code.generator()
            || called.code.async()) throw new Error("TypeError", "Generator is not constructible");
        prepareConstruction(called, args, called.callee);
        {
          called.caller = f;
          f.child = called;
        }
      } else if (r[a] instanceof Padding pad) r[d] = pad.apply(b < 0 ? UNDEFINED : r[b], args);
      else if (r[a] instanceof Host h) {
        r[d] = invokeHost(h, args);
      } else {
        if (r[a] instanceof Closure fn && fn.owner == this && f.depth < 4095) {
          Object v = specialized(fn, args);
          if (v != EMPTY) {
            r[d] = v;
            return;
          }
        }
        var called = frame(r[a], args, d);
        if (b >= 0 && !called.code.arrow()) called.receiver = r[b];
        if (called.code.async()) r[d] = boundary(() -> start(called));
        else if (called.code.generator()) r[d] = generator(called);
        else {
          called.caller = f;
          f.child = called;
        }
      }
    }

    void opRESULT(Frame f) {
      var i = next(f);
      var a = i.left();
      var r = f.regs;

      if (f.dest == Frame.SCRIPT) f.result = r[a];
    }

    void opRETURN(Frame f) {
      var i = next(f);
      var a = i.left();
      var r = f.regs;

      unwind(f, r[a], null);
    }

    void opSAVE_ENV(Frame f) {
      var i = next(f);
      var d = i.dest();
      var r = f.regs;
      r[d] = f.env;
    }

    void opEXIT_LOOP(Frame f) {
      var i = next(f);
      exitLoop(f, i, i.right());
    }

    // A jump crosses only handlers between its source and its lexical target.
    // Each finally can suspend, or replace the jump with another completion.
    private void exitLoop(Frame f, Instruction jump, int handlers) {
      while (handlers > 0) {
        handlers--;
        ActiveTry t = f.active;
        f.env = t.outer;
        if (!t.cleaning && t.handler.cleanup() >= 0) {
          t.cleaning = true;
          t.pendingJump = jump;
          t.remainingHandlers = handlers;
          t.completion = f.result;
          f.result = UNDEFINED;
          f.pc = t.handler.cleanup();
          return;
        }
        f.active = t.parent;
      }
      f.env = (Env) f.regs[jump.left()];
      f.pc = (Integer) jump.data();
    }

    void opKEYS(Frame f) {
      var i = next(f);
      var a = i.left();
      var d = i.dest();
      var r = f.regs;
      r[d] =
          r[a] == null || r[a] == UNDEFINED ? Collections.emptyIterator() : box(r[a]).enumerate();
    }

    void opNEXT_KEY(Frame f) {
      var i = next(f);
      var a = i.left();
      var d = i.dest();
      var data = i.data();
      var r = f.regs;

      Iterator<?> iterator = (Iterator<?>) r[a];
      if (iterator.hasNext()) r[d] = iterator.next();
      else f.pc = (Integer) data;
    }

    void opDELETE(Frame f) {
      var i = next(f);
      var a = i.left();
      var d = i.dest();
      var data = i.data();
      var r = f.regs;

      // Identifier deletion is emitted only for non-strict test code.
      if (a < 0) {
        for (Env env = f.env; env != null && env != globals; env = env.parent) {
          if (env.cells.containsKey(data)) {
            r[d] = false;
            return;
          }
        }
        if (!globalObject.attributes(data).configurable) {
          r[d] = false;
          return;
        }
        globals.cells.remove(data);
        globalObject.remove(data);
        r[d] = true;
        return;
      }
      if (i.right() > 0) throw new Error("ReferenceError", "Cannot delete super property");
      Object key = data instanceof Integer slot ? propertyKey(r[slot]) : data;
      if (key instanceof PrivateName p) {
        key = f.env.resolve(p.id()).value;
        if (!(r[a] instanceof Obj receiver) || !receiver.properties.containsKey(key))
          throw new Error("TypeError", "Invalid private receiver");
      }
      if (r[a] == null || r[a] == UNDEFINED) throw new Error("TypeError", "Missing receiver");
      if (f.code.legacyForTests()) {
        r[d] = Reflection.delete(box(r[a]), key);
        return;
      }
      if (r[a] instanceof Reflection proxy) {
        boolean ok = Reflection.delete(proxy, key);
        if (!ok) throw new Error("TypeError", "Proxy rejected deletion");
        r[d] = ok;
        return;
      }
      if (r[a] instanceof String text
          && (key.equals("length") || Obj.index(key) >= 0 && Obj.index(key) < text.length()))
        throw new Error("TypeError", "String property is not configurable");
      if (r[a] instanceof Obj target) {
        target.materializePrototype(key);
        if (target instanceof BinaryData.Typed t && t.validIndex(key)
            || !target.attributes(key).configurable
            || target == globalObject
                && target.properties.get(key) instanceof Cell c
                && !c.intrinsic) {
          throw new Error("TypeError", "Cannot delete property");
        } else {
          if (target == globalObject) globals.cells.remove(key);
          target.remove(key);
          r[d] = true;
        }
      } else r[d] = true;
    }

    void opJUMP(Frame f) {
      var i = next(f);
      var data = i.data();
      f.pc = (Integer) data;
    }

    void opFALSE(Frame f) {
      var i = next(f);
      var a = i.left();
      var data = i.data();
      var r = f.regs;

      if (!truth(r[a])) f.pc = (Integer) data;
    }

    void opADD(Frame f) {
      var i = next(f);
      var a = i.left();
      var b = i.right();
      var d = i.dest();
      var r = f.regs;

      if (r[a] instanceof Double left && r[b] instanceof Double right) r[d] = left + right;
      else r[d] = binary("+", r[a], r[b]);
    }

    void opLESS(Frame f) {
      var i = next(f);
      var a = i.left();
      var b = i.right();
      var d = i.dest();
      var r = f.regs;

      if (r[a] instanceof Double left && r[b] instanceof Double right) r[d] = left < right;
      else r[d] = binary("<", r[a], r[b]);
    }

    void opPRIVATE_IN(Frame f) {
      var i = next(f);
      Object receiver = f.regs[i.left()];
      if (!(receiver instanceof Obj || receiver instanceof Host || receiver instanceof Error))
        throw new Error("TypeError", "Private membership requires an object");
      Object brand = f.env.resolve((String) i.data()).value;
      f.regs[i.dest()] = receiver instanceof Obj obj && obj.properties.containsKey(brand);
    }

    void opBINARY(Frame f) {
      var i = next(f);
      var a = i.left();
      var b = i.right();
      var d = i.dest();
      var data = i.data();
      var r = f.regs;
      r[d] = binary((String) data, r[a], r[b]);
    }

    void opUPDATE(Frame f) {
      var i = next(f);
      var a = i.left();
      var b = i.right();
      var d = i.dest();
      var data = i.data();
      var r = f.regs;

      Object primitive = numericPrimitive(r[a]);
      boolean increment = data.equals("++");
      if (primitive instanceof BigInteger n) {
        r[b] = n;
        r[d] = increment ? n.add(BigInteger.ONE) : n.subtract(BigInteger.ONE);
      } else {
        double n = number(primitive);
        r[b] = n;
        r[d] = increment ? n + 1 : n - 1;
      }
    }

    void opUNARY(Frame f) {
      var i = next(f);
      var a = i.left();
      var d = i.dest();
      var data = i.data();
      var r = f.regs;
      r[d] =
          switch ((String) data) {
            case "~" -> bitNot(numericPrimitive(r[a]));
            case "!" -> !truth(r[a]);
            case "-" -> negate(numericPrimitive(r[a]));
            case "string" -> string(r[a]);
            case "typeof" -> typeOf(r[a]);
            case "void" -> UNDEFINED;
            default -> number(r[a]);
          };
    }

    private static boolean canTailCall(Frame f) {
      if (f.constructing || !f.program.tailCall(f.pc - 1)) return false;
      for (ActiveTry t = f.active; t != null; t = t.parent) {
        if (!t.cleaning && (!t.caught || t.handler.cleanup() >= 0)) return false;
      }
      return true;
    }

    private Object execute(Frame first) {
      if (first.callee != null && first.callee.classConstructor && !first.constructing)
        throw new Error("TypeError", "Class requires new");
      Frame top = first;
      int depth = 1;
      while (true) {
        if (depth > 4096) cancel();
        Frame f = top;

        try {
          // Completion errors from a derived constructor belong to its caller.
          if (f.pc == f.code.instructions().size()) {
            tick();
            top = f.caller;
            depth--;
            if (f.constructing
                && !(f.result instanceof Obj
                    || f.result instanceof Host
                    || f.result instanceof Error)) {
              if (f.callee.derived && f.result != UNDEFINED)
                throw new Error("TypeError", "Invalid derived constructor return")
                    .completionOf(f.callee);
              f.result = f.receiver instanceof DerivedThis binding ? binding.value : f.receiver;
              if (f.result == EMPTY)
                throw new Error("ReferenceError", "Missing super call").completionOf(f.callee);
            }
            if (top == null) return f.result;
            if (f.dest != Frame.DISCARD) top.regs[f.dest] = f.result;
            continue;
          }

          f.depth = depth;
          if (f.program == null) {
            if (f.callee == null) f.program = new Baseline(f.code);
            else {
              if (f.callee.program == null) f.callee.program = new Baseline(f.code);
              f.program = f.callee.program;
            }
          }
          f.program.run(this, f);
          if (f.yieldSlot >= 0) return f.regs[f.suspension().left()];
          if (f.child != null) {
            top = f.child;
            f.child = null;
            if (canTailCall(f)) {
              top.caller = f.caller;
              top.dest = f.dest;
            } else depth++;
          }

        } catch (Error e) {
          if (e.kind.equals("Cancelled")) throw e;
          while (top != null && !unwind(top, EMPTY, e)) {
            top = top.caller;
            depth--;
          }
          if (top == null) throw e;
        }
      }
    }
  }

  // The Test262 host alone exposes this legacy web exotic.
  private static final NativeBody HTML_DDA =
      (self, args) -> args.length == 0 || "".equals(args[0]) ? null : UNDEFINED;

  private static boolean htmlDda(Object v) {
    return v instanceof Builtin b && b.body == HTML_DDA;
  }

  static String typeOf(Object value) {
    if (htmlDda(value)) return "undefined";
    if (value == UNDEFINED) return "undefined";
    if (value instanceof Double) return "number";
    if (value instanceof BigInteger) return "bigint";
    if (value instanceof String) return "string";
    if (value instanceof Boolean) return "boolean";
    if (value instanceof Symbol) return "symbol";
    if (value instanceof Reflection p && p.callable
        || value instanceof Host
        || value instanceof Closure
        || value instanceof Builtin) return "function";
    return "object";
  }

  // Host Integer arguments can share immutable JS Number values across realms.
  private static final class SmallIntegers {
    static final Double[] values = new Double[256];

    static {
      for (int i = 0; i < values.length; i++) values[i] = (double) i;
    }
  }

  static boolean truth(Object v) {
    return v != null
        && v != UNDEFINED
        && !htmlDda(v)
        && (!(v instanceof BigInteger n) || n.signum() != 0)
        && !Boolean.FALSE.equals(v)
        && !"".equals(v)
        && (!(v instanceof Double n) || n != 0 && !n.isNaN());
  }

  static Object numericPrimitive(Object value) {
    return value instanceof Obj obj ? primitive(obj, false) : value;
  }

  private static Object negate(Object value) {
    if (value instanceof BigInteger n) return n.negate();
    return -number(value);
  }

  private static Object bitNot(Object value) {
    if (value instanceof BigInteger n) return n.not();
    return (double) ~Realm.int32(number(value));
  }

  private static double explicitNumber(Object value) {
    Object v = numericPrimitive(value);
    return v instanceof BigInteger n ? n.doubleValue() : number(v);
  }

  static double number(Object v) {
    if (v instanceof Obj obj) v = primitive(obj, false);
    if (v instanceof Symbol || v instanceof BigInteger)
      throw new Error("TypeError", "Cannot implicitly convert to number");
    if (v == null) return 0;
    if (v instanceof Double n) return n;
    if (v instanceof Boolean b) return b ? 1 : 0;
    if (v instanceof String s) {
      s = StringMethods.trim(s, true, true);
      if (s.isEmpty()) return 0;
      if (s.length() > 2 && s.charAt(0) == '0') {
        int base =
            switch (s.charAt(1)) {
              case 'x', 'X' -> 16;
              case 'o', 'O' -> 8;
              case 'b', 'B' -> 2;
              default -> 0;
            };
        if (base != 0) {
          if (s.charAt(2) == '+' || s.charAt(2) == '-') return Double.NaN;
          try {
            return new java.math.BigInteger(s.substring(2), base).doubleValue();
          } catch (NumberFormatException e) {
            return Double.NaN;
          }
        }
      }
      if (!s.endsWith("Infinity") && s.chars().anyMatch(c -> "0123456789+-.eE".indexOf(c) < 0))
        return Double.NaN;
      try {
        return Double.parseDouble(s);
      } catch (NumberFormatException ignored) {
      }
    }
    return Double.NaN;
  }

  public static String display(Object v) {
    if (v instanceof Double n) {
      if (Math.abs(n) < 1e16 && n == n.longValue()) return Long.toString(n.longValue());
      if (Math.abs(n) == Double.MIN_VALUE) return n < 0 ? "-5e-324" : "5e-324";
      String shortest = Double.toString(n);
      int e = shortest.indexOf('E');
      if (e < 0) return shortest;
      int exponent = Integer.parseInt(shortest.substring(e + 1));
      if (exponent >= -6 && exponent < 21)
        return java.math.BigDecimal.valueOf(n).stripTrailingZeros().toPlainString();
      String mantissa = shortest.substring(0, e);
      if (mantissa.endsWith(".0")) mantissa = mantissa.substring(0, mantissa.length() - 2);
      return mantissa + "e" + (exponent > 0 ? "+" : "") + exponent;
    }
    if (v instanceof Closure || v instanceof Host) return "[function]";
    return String.valueOf(v);
  }

  private static boolean strictEqual(Object x, Object y) {
    if (x instanceof Double a) return y instanceof Double b && a.doubleValue() == b.doubleValue();
    return x instanceof String || x instanceof Boolean || x instanceof BigInteger
        ? x.equals(y)
        : x == y;
  }

  private static boolean looseEqual(Object x, Object y) {
    if (x == null || x == UNDEFINED) return y == null || y == UNDEFINED || htmlDda(y);
    if (y == null || y == UNDEFINED) return htmlDda(x);
    if (x instanceof Obj a) {
      if (y instanceof Obj) return x == y;
      return looseEqual(primitive(a, "default"), y);
    }
    if (y instanceof Obj b) return looseEqual(x, primitive(b, "default"));
    if (x instanceof Symbol || y instanceof Symbol) return x == y;
    if (x instanceof BigInteger a) return Objects.equals(BigInts.compare(a, y), 0);
    if (y instanceof BigInteger b) return Objects.equals(BigInts.compare(b, x), 0);
    if (x instanceof Boolean
        || y instanceof Boolean
        || x instanceof String && y instanceof Double
        || y instanceof String && x instanceof Double) return number(x) == number(y);
    return strictEqual(x, y);
  }

  // A dynamic host value combined with a Number via -, *, / or % always
  // produces a Number or throws. Keep coercion and mixed BigInt errors in one place.
  static double hostArithmetic(Object x, double y, String op) {
    if (x instanceof Double n) return arithmetic(n, y, op);
    return (double) binary(op, x, y);
  }

  private static double arithmetic(double n, double y, String op) {
    return switch (op) {
      case "*" -> n * y;
      case "-" -> n - y;
      case "/" -> n / y;
      case "%" -> n % y;
      default -> throw new AssertionError(op);
    };
  }

  private static boolean ordinaryHasInstance(Object y, Object x) {
    if (y instanceof Bound b) return truth(binary("instanceof", x, b.target));
    if (y instanceof ErrorConstructor ctor) {
      if (x instanceof Obj obj) {
        for (Obj p = obj.prototype; p != null; p = p.prototype) if (p == ctor.proto) return true;
        return false;
      }
      return x instanceof Error e && (ctor.kind.equals("Error") || ctor.kind.equals(e.kind));
    }
    if (!(y instanceof Obj fn)
        || !(fn instanceof Closure
            || fn instanceof Builtin
            || fn instanceof Reflection p && p.callable))
      throw new Error("TypeError", "Expected constructor");
    if (!(x instanceof Obj o)) return false;
    if (!(fn.owner.read(fn, "prototype") instanceof Obj proto))
      throw new Error("TypeError", "Invalid prototype");
    for (Obj p = Reflection.proto(o); p != null; p = Reflection.proto(p)) {
      if (p instanceof Reflection) fn.owner.tick();
      if (p == proto) return true;
    }
    return false;
  }

  private static Object binary(String op, Object x, Object y) {
    if (op.equals("in")) {
      Object key = propertyKey(x);
      if (y instanceof Error)
        return key.equals("name") || key.equals("message") || key.equals("constructor");
      if (!(y instanceof Obj target)) throw new Error("TypeError", "Expected object");
      return target.has(key);
    }
    if (op.equals("instanceof")) {
      if (y instanceof Obj rhs) {
        Object method = rhs.owner.read(rhs, rhs.owner.hasInstanceKey);
        if (method != null && method != UNDEFINED && method != rhs.owner.defaultHasInstance)
          return truth(rhs.owner.invokeCallback(method, rhs, x));
      }
      return ordinaryHasInstance(y, x);
    }
    if (op.equals("==") || op.equals("!=")) return looseEqual(x, y) == op.equals("==");
    if (op.equals("===") || op.equals("!==")) return strictEqual(x, y) == op.equals("===");
    if (x instanceof Obj o) x = primitive(o, op.equals("+") ? "default" : "number");
    // Arithmetic converts the left operand to numeric before coercing the right.
    // Addition and relational operators first obtain both primitives.
    if (x instanceof Symbol && !Set.of("+", "<", ">", "<=", ">=").contains(op))
      throw new Error("TypeError", "Cannot implicitly convert symbol to number");
    if (y instanceof Obj o) y = primitive(o, op.equals("+") ? "default" : "number");
    if (op.equals("+") && (x instanceof String || y instanceof String))
      return string(x) + string(y);
    if (x instanceof BigInteger || y instanceof BigInteger) return BigInts.binary(op, x, y);
    double a = number(x), b = number(y);
    if (x instanceof String s
        && y instanceof String t
        && Set.of("<", ">", "<=", ">=").contains(op)) {
      a = s.compareTo(t);
      b = 0;
    }
    return switch (op) {
      case "&" -> (double) (Realm.int32(a) & Realm.int32(b));
      case "|" -> (double) (Realm.int32(a) | Realm.int32(b));
      case "^" -> (double) (Realm.int32(a) ^ Realm.int32(b));
      case "<<" -> (double) (Realm.int32(a) << Realm.int32(b));
      case ">>" -> (double) (Realm.int32(a) >> Realm.int32(b));
      case ">>>" -> (double) Integer.toUnsignedLong(Realm.int32(a) >>> Realm.int32(b));
      case "+" -> a + b;
      case "-", "*", "/", "%" -> arithmetic(a, b, op);
      case "**" -> Math.pow(a, b);

      case "<" -> a < b;
      case "<=" -> a <= b;
      case ">" -> a > b;
      case ">=" -> a >= b;
      default -> throw new AssertionError(op);
    };
  }
}
