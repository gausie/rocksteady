package ie.gaus.rocksteady.internal.objects;

import ie.gaus.rocksteady.Engine;
import ie.gaus.rocksteady.internal.binary.TypedArray;
import ie.gaus.rocksteady.internal.builtins.JsProxy;
import ie.gaus.rocksteady.internal.diagnostics.Probes;
import ie.gaus.rocksteady.internal.modules.ModuleNamespace;
import ie.gaus.rocksteady.internal.objects.ObjectLiterals.Literal;
import ie.gaus.rocksteady.internal.regexp.RegExp;
import ie.gaus.rocksteady.internal.runtime.Activation;
import ie.gaus.rocksteady.internal.runtime.BindingCell;
import ie.gaus.rocksteady.internal.runtime.Frame;
import ie.gaus.rocksteady.internal.runtime.Functions.Builtin;
import ie.gaus.rocksteady.internal.runtime.Functions.Closure;
import ie.gaus.rocksteady.internal.runtime.HandoverStats;
import ie.gaus.rocksteady.internal.runtime.ObjectOps;
import ie.gaus.rocksteady.internal.runtime.Rope;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import ie.gaus.rocksteady.internal.runtime.Steps;
import ie.gaus.rocksteady.internal.runtime.Values;
import java.lang.invoke.*;
import java.util.*;

// Plain objects keep their own properties in shaped slots. A site remembers where its key is for a
// few receiver shapes. The key is in an own slot, or in a slot of a prototype that the shapes on
// the way prove. The per-site cache retains no object, property value or realm.
public final class PropertySites {
  private PropertySites() {}

  // What a site knows for one receiver shape. A shape fixes the own keys of an object, so shapes
  // alone prove where a key is along the prototypes, whatever the objects are. An entry holds
  // shapes and strings only. Code with different property names shares baseline classes, so an
  // entry names its key.
  private static final class Entry {
    final Shape shape;
    final String key;
    // The slot in the holder, or -1 if no object on the way has the key.
    final int slot;
    // The shapes of the prototypes after the receiver, up to the holder or to the end of the
    // chain. Null if the receiver has the key.
    final Shape[] chain;
    // The shape after an add, or null for a write to an existing slot.
    final Shape next;
    final Entry rest;
    // The shape of the first prototype if that object holds the key, else null. A method read
    // tests it without a walk.
    final Shape proto;

    Entry(Shape shape, String key, int slot, Shape[] chain, Shape next, Entry rest) {
      this.shape = shape;
      this.key = key;
      this.slot = slot;
      this.chain = chain;
      this.next = next;
      this.rest = rest;
      this.proto = chain != null && chain.length == 1 && slot >= 0 ? chain[0] : null;
    }

    // The object that holds the key, from the first object after the receiver. If no object has
    // the key, the result is END. Null if a shape on the way is different.
    Object holder(JsObject p) {
      JsObject last = null;
      for (Shape s : chain) {
        if (p == null || shapeOf(p) != s) return null;
        last = p;
        p = p.prototype;
      }
      return slot >= 0 ? last : p == null ? END : null;
    }

    // The value this entry finds, or MISS. Accessors and binding cells need the general path.
    // The walk starts at next, the first object after the receiver.
    Object read(JsObject next, Object[] own) {
      Object value;
      if (chain != null) {
        Object holder = holder(next);
        if (holder == null) return MISS;
        if (holder == END) return Engine.UNDEFINED;
        JsObject h = (JsObject) holder;
        value = h.slots != null ? h.slots[slot] : named(h).slots[slot];
      } else value = own[slot];
      return value instanceof PropertyAccessor || value instanceof BindingCell ? MISS : value;
    }

    // Whether an add with this entry still makes an own property. No prototype has the key, or
    // the first that has it has data that permits writes. The shapes prove the keys, but not the
    // attributes, so this reads them again.
    boolean adds(JsObject proto) {
      Object holder = holder(proto);
      if (holder == END) return true;
      if (holder == null) return false;
      JsObject h = (JsObject) holder;
      return writable(h, h.slots != null ? h.slots[slot] : named(h).slots[slot], key);
    }

    // adds for prototypes that keep their shapes in their own fields, as most do. It needs less
    // code than adds, so a site can copy it. False if it cannot tell.
    boolean addsFast(JsObject p) {
      JsObject last = null;
      for (Shape s : chain) {
        if (p == null || p.shape != s) return false;
        last = p;
        p = p.prototype;
      }
      return slot < 0 ? p == null : writable(last, last.slots[slot], key);
    }

    void apply(JsObject obj, Object value) {
      if (next == null) obj.setSlot(slot, value);
      else obj.append(next, value);
    }

    int size() {
      int n = 0;
      for (Entry e = this; e != null; e = e.rest) n++;
      return n;
    }

    boolean names(String other) {
      return key == other || key.equals(other);
    }

    // This entry in front of the others, without an older entry for the same shape and key.
    Entry before(Entry others) {
      Entry[] kept = new Entry[CachePolicy.SITE_ENTRIES - 1];
      int n = 0;
      for (Entry e = others; e != null && n < kept.length; e = e.rest)
        if (e.shape != shape || !e.names(key)) kept[n++] = e;
      Entry list = null;
      while (n > 0) {
        Entry e = kept[--n];
        list = new Entry(e.shape, e.key, e.slot, e.chain, e.next, list);
      }
      return new Entry(shape, key, slot, chain, next, list);
    }
  }

  private static final Object MISS = new Object(), END = new Object();

  // The entry in a table of entries by prototype for an object with this prototype, or null. An
  // entry is in the first free place from the place of its prototype, so the search stops at a
  // free place.
  private static Entry byPrototype(Entry[] table, JsObject proto) {
    Shape shape = proto == null ? null : shapeOf(proto);
    if (shape == null) return null;
    int k = slotFor(shape), mask = table.length - 1;
    for (int n = 0; n < table.length; n++) {
      Entry e = table[(k + n) & mask];
      if (e == null || e.chain[0] == shape) return e;
    }
    return null;
  }

  private static int slotFor(Shape prototype) {
    return System.identityHashCode(prototype) & (CachePolicy.SITE_PROTOTYPES - 1);
  }

