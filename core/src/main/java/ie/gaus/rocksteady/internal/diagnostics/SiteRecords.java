package ie.gaus.rocksteady.internal.diagnostics;

import ie.gaus.rocksteady.DiagnosticKind;
import ie.gaus.rocksteady.internal.bytecode.CompiledBody;
import ie.gaus.rocksteady.internal.ir.Instructions.Code;
import ie.gaus.rocksteady.internal.ir.Instructions.Instruction;
import ie.gaus.rocksteady.internal.ir.Instructions.Op;
import ie.gaus.rocksteady.internal.objects.CachePolicy;
import ie.gaus.rocksteady.internal.runtime.Limits;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/// The records of sites whose function a hook does not know. All functions that run a shared class
/// use the sites of that class. Thus the hook keeps the class and the pc that the site gives, and
/// the report finds the functions.
final class SiteRecords {
  private static final StackWalker WALKER =
      StackWalker.getInstance(
          Set.of(StackWalker.Option.SHOW_HIDDEN_FRAMES, StackWalker.Option.RETAIN_CLASS_REFERENCE));
  // The names of the classes of baseline and optimized code start with these.
  private static final String BASELINE = CompiledBody.class.getPackageName() + ".Body/",
      OPTIMIZED = CompiledBody.class.getPackageName() + ".Optimized/";

  // The shapes that a property site saw for one key, and its misses.
  private static final class Seen {
    final Set<Object> shapes = Collections.newSetFromMap(new IdentityHashMap<>());
    long misses;

    void add(Object shape, long misses) {
      if (shapes.size() < Limits.DIAGNOSTIC_SHAPES) shapes.add(shape);
      this.misses += misses;
    }
  }

  // A property site: its class, its pc and what it saw for each key. A baseline site serves each
  // body that shares its chunk, so it can see more than one key.
  private record PropertySite(Class<?> owner, int pc, boolean write, Map<String, Seen> keys) {}

  private final Map<Object, PropertySite> properties = new IdentityHashMap<>();

  // The classes of specialized code that failed guards removed, with their bodies.
  private final Map<Class<?>, Code> retired = new IdentityHashMap<>();

  /// Records a miss of a property site.
  void propertyMiss(Object site, int pc, boolean write, Object shape, String key) {
    var record = properties.get(site);
    if (record == null) {
      if (properties.size() >= Limits.DIAGNOSTIC_FINDINGS) return;
      record = new PropertySite(caller(), pc, write, new HashMap<>());
      properties.put(site, record);
    }
    record.keys().computeIfAbsent(key, k -> new Seen()).add(shape, 1);
  }

  /// Keeps the class of specialized code that a failed guard removes, for the sites in it.
  void retire(Code code, Class<?> owner) {
    if (owner != null && retired.size() < Limits.DIAGNOSTIC_FINDINGS) retired.put(owner, code);
  }

  // A finding of a site in optimized code that has no activation.
  private record Deferred(Class<?> owner, int pc, DiagnosticKind kind, String reason) {}

  private final Map<Deferred, long[]> deferred = new HashMap<>();

  /// Records a finding of a site in the code on the stack, at a pc of its optimized code.
  void deferred(int pc, DiagnosticKind kind, String reason, int shapes) {
    var key = new Deferred(caller(), pc, kind, reason);
    long[] seen = deferred.get(key);
    if (seen == null) {
      if (deferred.size() >= Limits.DIAGNOSTIC_FINDINGS) return;
      deferred.put(key, seen = new long[2]);
    }
    seen[0]++;
    seen[1] = Math.max(seen[1], shapes);
  }

  // The first class of baseline or optimized code on the stack, which holds the site that calls
  // the hook. Call sites and host entries have classes of their own, which this skips.
  private static Class<?> caller() {
    return WALKER.walk(
        frames ->
            frames
                .map(StackWalker.StackFrame::getDeclaringClass)
                .filter(
                    c ->
                        c.isHidden()
                            && (c.getName().startsWith(BASELINE)
                                || c.getName().startsWith(OPTIMIZED)))
                .findFirst()
                .orElse(null));
  }

