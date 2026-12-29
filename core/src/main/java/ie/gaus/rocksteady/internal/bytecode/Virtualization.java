package ie.gaus.rocksteady.internal.bytecode;

import static ie.gaus.rocksteady.internal.bytecode.Body.*;

import ie.gaus.rocksteady.internal.ir.Instructions.Op;
import ie.gaus.rocksteady.internal.objects.ObjectLiterals.Keys;
import java.util.*;

/**
 * Object literals that never leave one straight run of instructions. Only their own property
 * definitions and reads of defined properties touch them. No frame or baseline code can see them.
 * Their fields become pseudo registers, and the code never builds the objects.
 */
final class Virtualization {
  // Operations on an object whose fields live in pseudo registers instead of a heap object.
  static final int V_OBJECT = 1,
      V_MOVE = 2,
      V_FIELD_DEFINE = 3,
      V_NESTED_DEFINE = 4,
      V_FIELD_READ = 5,
      V_NESTED_READ = 6;

  // Per instruction, how it acts on an object kept in locals, and the field it uses.
  final int[] kinds, fields;
  // The frame registers and the pseudo registers.
  final int width;

  private Virtualization(int[] kinds, int[] fields, int width) {
    this.kinds = kinds;
    this.fields = fields;
    this.width = width;
  }

  /** The objects to keep in locals, from a flow without any, or null if there are none. */
  static Virtualization find(Body body, TypeFlow flow) {
    return new Finder(body, flow).find();
  }

  // An OBJECT that starts empty, or with the keys that its definitions set.
  private static boolean plain(Object data) {
    return data == null || data instanceof Keys;
  }

  private static final class Finder {
    private final Body body;
    private final TypeFlow flow;
    private int pseudoCount;

    Finder(Body body, TypeFlow flow) {
      this.body = body;
      this.flow = flow;
    }

    Virtualization find() {
      int n = body.n;
      // A parameter can be read through the arguments object, which cannot see a virtual object.
      if (body.mapped) return null;
      BitSet sites = new BitSet();
      for (int pc = 0; pc < n; pc++)
        if (flow.reached(pc)
            && body.ops.get(pc).op() == Op.OBJECT
            && plain(body.ops.get(pc).data())) sites.set(pc);
      if (sites.isEmpty()) return null;
      // A run starts wherever control can arrive other than from the instruction before.
      int[] preds = new int[n + 1];
      BitSet leaders = new BitSet();
      leaders.set(0);
      for (int pc = 0; pc < n; pc++) {
        if (!flow.reached(pc)) continue;
        for (int to : flow.successors(pc)) {
          preds[to]++;
          if (to != pc + 1) leaders.set(to);
        }
      }
      for (int pc = 1; pc <= n; pc++) if (preds[pc] != 1) leaders.set(pc);
      BitSet escaped = new BitSet();
      int[] kinds = new int[n];
      Map<String, Integer> pseudo = new HashMap<>();
      int[] fields = new int[n];
      while (true) {
        Arrays.fill(kinds, 0);
        boolean changed = false;
        for (int start = 0; start < n; start = leaders.nextSetBit(start + 1)) {
          if (start < 0) break;
          int end = leaders.nextSetBit(start + 1);
          if (end < 0 || end > n) end = n;
          int site = sites.nextSetBit(start);
          if (site < 0 || site >= end) continue;
          changed |= walk(start, end, escaped, kinds, pseudo, fields, false);
        }
        if (!changed) break;
      }
      boolean any = false;
      for (int k : kinds) any |= k == V_OBJECT;
      if (!any) return null;
      pseudo.clear();
      for (int start = 0; start < n; start = leaders.nextSetBit(start + 1)) {
        if (start < 0) break;
        int end = leaders.nextSetBit(start + 1);
        if (end < 0 || end > n) end = n;
        int site = sites.nextSetBit(start);
        if (site < 0 || site >= end) continue;
        walk(start, end, escaped, kinds, pseudo, fields, true);
      }
      return new Virtualization(kinds, fields, body.registers + pseudo.size());
    }

