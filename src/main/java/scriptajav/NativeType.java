package scriptajav;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.lang.ref.Reference;
import java.lang.ref.WeakReference;
import java.util.*;
import scriptajav.Engine.*;
import scriptajav.NativeModule.*;

/** A host type is identified by this registration, independently of the Java class. */
public final class NativeType<T> {
  @FunctionalInterface
  public interface Method<T> {
    Object call(T receiver, Context context, Arguments arguments) throws Exception;
  }

  final String name;
  private final Factory<T> factory;
  private final int arity;
  private final Map<String, Member> statics;
  private final Map<String, Property<T>> properties;
  private final Map<String, Map<Integer, Method<T>>> methods;

  private record Property<T>(Method<T> getter, Method<T> setter) {}

  private NativeType(Builder<T> b) {
    name = b.name;
    factory = b.factory;
    arity = b.arity;
    statics = b.statics.snapshot();
    properties = Map.copyOf(b.properties);
    methods = new LinkedHashMap<>();
    b.methods.forEach((key, value) -> methods.put(key, Map.copyOf(value)));
  }

  public static <T> Builder<T> builder(String name) {
    return new Builder<>(name);
  }

  public static final class Builder<T> {
    private final String name;
    private Factory<T> factory;
    private int arity;
    private final NativeModule.Builder statics = NativeModule.builder();
    private final Map<String, Map<Integer, Method<T>>> methods = new LinkedHashMap<>();
    private final Map<String, Property<T>> properties = new LinkedHashMap<>();

    private Builder(String name) {
      this.name = Objects.requireNonNull(name);
    }

    /** Uses the same realm-local wrapper identity as {@link Context#wrap}. */
    public Builder<T> constructor(int arity, Factory<T> create) {
      if (factory != null || arity < 0) throw new IllegalArgumentException("Invalid constructor");
      Objects.requireNonNull(create);
      this.arity = arity;
      factory = create;
      return this;
    }

    public Builder<T> method(String name, int arity, Method<T> fn) {
      Objects.requireNonNull(fn);
      if (arity < 0
          || name.equals("constructor")
          || properties.containsKey(name)
          || methods.computeIfAbsent(name, k -> new HashMap<>()).putIfAbsent(arity, fn) != null)
        throw NativeModule.duplicate(name);
      return this;
    }

    public Builder<T> property(String name, Method<T> get) {
      return property(name, get, null);
    }

    public Builder<T> property(String name, Method<T> get, Method<T> set) {
      if (name.equals("constructor")
          || methods.containsKey(name)
          || properties.putIfAbsent(name, new Property<>(Objects.requireNonNull(get), set)) != null)
        throw NativeModule.duplicate(name);
      return this;
    }

    public Builder<T> staticFunction(String name, int arity, Function fn) {
      checkStatic(name);
      statics.function(name, arity, fn);
      return this;
    }

    public Builder<T> constant(String name, Object value) {
      checkStatic(name);
      statics.constant(name, value);
      return this;
    }

    private void checkStatic(String name) {
      if (Set.of("name", "prototype", "length").contains(name)) throw NativeModule.duplicate(name);
    }

    public NativeType<T> build() {
      return new NativeType<>(this);
    }
  }

  @FunctionalInterface
  public interface Factory<T> {
    T create(Context context, Arguments args) throws Exception;
  }

  /**
   * Optional base for frequently constructed Java values. Stores a weak link to a JS wrapper to
   * avoid hashing the value on construction. Identity, realm isolation and reachability are the
   * same as for any other Java value.
   */
  public abstract static class Payload {
    private static final VarHandle PRIMARY;

    static {
      try {
        PRIMARY =
            MethodHandles.lookup().findVarHandle(Payload.class, "primary", WeakReference.class);
      } catch (ReflectiveOperationException e) {
        throw new ExceptionInInitializerError(e);
      }
    }

    private transient volatile WeakReference<Wrapper> primary;

    protected Payload() {}
  }

  private abstract static class Binding<T> {
    final NativeType<T> type;
    final Obj prototype;

    Binding(NativeType<T> type, Obj prototype) {
      this.type = type;
      this.prototype = prototype;
    }
  }

  private static final class Wrapper extends Obj {
    final Binding<?> binding;
    final Object value;