  // Puts the entry in the first place from the place of its prototype that is free or has the
  // same prototype. In a full table, the entry replaces the one in the place of its prototype.
  private static void put(Entry[] table, Entry e) {
    int k = slotFor(e.chain[0]), mask = table.length - 1;
    for (int n = 0; n < table.length; n++) {
      Entry there = table[(k + n) & mask];
      if (there == null || there.chain[0] == e.chain[0]) {
        table[(k + n) & mask] = e;
        return;
      }
    }
    table[k] = e;
  }

  // The table of a site after it learns an entry. New objects of all constructors start with the
  // same shape, so the objects of a constructor that many classes share have one shape and many
  // prototypes. The list of entries keeps one entry for each shape and key, so the table keeps the
  // entries for the other prototypes. The site makes the table when an entry replaces one for a
  // different prototype.
  private static Entry[] withPrototype(Entry[] table, Entry entries, Entry learned) {
    if (learned.chain == null || learned.chain.length == 0) return table;
    if (table == null)
      for (Entry e = entries; e != null; e = e.rest)
        if (e.shape == learned.shape
            && e.names(learned.key)
            && e.chain != null
            && e.chain.length > 0
            && e.chain[0] != learned.chain[0]) {
          table = new Entry[CachePolicy.SITE_PROTOTYPES];
          put(table, e);
          break;
        }
    if (table != null) put(table, learned);
    return table;
  }

  // A function has attributes for some keys without flags, so only a plain object can skip the
  // attributes.
  private static boolean writable(JsObject holder, Object value, String key) {
    return plain(value)
        && (holder.flags == null
                && (holder.getClass() == JsObject.class || holder instanceof Literal)
            || holder.attributes(key).writable());
  }

  // The shape that proves which string keys an object on the way to a holder has, or null. The
  // root of a shape tells the kind of object, so a shape that matches an entry also proves the
  // kind. For an array, the shape proves the named keys, which excludes length and the indices.
  public static Shape shapeOf(JsObject p) {
    if (p.shape != null) return p.shape;
    Map<Object, Object> own = p.storage();
    if (own instanceof ShapedMap map) return map.shape;
    if (own instanceof ArrayMap elements && p.array && p.getClass() == JsObject.class)
      return elements.namedShape();
    return null;
  }

  // The shape of an object on the way to a holder for a site with this key. Null if the shape
  // cannot prove what the object has.
  private static Shape shapeOf(JsObject p, String key) {
    if (p.storage() instanceof ArrayMap && (key.equals("length") || JsObject.index(key) >= 0))
      return null;
    return shapeOf(p);
  }

  // The slots of an object whose shape an entry matched.
  private static ShapedMap named(JsObject holder) {
    return holder.storage() instanceof ShapedMap map ? map : ((ArrayMap) holder.storage()).named();
  }

  // A key that a function without its own property of that name gives in a special way.
  private static boolean special(JsObject obj, String key) {
    return (obj instanceof Closure || obj instanceof Builtin)
        && (key.equals("prototype") || key.equals("caller") || key.equals("arguments"))
        && !obj.ownHas(key);
  }

  // Objects whose reads are ordinary and whose own string keys a shape proves. A function needs
  // a test of special first.
  private static JsObject readable(Object receiver) {
    return receiver instanceof JsObject obj
            && (obj instanceof Literal
                || obj.getClass() == JsObject.class
                || obj instanceof RegExp
                || obj instanceof Closure
                || obj instanceof Builtin)
            && obj.shape != null
        ? obj
        : null;
  }

  // Ordinary objects whose own properties are plain data in shaped slots. Other kinds of
  // object can intercept reads and writes.
  private static JsObject shaped(Object receiver) {
    return receiver instanceof JsObject obj
            && (obj instanceof Literal || obj.getClass() == JsObject.class)
            && obj.shape != null
        ? obj
        : null;
  }

  // The elements of an ordinary array or of an arguments object, whose own data properties a read
  // can take as they are. A mapped index is a cell, which plain refuses.
  static ArrayMap elementsOf(JsObject obj) {
    return (obj.array && obj.getClass() == JsObject.class || obj instanceof ArgumentsObject)
            && obj.storage() instanceof ArrayMap elements
        ? elements
        : null;
  }

  static boolean plain(Object value) {
    return !(value instanceof PropertyAccessor || value instanceof BindingCell);
  }

  public static CallSite link(MethodHandles.Lookup ignored, String name, MethodType type)
      throws ReflectiveOperationException {
    var lookup = MethodHandles.lookup();
    SiteKind kind = SiteKind.of(name);
    int pc = SiteKind.pc(name);
    if (kind == SiteKind.ASSIGN) return new WriteSite(pc).link();
    if ((kind == SiteKind.NAMED || kind == SiteKind.METHOD) && !HandoverStats.ON)
      return new ReadSite(pc).link(kind == SiteKind.METHOD);
    // A site keeps its own entries, so each link binds a new site object.
    return new ConstantCallSite(
        switch (kind) {
          // Element sites whose key is a double.
          case PUT_INDEX -> lookup.findStatic(ElementSites.class, "write", type);
          case INDEX -> lookup.findStatic(ElementSites.class, "read", type);
          case ASSIGN_AT -> lookup.findStatic(WriteSite.class, "assignAt", type);
          case ASSIGN -> throw new AssertionError();
          case WRITE ->
              lookup.findVirtual(WriteSite.class, "write", type).bindTo(new WriteSite(pc));
          case READ -> lookup.findVirtual(ReadSite.class, "read", type).bindTo(new ReadSite(pc));
          // Reads from code that has no frame. The site keeps its own shape.
          case NAMED, METHOD, COMPUTED -> {
            String method =
                switch (kind) {
                  case COMPUTED -> "computed";
                  case METHOD -> "method";
                  default -> "named";
                };
            if (HandoverStats.ON) method += "Counted";
            yield lookup.findVirtual(ReadSite.class, method, type).bindTo(new ReadSite(pc));
          }
        });
  }