  /// Takes a finding that the report gives.
  interface Sink {
    void add(Code code, DiagnosticKind kind, int pc, String reason, long count, int shapes);
  }

  /// A body and the pc of its first instruction in a class.
  record Start(Code code, int pc) {}

  // A property finding at one instruction of a body.
  private record Place(Code code, int pc, boolean write, String key) {}

  /// Gives the bodies that use each class of generated code, with the pc of the first instruction
  /// of the class in each body. The classes of specialized code that failed guards removed are also
  /// in the result.
  Map<Class<?>, List<Start>> starts(Iterable<Code> codes, boolean exact) {
    var starts = new IdentityHashMap<Class<?>, List<Start>>();
    for (Code code : codes)
      CompiledBody.owners(
          code,
          exact,
          (owner, pc) ->
              starts.computeIfAbsent(owner, k -> new ArrayList<>()).add(new Start(code, pc)));
    retired.forEach(
        (owner, code) ->
            starts.computeIfAbsent(owner, k -> new ArrayList<>()).add(new Start(code, 0)));
    return starts;
  }

  /// Gives the findings of the sites to the sink. A site whose function is not known goes to the
  /// sink with a null body.
  void report(Map<Class<?>, List<Start>> starts, Set<DiagnosticKind> kinds, Sink sink) {
    var places = new HashMap<Place, Seen>();
    var order = new ArrayList<Place>();
    for (var site : properties.values())
      site.keys()
          .forEach(
              (key, seen) -> {
                boolean found = false;
                for (Start start : starts.getOrDefault(site.owner(), List.of())) {
                  int pc = start.pc() + site.pc();
                  if (!reads(start.code(), pc, site.write(), key)) continue;
                  found = true;
                  merge(places, order, new Place(start.code(), pc, site.write(), key), seen);
                }
                if (!found) merge(places, order, new Place(null, -1, site.write(), key), seen);
              });
    deferred.forEach(
        (key, seen) -> {
          if (!kinds.contains(key.kind())) return;
          boolean found = false;
          for (Start start : starts.getOrDefault(key.owner(), List.of()))
            if (start.pc() == 0) {
              found = true;
              sink.add(start.code(), key.kind(), key.pc(), key.reason(), seen[0], (int) seen[1]);
            }
          if (!found) sink.add(null, key.kind(), -1, key.reason(), seen[0], (int) seen[1]);
        });
    for (Place place : order) {
      Seen seen = places.get(place);
      int shapes = seen.shapes.size();
      if (shapes < 2) continue;
      boolean many = shapes > CachePolicy.SITE_ENTRIES;
      var kind = many ? DiagnosticKind.MEGAMORPHIC_PROPERTY : DiagnosticKind.POLYMORPHIC_PROPERTY;
      if (!kinds.contains(kind)) continue;
      String reason =
          "the "
              + (place.write() ? "write" : "read")
              + " of "
              + place.key()
              + " saw "
              + (shapes == Limits.DIAGNOSTIC_SHAPES ? "at least " : "")
              + shapes
              + " shapes";
      if (many) reason += ", more than the " + CachePolicy.SITE_ENTRIES + " that a site keeps";
      sink.add(place.code(), kind, place.pc(), reason, seen.misses, shapes);
    }
  }

  private static void merge(Map<Place, Seen> places, List<Place> order, Place place, Seen seen) {
    var all = places.get(place);
    if (all == null) {
      places.put(place, all = new Seen());
      order.add(place);
    }
    for (Object shape : seen.shapes) all.add(shape, 0);
    all.misses += seen.misses;
  }

  // Whether the instruction at pc is a property access with the key. Bodies that share a baseline
  // chunk have the same ops but can have different keys.
  private static boolean reads(Code code, int pc, boolean write, String key) {
    List<Instruction> body = code.loweredInstructions();
    if (body == null || pc < 0 || pc >= body.size()) return false;
    Instruction i = body.get(pc);
    return i.op() == (write ? Op.PUT : Op.PROPERTY) && key.equals(i.data());
  }
}