    Wrapper(Binding<?> binding, Object value) {
      super(binding.prototype.owner, binding.prototype, EMPTY_PROPERTIES);
      this.binding = binding;
      this.value = value;
    }
  }

  @SuppressWarnings("unchecked")
  T unwrap(Context ctx, Object value) {
    if (value instanceof Wrapper w && w.owner == ctx.realm && w.binding.type == this)
      return (T) w.value;
    throw ctx.typeError("Expected " + name + " receiver");
  }

  // The index must have no strong path to either the wrapper or its Java payload,
  // including payloads which themselves reference JS objects.
  private static final class Entry extends WeakReference<Wrapper> {
    final int hash;

    Entry(Wrapper wrapper, int hash) {
      super(wrapper);
      this.hash = hash;
    }
  }

  // Each wrapper keeps its part of the identity index alive. Installed only has
  // weak references to these partitions. A burst of temporaries can therefore
  // lose its lookup storage even while a wrapper in another partition survives.
  private static final class Partition extends WeakReference<Index<?>> {
    int entries;

    Partition(Index<?> index) {
      super(index);
    }
  }

  private static final class Index<T> extends Binding<T> {
    private static final int MIN_CAPACITY = 16;
    private static final int MAX_INITIAL_CAPACITY = 2048;
    final Partition partition = new Partition(this);
    private Entry[] wrappers;
    private Entry recent;

    Index(NativeType<T> type, Obj prototype, Partition previous) {
      super(type, prototype);
      // Only the count survives GC. Leave room for the next burst without
      // repeatedly doubling and rehashing from the minimum on every collection.
      int seen = previous == null ? 0 : Math.min(previous.entries, MAX_INITIAL_CAPACITY / 8);
      wrappers = new Entry[Math.max(MIN_CAPACITY, Integer.highestOneBit(seen) * 8)];
    }

    Object wrap(Object host, int hash) {
      int mask = wrappers.length - 1;
      int i = hash & mask;
      // Keep probing past cleared entries. A colliding live key can follow one.
      for (; wrappers[i] != null; i = (i + 1) & mask) {
        Entry e = wrappers[i];
        if (e.hash != hash) continue;
        Wrapper live = e.get();
        if (live != null && live.value == host) return live;
      }
      Wrapper wrapper = new Wrapper(this, host);
      recent = new Entry(wrapper, hash);
      wrappers[i] = recent;
      if (++partition.entries >= wrappers.length / 2) compact();
      return wrapper;
    }

    // At a job checkpoint, only scan a partition if its last insertion has
    // already been collected. Ordinary wrapping also compacts at half capacity.
    void trim() {
      if (recent != null && recent.refersTo(null)) {
        recent = null;
        compact();
      }
    }

    private void compact() {
      int live = 0;
      for (Entry e : wrappers) if (e != null && !e.refersTo(null)) live++;
      // Restore a power-of-two table with at least half its slots free.
      int capacity = Math.max(MIN_CAPACITY, Integer.highestOneBit(live) * 4);
      Entry[] next = new Entry[capacity];
      partition.entries = 0;
      for (Entry e : wrappers) {
        if (e != null && !e.refersTo(null)) {
          int i = e.hash & (capacity - 1);
          while (next[i] != null) i = (i + 1) & (capacity - 1);
          next[i] = e;
          partition.entries++;
        }
      }
      wrappers = next;
    }
  }

  static final class Installed<T> extends Binding<T> {
    private static final int PARTITION_BITS = 8;
    final Builtin constructor;
    private Partition[] indexes;