  // An assignment to an existing own data property that every attribute allows, or one that adds
  // a property to an ordinary object.
  private static final class WriteSite {
    private Entry entries;
    // The entries for adds by the shape of the first prototype, or null (see withPrototype).
    private Entry[] prototypes;
    // The misses of this site after it has all its entries, as in ReadSite.
    private int evictions;
    // The call site, its site method and the number of changes of the method, as in ReadSite.
    // The first entry selects the method, and each entry that the site learns after it can select
    // a different method. A race can select a method twice. Each method is correct for all
    // receivers, so that is harmless.
    private MutableCallSite site;
    private MethodHandle selected;
    private int selections;
    // The slot that the write entries of different shapes share, or -1. assignSlotted writes to
    // that slot. Acorn writes type and end to syntax nodes of many shapes that all keep each key
    // in the same slot.
    private int slotted = -1;
    // The pc in the name of the site. The diagnostic mode finds the instruction from it.
    private final int pc;

    WriteSite(int pc) {
      this.pc = pc;
    }

    // The assignment write makes without opPUT, on values in JVM locals, in a site that has not
    // learned an entry yet. False if it did nothing. C2 copies the method of a site into each
    // site. It compiles that method alone also, with the profile of all sites. Thus a site that
    // writes and a site that adds have different methods, and each method stays small enough to
    // copy. The entries that the site learns select the method.
    boolean assign(
        RuntimeRealm realm, Activation f, Object receiver, String key, Object value, int pc) {
      return store(realm, f, receiver, key, value, pc, false);
    }

    // Changes the site method for the entry that the site learned last, unless the site has
    // changed it too often. The first entry of the site is the one that assignSlot and assignAdd
    // test.
    private void select(Entry learned) {
      MutableCallSite s = site;
      MethodHandle wanted =
          learned.next != null ? Methods.ADD : slotted >= 0 ? Methods.SLOTTED : Methods.SLOT;
      if (s == null
          || selected == wanted
          || selected != Methods.ASSIGN && selections >= CachePolicy.SITE_SELECTIONS) return;
      if (selected != Methods.ASSIGN) selections++;
      selected = wanted;
      s.setTarget(wanted.bindTo(this));
    }

    // The site method for a write to an own slot that entries of different shapes share. The key
    // in that slot of the shape proves the slot. Only the shapes of plain objects and literals
    // have all their attributes in the flags.
    boolean assignSlotted(
        RuntimeRealm realm, Activation f, Object receiver, String key, Object value, int pc) {
      int slot = slotted;
      if (receiver instanceof JsObject obj
          && obj.flags == null
          && obj.shape instanceof Shape shape
          && shape.root == Shape.ROOT
          && shape.has(slot, key)
          && !realm.exact) {
        Object old = obj.slots[slot];
        if (!(old instanceof PropertyAccessor) && !(old instanceof BindingCell)) {
          if (RuntimeRealm.COUNTERS) realm.cacheHits++;
          obj.setSlot(slot, value);
          return true;
        }
      }
      return store(realm, f, receiver, key, value, pc, false);
    }

    // The site method for a write to an own slot. It tests only the first entry.
    boolean assignSlot(
        RuntimeRealm realm, Activation f, Object receiver, String key, Object value, int pc) {
      Entry e = entries;
      if (receiver instanceof JsObject obj
          && obj.flags == null
          && obj.shape == e.shape
          && e.key == key
          && e.next == null
          && !realm.exact) {
        Object old = obj.slots[e.slot];
        if (!(old instanceof PropertyAccessor) && !(old instanceof BindingCell)) {
          if (RuntimeRealm.COUNTERS) realm.cacheHits++;
          obj.setSlot(e.slot, value);
          return true;
        }
      }
      return store(realm, f, receiver, key, value, pc, false);
    }

    // The site method for an add, mostly to a new object in a constructor. It tests only the
    // first entry. An add that must copy the slots goes to store, because the copy needs much
    // code.
    boolean assignAdd(
        RuntimeRealm realm, Activation f, Object receiver, String key, Object value, int pc) {
      Entry e = entries;
      if (receiver instanceof JsObject obj
          && obj.flags == null
          && obj.shape == e.shape
          && e.key == key
          && e.next != null
          && !realm.exact
          && obj.extensible
          && e.addsFast(obj.prototype)
          && obj.appendInPlace(e.next, value)) {
        if (RuntimeRealm.COUNTERS) realm.cacheHits++;
        return true;
      }
      return store(realm, f, receiver, key, value, pc, false);
    }

    // The call site of this site. It starts at assign.
    CallSite link() {
      selected = Methods.ASSIGN;
      site = new MutableCallSite(selected.bindTo(this));
      return site;
    }

    // The site methods, found one time. Each link of a large program only binds them, which
    // keeps the start of the program fast.
    private static final class Methods {
      static final MethodHandle ASSIGN, SLOT, ADD, SLOTTED;

      static {
        var lookup = MethodHandles.lookup();
        var type =
            MethodType.methodType(
                boolean.class,
                RuntimeRealm.class,
                Activation.class,
                Object.class,
                String.class,
                Object.class,
                int.class);
        try {
          ASSIGN = lookup.findVirtual(WriteSite.class, "assign", type);
          SLOT = lookup.findVirtual(WriteSite.class, "assignSlot", type);
          ADD = lookup.findVirtual(WriteSite.class, "assignAdd", type);
          SLOTTED = lookup.findVirtual(WriteSite.class, "assignSlotted", type);
        } catch (ReflectiveOperationException e) {
          throw new ExceptionInInitializerError(e);
        }
      }
    }

    // An assignment that no entry can make.
    private static boolean assignOther(
        RuntimeRealm realm, Activation f, Object receiver, String key, Object value, int pc) {
      JsObject obj = shaped(receiver);
      if (obj == null)
        return receiver instanceof RegExp rx && lastIndex(realm, f, rx, key, value, pc);
      if (obj.flags != null || obj.shape.index(key) >= 0) return false;
      return add(realm, f, obj, key, value, pc, false);
    }

