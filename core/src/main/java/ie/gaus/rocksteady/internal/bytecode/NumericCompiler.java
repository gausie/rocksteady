package ie.gaus.rocksteady.internal.bytecode;

import ie.gaus.rocksteady.internal.compiler.Instructions;
import ie.gaus.rocksteady.internal.compiler.Instructions.Code;
import ie.gaus.rocksteady.internal.compiler.Instructions.Op;
import ie.gaus.rocksteady.internal.runtime.Functions;
import ie.gaus.rocksteady.internal.runtime.HostFunction;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.util.*;

/**
 * Numeric functions with guarded numeric callees. Every guard runs before the first guest
 * instruction.
 */
public final class NumericCompiler {
  public record Link(NumericCompiler target, java.util.function.BooleanSupplier valid) {}

  private final Object host;

  public boolean linked() {
    return host instanceof Link;
  }

  public boolean valid() {
    return !(host instanceof Link link) || link.valid.getAsBoolean();
  }

  public boolean leaf() {
    return host == null;
  }

  // Only the unbound template is retained by Code. A new closure must resolve and
  // guard its own target, even if the caller was already compiled in a different realm.
  record Template(
      String name, int linkedArity, boolean dynamic, boolean primitive, MethodHandle entry) {
    boolean matches(Object target) {
      if (name == null) return target == null;
      if (linkedArity >= 0) return target instanceof Link l && l.target.arity == linkedArity;
      return target instanceof HostFunction
          && dynamic == !(target instanceof Functions.NumericUnary);
    }
  }

  public final boolean primitive;
  public final int arity;
  private final MethodHandle entry;
  // What the generated code takes as its host: a linked callee's bound entry, so a call site
  // that holds this compiler's bound entry as a constant also sees the callee's as one.
  private final Object argument;
  private final MethodHandle bound;

  private NumericCompiler(Template template, Object host, int arity) {
    this.primitive = template.primitive;
    this.entry = template.entry;
    this.host = host;
    this.arity = arity;
    this.argument = host instanceof Link link ? link.target.bound : host;
    this.bound = primitive ? MethodHandles.insertArguments(entry, 1, argument) : null;
  }

  public static NumericCompiler compile(
      Code code, java.util.function.Function<String, Object> resolve) {
    var methods = code.methods();
    var cached = methods.numeric;
    Object host = null;
    String name = null;
    if (cached != null) {
      name = cached.name;
      if (name != null && (host = resolve.apply(name)) == null) return null;
      if (cached.matches(host)) return new NumericCompiler(cached, host, code.params().size());
    }
    // Generator and async bodies now start with LOCALS too, but a call must not run them.
    if (code.usesArguments()
        || code.async()
        || code.generator()
        || code.registers() > 256
        || code.instructions().size() > 512
        || code.instructions().getFirst().op() != Op.LOCALS) return null;
    if (code.instructions().stream().anyMatch(i -> i.op() == Op.OBJECT)) {
      code = scalarize(code);
      if (code == null) return null;
    }
    boolean[] bool = new boolean[code.registers()];
    boolean primitive = code.params().size() <= 2;
    if (cached == null) {
      for (var i : code.instructions()) {
        if (i.op() == Op.GET) {
          if (name != null) return null;
          name = (String) i.data();
          host = resolve.apply(name);
          if (host == null) return null;
        }
      }
    }
    int dynamicUse = -1;
    if (host instanceof HostFunction && !(host instanceof Functions.NumericUnary)) {
      dynamicUse = consumer(code);
      if (dynamicUse < 0) return null;
    }
    if (!eligible(code, bool, dynamicUse, host instanceof Link link ? link.target.arity : 1))
      return null;
    for (var i : code.instructions()) if (i.op() == Op.RETURN && bool[i.left()]) primitive = false;
    if (host != null && !primitive) return null;
    var emitter = new NumericEmitter(code, bool, dynamicUse, host instanceof Link, primitive);
    var template =
        new Template(
            name,
            host instanceof Link link ? link.target.arity : -1,
            dynamicUse >= 0,
            primitive,
            emitter.method());
    methods.numeric = template;
    return new NumericCompiler(template, host, code.params().size());
  }

  // Straight-line numeric literals can use one JVM double per own property.
  // Reject escapes, inherited reads, writes to absent keys and control-flow joins.
  // Keep each original instruction position so the execution cost stays exact.
  private static Code scalarize(Code code) {
    var ops = new ArrayList<>(code.instructions());
    int regs = code.registers();
    Map<Integer, Map<String, Integer>> aliases = new HashMap<>();
    for (int pc = 1; pc < ops.size(); pc++) {
      var i = ops.get(pc);
      int a = i.left(), b = i.right(), d = i.dest();
      var fields = aliases.get(a);
      int from = -1, to = -1;
      switch (i.op()) {
        case OBJECT -> aliases.put(d, new HashMap<>());
        case MOVE, READ_LOCAL, WRITE_LOCAL -> {
          if (aliases.containsKey(d)) return null;
          if (fields == null) continue;
          if (i.op() == Op.WRITE_LOCAL) return null;
          aliases.put(d, fields);
        }
        case DEFINE, PUT, PROPERTY -> {
          if (fields == null || !(i.data() instanceof String key)) return null;
          if (i.op() == Op.DEFINE && !fields.containsKey(key)) fields.put(key, regs++);
          if (!fields.containsKey(key)) return null;
          if (i.op() == Op.PROPERTY) {
            from = fields.get(key);
            to = d;
          } else {
            if (aliases.containsKey(b)) return null;
            from = b;
            to = fields.get(key);
          }
        }
        case ADD, LESS, BINARY -> {
          if (fields != null || aliases.containsKey(b)) return null;
          continue;
        }
        case RETURN -> {
          if (fields != null) return null;
          continue;
        }
        case VALUE -> {
          continue;
        }
        default -> {
          return null;
        }
      }
      ops.set(
          pc,
          from < 0
              ? new Instructions.Instruction(Op.LOCALS, 0, 0, 0, null, i.offset())
              : new Instructions.Instruction(Op.MOVE, to, from, 0, null, i.offset()));
    }
    return new Code(
        code.params(),
        false,
        false,
        false,
        code.arrow(),
        code.classInitializer(),
        code.legacyForTests(),
        code.vars(),
        regs,
        List.copyOf(ops),
        code.span());
  }