    Installed(NativeType<T> type, Context ctx) {
      super(type, new Obj(ctx.realm, ctx.realm.objectPrototype));
      constructor =
          new Builtin(
              ctx.realm,
              type.name,
              type.arity,
              (self, args) -> {
                throw ctx.typeError("Use new " + type.name);
              });
      if (type.factory != null)
        constructor.construct =
            (TargetConstructor)
                (target, args) -> {
                  if (target != Engine.UNDEFINED && target != constructor)
                    throw ctx.typeError("Native type cannot be subclassed");
                  if (args.length != type.arity)
                    throw ctx.typeError("Invalid constructor arguments");
                  try {
                    return wrap(type.factory.create(ctx, new NativeModule.Arguments(ctx, args)));
                  } catch (Exception ex) {
                    throw NativeModule.translate(ex);
                  } finally {
                    Reference.reachabilityFence(args);
                  }
                };
      link(constructor, prototype, Attributes.FIXED);
      type.statics.forEach((name, member) -> fixed(constructor, name, member.create(ctx, name)));
      type.methods.forEach(
          (name, table) ->
              fixed(
                  prototype,
                  name,
                  new Builtin(
                      ctx.realm,
                      name,
                      Collections.min(table.keySet()),
                      (self, args) -> {
                        Method<T> body = table.get(args.length);
                        if (body == null) throw ctx.typeError("No overload for " + name);
                        return call(ctx, self, args, body);
                      })));
      type.properties.forEach(
          (name, property) ->
              fixed(
                  prototype,
                  name,
                  new Accessor(
                      new Builtin(
                          ctx.realm,
                          "get " + name,
                          0,
                          (self, args) -> call(ctx, self, args, property.getter)),
                      property.setter == null
                          ? null
                          : new Builtin(
                              ctx.realm,
                              "set " + name,
                              1,
                              (self, args) -> call(ctx, self, args, property.setter)))));
    }

    private Object call(Context ctx, Object self, Object[] args, Method<T> body) {
      T host = type.unwrap(ctx, self);
      try {
        return ctx.realm.importValue(body.call(host, ctx, new NativeModule.Arguments(ctx, args)));
      } catch (Exception ex) {
        throw NativeModule.translate(ex);
      } finally {
        // The callback may re-enter JS and rewrap the receiver after unwrapping it.
        Reference.reachabilityFence(self);
        Reference.reachabilityFence(args);
      }
    }

    Object wrap(T host) {
      if (host instanceof Payload payload) {
        WeakReference<Wrapper> ref = payload.primary;
        Wrapper live = ref == null ? null : ref.get();
        // A shallow Java clone may have copied the original's weak link.
        if (live != null && live.binding == this && live.value == host) return live;
        // Another realm can race to publish the first wrapper. Once we have an
        // index, a cleared primary might still have a live secondary here.
        if (ref == null || live == null && indexes == null) {
          Wrapper wrapper = new Wrapper(this, host);
          if (Payload.PRIMARY.compareAndSet(payload, ref, new WeakReference<>(wrapper)))
            return wrapper;
        }
      }
      return indexed(host);
    }

    private Object indexed(T host) {
      int hash = System.identityHashCode(Objects.requireNonNull(host));
      if (indexes == null) indexes = new Partition[1 << PARTITION_BITS];
      int slot = hash & (indexes.length - 1);
      Partition ref = indexes[slot];
      Index<?> index = ref == null ? null : ref.get();
      if (index == null) {
        index = new Index<>(type, prototype, ref);
        indexes[slot] = index.partition;
      }
      return index.wrap(host, hash >>> PARTITION_BITS);
    }

    void trim() {
      if (indexes == null) return;
      for (Partition ref : indexes) {
        Index<?> index = ref == null ? null : ref.get();
        if (index != null) index.trim();
      }
    }

    private static void fixed(Obj obj, String name, Object value) {
      define(obj, name, value, Attributes.FIXED);
    }
  }

  // Specialized engine objects already carry their payload. Register them
  // directly without a second wrapper or a host identity map.
  static void intrinsic(Obj namespace, String name, Builtin constructor, Obj prototype) {
    define(namespace, name, constructor, Attributes.METHOD);
    link(constructor, prototype, Attributes.METHOD);
  }

  private static void link(Builtin constructor, Obj prototype, Attributes attributes) {
    // Builtin already supplies the fixed prototype descriptor.
    constructor.properties.put("prototype", prototype);
    define(prototype, "constructor", constructor, attributes);
  }

  static void getter(Obj prototype, String name, NativeBody body) {
    define(
        prototype,
        name,
        new Accessor(new Builtin(prototype.owner, "get " + name, 0, body), null),
        Attributes.INFO);
  }

  static void define(Obj obj, Object key, Object value, Attributes attributes) {
    obj.properties.put(key, value);
    obj.setAttributes(key, attributes);
  }

  Installed<T> install(Context ctx) {
    return new Installed<>(this, ctx);
  }
}