    // The write of an entry that applies to the receiver now, from the entries or learned now. A
    // learned entry is for a write to an own data property, or for an add. For an add, each
    // prototype on the way has a shape, and Entry.adds holds. Attributes are not in the shape, so
    // the site reads them again. The write takes its step first: the instruction step for a
    // framed write, or the step at pc for assign. False if the write did nothing. All cases are
    // in this one method, so that it is too large for C2 to copy into a site method.
    private boolean store(
        RuntimeRealm realm,
        Activation f,
        Object receiver,
        String key,
        Object value,
        int pc,
        boolean framed) {
      if (RuntimeRealm.COUNTERS && !framed) realm.writeSearches++;
      Entry e = null;
      if (receiver instanceof JsObject obj && obj.shape != null && obj.flags == null) {
        Shape shape = obj.shape;
        for (Entry c = entries; c != null; c = c.rest)
          if (c.shape == shape && c.names(key)) {
            if (c.next == null
                ? plain(obj.slots[c.slot])
                : obj.extensible && c.adds(obj.prototype)) {
              if (RuntimeRealm.COUNTERS) realm.cacheHits++;
              e = c;
            }
            break;
          }
        Entry[] table = prototypes;
        if (e == null && table != null) {
          Entry c = byPrototype(table, obj.prototype);
          if (c != null
              && c.shape == shape
              && c.names(key)
              && c.next != null
              && obj.extensible
              && c.adds(obj.prototype)) {
            if (RuntimeRealm.COUNTERS) realm.cacheHits++;
            e = c;
          }
        }
        if (e == null && shaped(receiver) != null) {
          int slot = shape.index(key);
          if (slot >= 0) {
            if (plain(obj.slots[slot])) e = remember(realm, shape, key, slot, null, null);
          } else if (obj.extensible) {
            Shape[] chain = new Shape[CachePolicy.PROTOTYPE_HOPS];
            int hops = 0;
            boolean allowed = true;
            for (JsObject p = obj.prototype; p != null; p = p.prototype) {
              if (hops == chain.length || p.shape == null) {
                allowed = false;
                break;
              }
              chain[hops++] = p.shape;
              slot = p.shape.index(key);
              if (slot >= 0) {
                allowed = writable(p, p.slots[slot], key);
                break;
              }
            }
            Shape next = allowed ? shape.with(key) : null;
            if (next != null)
              e = remember(realm, shape, key, slot, Arrays.copyOf(chain, hops), next);
          }
        }
      }
      if (e == null) return !framed && assignOther(realm, f, receiver, key, value, pc);
      if (framed) realm.next((Frame) f);
      else if (realm.exact && !Steps.payAt(realm, f, pc)) return false;
      e.apply((JsObject) receiver, value);
      return true;
    }

    // The entry for this write. A site that stops to learn entries uses it for this write only.
    private Entry remember(
        RuntimeRealm realm, Shape shape, String key, int slot, Shape[] chain, Shape next) {
      Entry e = new Entry(shape, key, slot, chain, next, null);
      if (evictions >= CachePolicy.SITE_EVICTIONS) return e;
      realm.cacheMisses++;
      if (realm.probe != null) Probes.propertyMiss(realm, this, pc, true, shape, key);
      if (entries != null && entries.size() == CachePolicy.SITE_ENTRIES) evictions++;
      prototypes = withPrototype(prototypes, entries, e);
      if (next == null && slotted < 0 && shape.root == Shape.ROOT)
        for (Entry c = entries; c != null; c = c.rest)
          if (c.next == null && c.slot == slot && c.shape != shape && c.names(key)) {
            slotted = slot;
            break;
          }
      e = e.before(entries);
      entries = e;
      select(e);
      return e;
    }

    // A regular expression keeps lastIndex as an own data property, which code that matches
    // from a position sets before each match.
    private static boolean lastIndex(
        RuntimeRealm realm, Activation f, RegExp rx, String key, Object value, int pc) {
      if (!key.equals("lastIndex")
          || !(rx.ownGet(key) instanceof Object old && plain(old))
          || !rx.attributes(key).writable()
          || realm.exact && !Steps.payAt(realm, f, pc)) return false;
      rx.ownPut(key, value);
      return true;
    }

    // The assignment to a computed key that write makes without opPUT. This is an element that an
    // ordinary array has or appends, or a string key of a shaped object. A computed key can change
    // on each run, so this keeps no cache. False if it did nothing.
    static boolean assignAt(
        RuntimeRealm realm, Activation f, Object receiver, Object raw, Object value, int pc) {
      if (raw instanceof Double n) return ElementSites.write(realm, f, receiver, n, value, pc);
      if (!(receiver instanceof JsObject obj) || obj.flags != null) return false;
      if (!(raw instanceof String key) || JsObject.index(key) >= 0) return false;
      if (shaped(receiver) == null) return false;
      int slot = obj.shape.index(key);
      if (slot < 0) return add(realm, f, obj, key, value, pc, false);
      if (!plain(obj.slots[slot])) return false;
      if (realm.exact && !Steps.payAt(realm, f, pc)) return false;
      obj.setSlot(slot, value);
      return true;
    }

    // A new own property, as opPUT adds it. opPUT adds it when no prototype has the key, or when
    // the first one that has it has a data property that permits writes. A setter or a read-only
    // value needs opPUT.
    private static boolean add(
        RuntimeRealm realm,
        Activation f,
        JsObject receiver,
        String key,
        Object value,
        int pc,
        boolean known) {
      if (!receiver.extensible) return false;
      for (JsObject proto = receiver.prototype; proto != null; proto = proto.prototype) {
        if (proto instanceof JsProxy
            || proto instanceof TypedArray
            || proto instanceof ModuleNamespace) return false;
        Object found = proto.ownGet(key);
        if (found == null && !proto.ownHas(key)) continue;
        if (!plain(found) || !proto.attributes(key).writable()) return false;
        break;
      }
      if (known && RuntimeRealm.COUNTERS) realm.cacheHits++;
      if (realm.exact && !Steps.payAt(realm, f, pc)) return false;
      receiver.ownPut(key, value);
      return true;
    }

    void write(RuntimeRealm realm, Frame f) {
      var i = f.code.instructions().get(f.pc);
      if (i.dest() == 0 && i.data() instanceof String key) {
        if (store(realm, f, f.regs[i.left()], key, f.regs[i.right()], f.pc, true)) return;
      }
      ObjectOps.opPUT(realm, f);
    }
  }