    // One straight run. Returns true if it found another object that must be real.
    private boolean walk(
        int start,
        int end,
        BitSet escaped,
        int[] kinds,
        Map<String, Integer> pseudo,
        int[] fields,
        boolean assign) {
      int n = body.n;
      Map<Integer, Integer> alias = new HashMap<>();
      Map<Integer, Map<String, Integer>> shapes = new HashMap<>();
      boolean[] changed = {false};
      java.util.function.IntConsumer escape =
          site -> {
            if (!escaped.get(site)) {
              escaped.set(site);
              changed[0] = true;
            }
          };
      for (int pc = start; pc < end; pc++) {
        if (!flow.reached(pc)) break;
        var i = body.ops.get(pc);
        int a = i.left(), b = i.right(), d = i.dest();
        Integer source = alias.get(a);
        switch (i.op()) {
          case OBJECT -> {
            alias.remove(d);
            if (plain(i.data()) && !escaped.get(pc) && body.register(d)) {
              alias.put(d, pc);
              shapes.put(pc, new HashMap<>());
              kinds[pc] = V_OBJECT;
            }
            continue;
          }
          case MOVE -> {
            if (source != null) {
              alias.put(d, source);
              kinds[pc] = V_MOVE;
              continue;
            }
          }
          case DEFINE -> {
            Integer value = alias.get(b);
            if (source != null && i.data() instanceof String key) {
              if (value != null && value.equals(source)) escape.accept(source);
              else if (value != null) {
                shapes.get(source).put(key, value);
                kinds[pc] = V_NESTED_DEFINE;
                continue;
              } else {
                shapes.get(source).put(key, -1);
                kinds[pc] = V_FIELD_DEFINE;
                if (assign) fields[pc] = pseudo.computeIfAbsent(source + "/" + key, k -> next());
                continue;
              }
            }
          }
          case PROPERTY -> {
            if (source != null
                && b == 0
                && i.data() instanceof String key
                && shapes.get(source).get(key) instanceof Integer found) {
              if (found >= 0) {
                alias.put(d, found);
                kinds[pc] = V_NESTED_READ;
              } else {
                alias.remove(d);
                kinds[pc] = V_FIELD_READ;
                if (assign) fields[pc] = pseudo.get(source + "/" + key);
              }
              continue;
            }
          }
          default -> {}
        }
        // Anything else that sees one of these objects needs it built.
        Handling handling = flow.handling(pc);
        BitSet seen =
            switch (handling) {
              case HELPER -> body.reads(pc);
              case NATIVE -> body.nativeReads(pc);
              case EXIT -> {
                var all = new BitSet();
                all.set(0, body.registers);
                yield all;
              }
            };
        int[] st = flow.state(pc);
        boolean frame =
            handling == Handling.HELPER
                    && (CHILD.contains(i.op()) || i.op() == Op.YIELD || flow.speculated(pc, st))
                || handling == Handling.NATIVE && flow.speculated(pc, st);
        if (frame && pc + 1 <= n) seen.or(flow.live(pc + 1));
        for (int to : flow.successors(pc)) if (to != pc + 1) seen.or(flow.live(to));
        if (flow.guards(pc) != null) for (int to : flow.guards(pc)) seen.or(flow.live(to));
        for (var entry : alias.entrySet())
          if (seen.get(entry.getKey())) escape.accept(entry.getValue());
        BitSet written = handling == Handling.NATIVE ? body.nativeWrites(pc) : body.writes(pc);
        written.stream().forEach(alias::remove);
      }
      if (end <= n && end > start && flow.reached(end - 1))
        for (var entry : alias.entrySet())
          if (flow.live(end).get(entry.getKey())) escape.accept(entry.getValue());
      return changed[0];
    }

    private int next() {
      return body.registers + pseudoCount++;
    }
  }
}