  // Keep the untyped result boxed until its sole use. The block between
  // call and coercion must be straight-line and cannot observe the result.
  private static int consumer(Code code) {
    int result = -1;
    var ops = code.instructions();
    for (int pc = 0; pc < ops.size(); pc++) {
      var i = ops.get(pc);
      if (i.op() == Op.CALL) {
        result = i.dest();
        continue;
      }
      if (result < 0 || i.op() == Op.MOVE || i.op() == Op.READ_LOCAL || i.op() == Op.VALUE)
        continue;
      if (i.op() == Op.BINARY
          && i.left() == result
          && Set.of("-", "*", "/", "%").contains(i.data())) return pc;
      return -1;
    }
    return -1;
  }

  // Intersect defined slots at joins. Back edges only add definitions.
  // Comparison results are single-use temporaries, never numeric locals.
  private static boolean eligible(Code code, boolean[] bool, int dynamicUse, int arity) {
    var ops = code.instructions();
    BitSet[] incoming = new BitSet[ops.size() + 1];
    int base = ops.getFirst().left();
    int hostSlot = -1;
    boolean called = false;
    boolean branch = false;
    incoming[0] = new BitSet();
    incoming[0].set(base, base + code.params().size());
    for (int pc = 0; pc < ops.size(); pc++) {
      if (incoming[pc] == null) return false;
      var live = (BitSet) incoming[pc].clone();
      var i = ops.get(pc);
      int a = i.left(), b = i.right(), d = i.dest();
      switch (i.op()) {
        case GET -> {
          if (branch || hostSlot != -1 || d >= base) return false;
          hostSlot = d;
        }
        case CALL -> {
          if (hostSlot < 0 || called || a != hostSlot || b != -1) return false;
          var args = (List<?>) i.data();
          if (args.size() != arity) return false;
          for (Object index : args) {
            int arg = (int) index;
            if (!live.get(arg) || bool[arg]) return false;
          }
          called = true;
          if (dynamicUse < 0) live.set(d);
        }
        case LOCALS -> {}
        case VALUE -> {
          if (!(i.data() instanceof Double)) return false;
          live.set(d);
        }
        case MOVE, READ_LOCAL, WRITE_LOCAL -> {
          if (!live.get(a)
              || bool[a]
              || bool[d]
              || i.op() == Op.WRITE_LOCAL && (b != 0 || !live.get(d))) return false;
          live.set(d);
        }
        case ADD, LESS, BINARY -> {
          if ((pc != dynamicUse && !live.get(a)) || !live.get(b) || bool[a] || bool[b])
            return false;
          switch ((String) i.data()) {
            case "+", "-", "*", "/", "%" -> {}
            case "<", "<=", ">", ">=" -> {
              if (live.get(d) || d >= base) return false;
              bool[d] = true;
            }
            default -> {
              return false;
            }
          }
          live.set(d);
        }
        case TRUE, FALSE, JUMP -> {
          branch = true;
          if (hostSlot >= 0 && !called) return false;
          if (i.op() != Op.JUMP && (!live.get(a) || !bool[a])) return false;
          int target = (int) i.data();
          if (target <= pc) {
            if (dynamicUse >= 0) return false;
            var missing = (BitSet) incoming[target].clone();
            missing.andNot(live);
            if (!missing.isEmpty()) return false;
          } else merge(incoming, target, live);
          if (i.op() == Op.JUMP) continue;
        }
        case RETURN -> {
          if (!live.get(a)) return false;
          continue;
        }
        default -> {
          return false;
        }
      }
      merge(incoming, pc + 1, live);
    }
    return (hostSlot < 0 || called) && incoming[ops.size()] == null;
  }

  private static void merge(BitSet[] incoming, int pc, BitSet live) {
    if (incoming[pc] == null) incoming[pc] = (BitSet) live.clone();
    else incoming[pc].and(live);
  }

  public boolean accepts(Object[] args) {
    if (args.length != arity) return false;
    for (Object v : args) if (!(v instanceof Double || v instanceof Integer)) return false;
    return true;
  }

  /** direct as a handle taking the realm and the two numbers, for a call site to inline. */
  public MethodHandle bound() {
    return bound;
  }

  public double direct(RuntimeRealm realm, double x, double y) {
    try {
      return (double) bound.invokeExact(realm, x, y);
    } catch (RuntimeException | Error e) {
      throw e;
    } catch (Throwable e) {
      throw new AssertionError(e);
    }
  }

  public Object run(RuntimeRealm realm, Object[] args) {
    if (primitive)
      return direct(
          realm,
          args.length > 0 ? ((Number) args[0]).doubleValue() : 0,
          args.length > 1 ? ((Number) args[1]).doubleValue() : 0);
    try {
      return entry.invokeExact(realm, args);
    } catch (RuntimeException | Error e) {
      throw e;
    } catch (Throwable e) {
      throw new AssertionError(e);
    }
  }
}