  // Gives the string of one character. Most characters need no new string.
  static String character(char ch) {
    return ch < 256 ? SmallKeys.characters[ch] : String.valueOf(ch);
  }

  private static final class SmallKeys {
    static final String[] characters = new String[256];

    static {
      for (int i = 0; i < 256; i++) {
        characters[i] = String.valueOf((char) i);
      }
    }
  }

  private static final class ReadSite {
    private Entry entries;
    // The entries by the shape of the first prototype, or null (see withPrototype).
    private Entry[] prototypes;
    // The first entry if it reads an own slot, else null. The first entry if it reads a slot of
    // the first prototype, else null. Only named and method read these. Their site has one
    // constant key, so a match of the shape alone proves the slot. Each field holds a whole
    // entry, so a thread that reads an old value still gets a correct entry.
    private Entry own, proto;
    // The first entry if it reads a slot of a prototype two or more steps away, else null. Only
    // deepMethod reads it.
    private Entry deep;
    // The slot that the own entries of different shapes share, or -1. The method slotNamed reads
    // it. Syntax trees have nodes of many shapes that all keep type in their first slot.
    private int slotted = -1;
    // The misses of this site after it has all its entries. At CachePolicy.SITE_EVICTIONS the
    // site stops to learn entries, because each new entry only removes an entry that the site
    // uses again soon. The count holds no realm data, so all realms can share it.
    private int evictions;
    // The pc in the name of the site. The diagnostic mode finds the instruction from it.
    private final int pc;
    // The call site of a named or method read, and its site method. C2 copies the site method into
    // each site, so each kind of receiver gets a small method of its own. The site selects the
    // method from the kind of receiver that it learns. A race can select a method twice. Each
    // method is correct for all receivers, so that is harmless.
    private MutableCallSite site;
    private MethodHandle selected;
    private int selections;

    ReadSite(int pc) {
      this.pc = pc;
    }

    // The call site of a named read, or of a method read if method is true.
    CallSite link(boolean method) {
      selected = method ? Methods.METHOD : Methods.NAMED;
      site = new MutableCallSite(selected.bindTo(this));
      return site;
    }

    // Changes the site method, unless the site has changed it too often.
    private void select(MethodHandle wanted) {
      MutableCallSite s = site;
      if (s == null || selected == wanted || selections >= CachePolicy.SITE_SELECTIONS) return;
      selections++;
      selected = wanted;
      s.setTarget(wanted.bindTo(this));
    }

    // The site methods, found one time. Each link of a large program only binds them. SEARCH is
    // find, for a site that sees ropes.
    private static final class Methods {
      static final MethodHandle NAMED, SLOT_NAMED, METHOD, STRING_METHOD, ARRAY_METHOD;
      static final MethodHandle STRING_LENGTH, ARRAY_LENGTH, SEARCH;
      static final MethodHandle DEEP_METHOD, SHARED_METHOD;

      static {
        var lookup = MethodHandles.lookup();
        var type =
            MethodType.methodType(
                Object.class,
                RuntimeRealm.class,
                Activation.class,
                Object.class,
                String.class,
                int.class);
        try {
          NAMED = lookup.findVirtual(ReadSite.class, "named", type);
          SLOT_NAMED = lookup.findVirtual(ReadSite.class, "slotNamed", type);
          METHOD = lookup.findVirtual(ReadSite.class, "method", type);
          STRING_METHOD = lookup.findVirtual(ReadSite.class, "stringMethod", type);
          ARRAY_METHOD = lookup.findVirtual(ReadSite.class, "arrayMethod", type);
          STRING_LENGTH = lookup.findVirtual(ReadSite.class, "stringLength", type);
          ARRAY_LENGTH = lookup.findVirtual(ReadSite.class, "arrayLength", type);
          SEARCH = lookup.findVirtual(ReadSite.class, "find", type);
          DEEP_METHOD = lookup.findVirtual(ReadSite.class, "deepMethod", type);
          SHARED_METHOD = lookup.findVirtual(ReadSite.class, "sharedMethod", type);
        } catch (ReflectiveOperationException e) {
          throw new ExceptionInInitializerError(e);
        }
      }
    }

    // The reads below are the ones read answers without opPROPERTY, on values in JVM locals.
    // They take the same step at the same pc, or answer DECLINED and do nothing.
    Object computed(RuntimeRealm realm, Activation f, Object receiver, Object raw, int pc) {
      if (raw instanceof Double n) return ElementSites.read(realm, f, receiver, n, pc);
      // An own data property of an ordinary object. Anything else needs opPROPERTY.
      if (raw instanceof String key
          && receiver instanceof JsObject obj
          && (obj.getClass() == JsObject.class || obj instanceof Literal)) {
        Object item = obj.ownGet(key);
        if (item != null && plain(item)) {
          if (realm.exact && !Steps.payAt(realm, f, pc)) return RuntimeRealm.DECLINED;
          return item;
        }
      }
      return RuntimeRealm.DECLINED;
    }

    Object methodCounted(RuntimeRealm realm, Activation f, Object receiver, String key, int pc) {
      Object value = method(realm, f, receiver, key, pc);
      if (value == RuntimeRealm.DECLINED) HandoverStats.count("read declined: " + kind(receiver));
      return value;
    }

    Object namedCounted(RuntimeRealm realm, Activation f, Object receiver, String key, int pc) {
      Object value = named(realm, f, receiver, key, pc);
      if (value == RuntimeRealm.DECLINED) HandoverStats.count("read declined: " + kind(receiver));
      return value;
    }

    Object computedCounted(RuntimeRealm realm, Activation f, Object receiver, Object raw, int pc) {
      Object value = computed(realm, f, receiver, raw, pc);
      if (value == RuntimeRealm.DECLINED)
        HandoverStats.count(
            "read declined at a computed key: "
                + kind(receiver)
                + "["
                + (raw == null ? "null" : raw.getClass().getSimpleName())
                + "]");
      return value;
    }

    private static String kind(Object receiver) {
      if (receiver instanceof JsObject obj)
        return obj.getClass().getSimpleName()
            + (obj.array ? " array" : "")
            + " "
            + (obj.storage() == null ? "Shape" : obj.storage().getClass().getSimpleName())
            + (shaped(obj) == null ? "" : " shaped");
      return receiver == null ? "null" : receiver.getClass().getSimpleName();
    }

    // A read the entries answer. C2 copies this method into each site, so it tests only the first
    // entry for an own slot. It uses the shape and slots that the receiver keeps in its fields. All
    // other reads, and all reads of a realm that pays each step, go to find in one call. find is
    // too large for C2 to copy, so each site gets only this test. A test of the prototypes here
    // made Box2D and RayTrace slower on the 4-core VM.
    Object named(RuntimeRealm realm, Activation f, Object receiver, String key, int pc) {
      Entry e = own;
      if (e != null && receiver instanceof JsObject obj && obj.shape == e.shape && !realm.exact) {
        Object value = obj.slots[e.slot];
        if (!(value instanceof PropertyAccessor || value instanceof BindingCell)) {
          if (RuntimeRealm.COUNTERS) realm.cacheHits++;
          return value;
        }
      }
      return find(realm, f, receiver, key, pc);
    }

    // The site method of a named read whose own entries have different shapes and the same slot.
    // The key in that slot of the shape proves the slot for all these shapes.
    Object slotNamed(RuntimeRealm realm, Activation f, Object receiver, String key, int pc) {
      int slot = slotted;
      if (receiver instanceof JsObject obj
          && obj.shape instanceof Shape shape
          && shape.has(slot, key)
          && !realm.exact) {
        Object value = obj.slots[slot];
        if (!(value instanceof PropertyAccessor || value instanceof BindingCell)) {
          if (RuntimeRealm.COUNTERS) realm.cacheHits++;
          return value;
        }
      }
      return find(realm, f, receiver, key, pc);
    }

    // A read whose value is the callee of a call on the same receiver. Such a read mostly finds
    // a method on the first prototype, so this tests only that case. C2 copies this method into
    // each site, and the JIT time of a body grows with that code. A call of named here gave
    // Esprima 25% more C2 time, so the other cases go to find.
    Object method(RuntimeRealm realm, Activation f, Object receiver, String key, int pc) {
      Entry e = proto;
      if (e != null && receiver instanceof JsObject obj && obj.shape == e.shape && !realm.exact) {
        JsObject next = obj.prototype;
        if (next != null && next.shape == e.proto) {
          Object value = next.slots[e.slot];
          if (!(value instanceof PropertyAccessor || value instanceof BindingCell)) {
            if (RuntimeRealm.COUNTERS) realm.cacheHits++;
            return value;
          }
        }
      }
      return find(realm, f, receiver, key, pc);
    }

    // The site method of a method read that finds its key two or more prototypes away, as an
    // inherited method of a class with a superclass does. The shapes of the objects on the way
    // prove the slot. Each object on the way must keep its shape in its own fields.
    Object deepMethod(RuntimeRealm realm, Activation f, Object receiver, String key, int pc) {
      Entry e = deep;
      if (e != null && receiver instanceof JsObject obj && obj.shape == e.shape && !realm.exact) {
        JsObject p = obj.prototype, holder = null;
        for (Shape s : e.chain) {
          if (p == null || p.shape != s) return find(realm, f, receiver, key, pc);
          holder = p;
          p = p.prototype;
        }
        Object value = holder.slots[e.slot];
        if (!(value instanceof PropertyAccessor || value instanceof BindingCell)) {
          if (RuntimeRealm.COUNTERS) realm.cacheHits++;
          return value;
        }
      }
      return find(realm, f, receiver, key, pc);
    }

    // The site method of a method read on objects of one shape with many prototypes, as a
    // constructor that many classes share makes. The table of entries by prototype gives the
    // slot in the first prototype.
    Object sharedMethod(RuntimeRealm realm, Activation f, Object receiver, String key, int pc) {
      Entry[] table = prototypes;
      if (table != null && receiver instanceof JsObject obj && !realm.exact) {
        JsObject next = obj.prototype;
        Shape p = next == null ? null : next.shape;
        if (p != null) {
          int k = slotFor(p), mask = table.length - 1;
          for (int n = 0; n < table.length; n++) {
            Entry e = table[(k + n) & mask];
            if (e == null) break;
            if (e.chain[0] != p) continue;
            if (e.shape == obj.shape && e.proto == p && e.key == key) {
              Object value = next.slots[e.slot];
              if (!(value instanceof PropertyAccessor || value instanceof BindingCell)) {
                if (RuntimeRealm.COUNTERS) realm.cacheHits++;
                return value;
              }
            }
            break;
          }
        }
      }
      return find(realm, f, receiver, key, pc);
    }

    // The site method of a method read on a string. The entry proves the key in a slot of
    // String.prototype, so a write to that slot or a new key there is visible here.
    Object stringMethod(RuntimeRealm realm, Activation f, Object receiver, String key, int pc) {
      Entry e = proto;
      if (e != null && e.shape == Shape.STRINGS && receiver instanceof String && !realm.exact) {
        JsObject next = realm.stringPrototype;
        if (next.shape == e.proto) {
          Object value = next.slots[e.slot];
          if (!(value instanceof PropertyAccessor || value instanceof BindingCell)) {
            if (RuntimeRealm.COUNTERS) realm.cacheHits++;
            return value;
          }
        }
      }
      return find(realm, f, receiver, key, pc);
    }

    // The site method of a method read on an array, mostly push or pop. The shape of the named
    // keys proves that the array does not have the key. Array.prototype is an array too, so the
    // shape of its named keys proves the slot.
    Object arrayMethod(RuntimeRealm realm, Activation f, Object receiver, String key, int pc) {
      Entry e = proto;
      if (e != null
          && receiver instanceof JsObject obj
          && obj.array
          && obj.getClass() == JsObject.class
          && obj.storage() instanceof ArrayMap elements
          && elements.namedShape() == e.shape
          && !realm.exact) {
        JsObject next = obj.prototype;
        if (next != null
            && next.array
            && next.getClass() == JsObject.class
            && next.storage() instanceof ArrayMap methods
            && methods.namedShape() == e.proto) {
          Object value = methods.named().slots[e.slot];
          if (!(value instanceof PropertyAccessor || value instanceof BindingCell)) {
            if (RuntimeRealm.COUNTERS) realm.cacheHits++;
            return value;
          }
        }
      }
      return find(realm, f, receiver, key, pc);
    }

    // The site method of a read of length on a string. The key of the site is length.
    Object stringLength(RuntimeRealm realm, Activation f, Object receiver, String key, int pc) {
      if (receiver instanceof String text && !realm.exact) return Values.boxedNumber(text.length());
      return find(realm, f, receiver, key, pc);
    }

    // The site method of a read of length on an ordinary array. The key of the site is length.
    Object arrayLength(RuntimeRealm realm, Activation f, Object receiver, String key, int pc) {
      if (receiver instanceof JsObject obj
          && obj.array
          && obj.getClass() == JsObject.class
          && obj.storage() instanceof ArrayMap elements
          && !realm.exact) {
        Object length = elements.length();
        if (length != null) return length;
      }
      return find(realm, f, receiver, key, pc);
    }

    // The value an entry gives for a string or an array receiver, or MISS. A string has no own
    // key that a site entry names, and the shape of an array proves its named keys.
    private Object cachedOther(RuntimeRealm realm, Object receiver, String key) {
      Shape shape;
      JsObject next;
      Object[] own = null;
      if (receiver instanceof String || receiver instanceof Rope) {
        shape = Shape.STRINGS;
        next = realm.stringPrototype;
      } else if (receiver instanceof JsObject obj
          && obj.array
          && obj.getClass() == JsObject.class
          && obj.storage() instanceof ArrayMap elements) {
        shape = elements.namedShape();
        own = elements.named() == null ? null : elements.named().slots;
        next = obj.prototype;
      } else return MISS;
      for (Entry e = entries; e != null; e = e.rest)
        if (e.shape == shape && e.names(key)) return e.read(next, own);
      return MISS;
    }

    // What opPROPERTY finds, or DECLINED if the search for it could run anything. The entries
    // answer first. Else a receiver gets an entry if a shape proves its own keys and each object on
    // the way to the holder is shaped. In a realm that pays each step, it takes the step at pc. A
    // negative pc takes no step. The payment is in this method and not in a small one around it,
    // because C2 copies a small method into each site that calls it.
    private Object find(RuntimeRealm realm, Activation f, Object receiver, String key, int pc) {
      if (RuntimeRealm.COUNTERS && pc >= 0) realm.siteSearches++;
      // A rope fails the test of each site method. The receiver of a loop is often the same rope,
      // and C2 then makes a copy of the loop for each result of such a test. PdfJS made a loop on
      // a rope 4 times, which doubled its compile time. Thus the site calls the search at once.
      boolean rope = receiver instanceof Rope;
      if (rope && pc >= 0) select(Methods.SEARCH);
      Object hit;
      if (receiver instanceof JsObject obj && obj.shape != null) {
        hit = MISS;
        Shape own = obj.shape;
        for (Entry e = entries; e != null; e = e.rest)
          if (e.shape == own && e.names(key)) {
            hit = e.read(obj.prototype, obj.slots);
            if (e.chain == null && hit != MISS) own(e);
            break;
          }
        Entry[] table = prototypes;
        if (hit == MISS && table != null) {
          Entry e = byPrototype(table, obj.prototype);
          if (e != null && e.shape == own && e.names(key)) hit = e.read(obj.prototype, obj.slots);
        }
      } else hit = cachedOther(realm, receiver, key);
      if (hit != MISS) {
        if (RuntimeRealm.COUNTERS) realm.cacheHits++;
        return paid(realm, f, pc, hit);
      }
      if (receiver instanceof JsObject obj && obj.array && obj.getClass() == JsObject.class) {
        Object item = obj.ownGet(key);
        if (item != null && plain(item)) {
          if (pc >= 0 && "length".equals(key)) select(Methods.ARRAY_LENGTH);
          return paid(realm, f, pc, item);
        }
      }
      if (receiver instanceof CharSequence text
          && (text instanceof String || text instanceof Rope)
          && "length".equals(key)) {
        if (pc >= 0 && text instanceof String) select(Methods.STRING_LENGTH);
        return paid(realm, f, pc, Values.boxedNumber(text.length()));
      }
      // The shape that proves the own keys of the receiver, for an entry. Null if none does.
      Shape shape = null;
      // The first object to search. For a receiver with a shape, the receiver lacks the key, so
      // the search starts at its prototype.
      JsObject start;
      JsObject map = readable(receiver);
      if (map != null) {
        JsObject obj = map;
        // A function without its own prototype, caller or arguments property needs opPROPERTY,
        // which makes the prototype object or gives the legacy values.
        if (special(obj, key)) return RuntimeRealm.DECLINED;
        int slot = map.shape.index(key);
        if (slot >= 0) {
          Object value = map.slots[slot];
          if (!plain(value)) return RuntimeRealm.DECLINED;
          if (learns()) remember(realm, map.shape, key, slot, null, false);
          return paid(realm, f, pc, value);
        }
        shape = map.shape;
        start = obj.prototype;
      } else if (receiver instanceof String || receiver instanceof Rope) {
        // A method of a string comes from String.prototype, as opPROPERTY finds it, after the
        // realm has installed the string built-ins. An index key needs opPROPERTY.
        if (!realm.stringsReady || JsObject.index(key) >= 0) return RuntimeRealm.DECLINED;
        shape = Shape.STRINGS;
        start = realm.stringPrototype;
      } else if (receiver instanceof JsObject object
          && (object.getClass() == JsObject.class
              || object instanceof Literal
              || object instanceof RegExp
              || object instanceof Closure
              || object instanceof Builtin)) {
        if (special(object, key)) return RuntimeRealm.DECLINED;
        start = object;
        // The shape of the named keys proves that the array does not have the key, because the
        // check above found no own data property.
        if (object.array
            && object.getClass() == JsObject.class
            && shapeOf(object, key) instanceof Shape named
            && !object.ownHas(key)) {
          shape = named;
          start = object.prototype;
        }
      } else if (receiver instanceof ArgumentsObject arguments) {
        // Only its own data properties. A mapped index is a cell, which plain refuses.
        Object item = arguments.ownGet(key);
        return paid(realm, f, pc, item == null || !plain(item) ? RuntimeRealm.DECLINED : item);
      } else if (receiver instanceof TypedArray typed
          && key.equals("length")
          && ElementSites.typedLength(typed) instanceof Double length) {
        return paid(realm, f, pc, length);
      } else return RuntimeRealm.DECLINED;
      // What opPROPERTY finds along the prototypes, unless the search for it could run anything.
      Shape[] chain = shape != null && learns() ? new Shape[CachePolicy.PROTOTYPE_HOPS] : null;
      int hops = 0, slot = -1;
      Object found = Engine.UNDEFINED;
      for (JsObject current = start; current != null; current = current.prototype) {
        if (current instanceof ModuleNamespace
            || current instanceof TypedArray
            || current instanceof JsProxy) return RuntimeRealm.DECLINED;
        if (current != receiver && special(current, key)) return RuntimeRealm.DECLINED;
        if (chain != null)
          if (hops < chain.length && shapeOf(current, key) instanceof Shape s) chain[hops++] = s;
          else chain = null;
        Object value = current.ownGet(key);
        if (value == null && !current.ownHas(key)) continue;
        if (!plain(value)) return RuntimeRealm.DECLINED;
        found = value;
        if (chain != null) slot = chain[hops - 1].index(key);
        break;
      }
      if (chain != null) remember(realm, shape, key, slot, Arrays.copyOf(chain, hops), rope);
      return paid(realm, f, pc, found);
    }

    // The value that find gives, after the step at pc. DECLINED if the step budget refuses it.
    private static Object paid(RuntimeRealm realm, Activation f, int pc, Object value) {
      return value == RuntimeRealm.DECLINED || pc < 0 || !realm.exact || Steps.payAt(realm, f, pc)
          ? value
          : RuntimeRealm.DECLINED;
    }

    // Whether objects of this shape keep it in their own fields, as deepMethod and sharedMethod
    // need. Strings and arrays do not.
    private static boolean plainRoot(Shape shape) {
      return shape != Shape.STRINGS && shape.root != Shape.ARRAYS;
    }

    // Whether a miss can add an entry.
    private boolean learns() {
      return evictions < CachePolicy.SITE_EVICTIONS;
    }

    // Makes an own entry that hits the one that named tests. A site can learn a rare shape last,
    // and then named sent each read of the common shape to find. DeltaBlue reads direction, v1 and
    // v2 in this way. A site that reads two shapes in turn changes the field on each search.
    private void own(Entry e) {
      if (own != e) own = e;
    }

    // A rope keeps its site on the search, so it selects no method.
    private void remember(
        RuntimeRealm realm, Shape shape, String key, int slot, Shape[] chain, boolean rope) {
      realm.cacheMisses++;
      if (entries != null && entries.size() == CachePolicy.SITE_ENTRIES) evictions++;
      if (realm.probe != null) Probes.propertyMiss(realm, this, pc, false, shape, key);
      Entry e = new Entry(shape, key, slot, chain, null, null);
      prototypes = withPrototype(prototypes, entries, e);
      if (chain == null && slotted < 0)
        for (Entry c = entries; c != null; c = c.rest)
          if (c.chain == null && c.slot == slot && c.shape != shape && c.names(key)) {
            slotted = slot;
            break;
          }
      e = e.before(entries);
      entries = e;
      own = chain == null ? e : null;
      proto = e.proto != null ? e : null;
      deep = chain != null && chain.length > 1 && slot >= 0 && plainRoot(shape) ? e : null;
      // A named read can find a method on the first prototype too, for example a method that the
      // code passes as a value. Then the method of a method read suits it.
      if (rope) return;
      if (chain == null) select(slotted >= 0 ? Methods.SLOT_NAMED : Methods.NAMED);
      else if (e.proto != null)
        select(
            shape == Shape.STRINGS
                ? Methods.STRING_METHOD
                : shape.root == Shape.ARRAYS
                    ? Methods.ARRAY_METHOD
                    : prototypes != null && plainRoot(shape)
                        ? Methods.SHARED_METHOD
                        : Methods.METHOD);
      else if (deep != null) select(Methods.DEEP_METHOD);
    }

    void read(RuntimeRealm realm, Frame f) {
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
          if (receiver instanceof TypedArray typed && index < typed.count()) {
            realm.next(f);
            f.regs[i.dest()] = typed.readIndex(index);
            return;
          }
          if (receiver instanceof JsObject obj && elementsOf(obj) instanceof ArrayMap elements) {
            Object item = elements.at(index);
            if (item != null ? plain(item) : elements.present(index)) {
              realm.next(f);
              f.regs[i.dest()] = item;
              return;
            }
          }
          raw = Values.integerString(index);
        }
      }
      if (raw instanceof String key
          && receiver instanceof JsObject obj
          && (obj.array && obj.getClass() == JsObject.class
              || obj instanceof Literal && i.data() instanceof Integer)) {
        // Computed keys can alternate on every iteration. Do not fill a shape cache at each key
        // change. Missing properties and getters need the full lookup.
        Object item = obj.ownGet(key);
        if (item != null && !(item instanceof PropertyAccessor || item instanceof BindingCell)) {
          realm.next(f);
          f.regs[i.dest()] = item;
          return;
        }
      }
      if (receiver instanceof String text && "length".equals(i.data()) && i.right() == 0) {
        realm.next(f);
        f.regs[i.dest()] = Values.boxedNumber(text.length());
        return;
      }
      if (receiver instanceof TypedArray typed
          && "length".equals(i.data())
          && i.right() == 0
          && ElementSites.typedLength(typed) instanceof Double length) {
        realm.next(f);
        f.regs[i.dest()] = length;
        return;
      }
      if (i.data() instanceof String key && i.right() == 0) {
        Object value = find(realm, null, receiver, key, -1);
        if (value != RuntimeRealm.DECLINED) {
          realm.next(f);
          f.regs[i.dest()] = value;
          return;
        }
      }
      ObjectOps.opPROPERTY(realm, f);
    }
  }
}
