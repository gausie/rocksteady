package ie.gaus.rocksteady.internal.bytecode;

import static ie.gaus.rocksteady.internal.bytecode.CallProtocol.*;

import ie.gaus.rocksteady.internal.ir.Instructions.Code;
import ie.gaus.rocksteady.internal.runtime.CallGuards;
import java.lang.classfile.ClassFile;
import java.lang.classfile.CodeBuilder;
import java.lang.classfile.TypeKind;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.DirectMethodHandleDesc;
import java.lang.constant.DynamicCallSiteDesc;
import java.lang.constant.DynamicConstantDesc;
import java.lang.constant.MethodHandleDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.invoke.CallSite;
import java.lang.invoke.ConstantCallSite;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.MutableCallSite;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The linked callees of a frameless call site as one method. For each callee it has a test, the
 * step of the call and the call of its entry. Else it runs the rest of the site. A chain of
 * guardWithTest handles does the same, but C2 then inlines about 600 bytes of method handle code
 * for each callee into each caller. This method gives C2 the tests and one call. It has its own
 * branch profile, as the guards had. The rest of the site is a call that C2 does not inline,
 * because the callees that the site does not test are slow or rare.
 */
final class SiteDispatch {
  private SiteDispatch() {}

  /**
   * A callee that the method tests. The site stays valid while the target of valid is {@link
   * CompiledBody#LINKED}. The JIT folds that test, because the call site is a constant.
   *
   * <p>If direct is true, entry is the body's own entry and the method gives it the arguments of
   * the site as they are. Otherwise entry has the type of the site and adapts the arguments.
   */
  record Callee(
      Code body,
      MutableCallSite valid,
      OptimizedCode code,
      MethodHandle entry,
      boolean direct,
      boolean exact) {}

  private static final int DATA = 4;

  private static final ClassDesc REALM = BytecodeLinkage.REALM,
      GUARDS = desc(CallGuards.class),
      ACTIVATION = BytecodeLinkage.Optimized.ACTIVATION,
      CODE = desc(Code.class),
      SITE = desc(MutableCallSite.class),
      OPTIMIZED = BytecodeLinkage.Optimized.CODE,
      STEPS = BytecodeLinkage.Optimized.STEPS,
      DISPATCH = desc(SiteDispatch.class);
  private static final DirectMethodHandleDesc CONSTANT =
      MethodHandleDesc.ofMethod(
          DirectMethodHandleDesc.Kind.STATIC,
          DISPATCH,
          "constant",
          MethodTypeDesc.of(
              desc(CallSite.class),
              desc(MethodHandles.Lookup.class),
              ConstantDescs.CD_String,
              desc(MethodType.class),
              ConstantDescs.CD_int));
  private static final MethodTypeDesc LEAN =
      MethodTypeDesc.of(
          ConstantDescs.CD_boolean,
          CODE,
          ConstantDescs.CD_Object,
          REALM,
          ConstantDescs.CD_int,
          ConstantDescs.CD_int);
  private static final MethodTypeDesc STEP =
      MethodTypeDesc.of(ConstantDescs.CD_void, REALM, ACTIVATION, ConstantDescs.CD_int);

  private static ClassDesc desc(Class<?> type) {
    return type.describeConstable().orElseThrow();
  }

  /**
   * The site's target for these callees.
   *
   * @param type the type of the site
   * @param callees the callees, tested in this order
   * @param rest what the site does for any other callee
   * @return a handle of the site's type
   */
  static MethodHandle of(MethodType type, List<Callee> callees, MethodHandle rest) {
    var data = new ArrayList<Object>();
    for (var callee : callees) {
      data.add(callee.body());
      data.add(callee.valid());
      data.add(callee.code());
      data.add(callee.entry());
    }
    data.add(CompiledBody.LINKED);
    data.add(rest);
    var shape = new ArrayList<Object>();
    shape.add(type);
    for (var callee : callees) {
      shape.add(callee.entry().type());
      shape.add(callee.direct());
      shape.add(callee.exact());
    }
    byte[] bytes = SHAPES.get(shape);
    if (bytes == null) {
      bytes = bytes(type, callees);
      if (SHAPES.size() < TierPolicy.DISPATCH_SHAPES) SHAPES.put(shape, bytes);
    }
    try {
      var lookup = MethodHandles.lookup().defineHiddenClassWithClassData(bytes, data, true);
      return lookup.findStatic(lookup.lookupClass(), "dispatch", type);
    } catch (ReflectiveOperationException e) {
      throw new AssertionError(e);
    }
  }

  // The class of each shape of site: the type of the site and the kind of each callee. Sites of
  // one shape differ only in their class data, so they can share the bytes.
  private static final Map<List<Object>, byte[]> SHAPES = new ConcurrentHashMap<>();

  private static byte[] bytes(MethodType type, List<Callee> callees) {
    MethodTypeDesc desc = type.describeConstable().orElseThrow();
    ClassDesc self = ClassDesc.of(SiteDispatch.class.getPackageName(), "Dispatch");
    int rest = DATA * callees.size() + 1;
    return ClassFile.of()
        .build(
            self,
            c ->
                c.withFlags(ClassFile.ACC_FINAL | ClassFile.ACC_SUPER)
                    // Not final, so that the JIT does not inline the rest of the site.
                    .withField("rest", ConstantDescs.CD_MethodHandle, ClassFile.ACC_STATIC)
                    .withMethodBody(
                        ConstantDescs.CLASS_INIT_NAME,
                        ConstantDescs.MTD_void,
                        ClassFile.ACC_STATIC,
                        m -> {
                          data(m, rest, ConstantDescs.CD_MethodHandle);
                          m.putstatic(self, "rest", ConstantDescs.CD_MethodHandle).return_();
                        })
                    .withMethodBody(
                        "dispatch",
                        desc,
                        ClassFile.ACC_STATIC,
                        m -> body(m, self, type, desc, callees)));
  }

  // The bootstrap of the call of an entry. A constant call site lets C2 inline the entry with less
  // method handle code than an invokeExact of a constant handle.
  static CallSite constant(MethodHandles.Lookup lookup, String name, MethodType type, int index)
      throws IllegalAccessException {
    return new ConstantCallSite(
        MethodHandles.classDataAt(lookup, ConstantDescs.DEFAULT_NAME, MethodHandle.class, index));
  }

  /**
   * Tells if the site can give the entry its arguments as they are. This is true if the entry takes
   * the code after the prefix of the site, and then the same types and result as the site.
   *
   * @param site the type of the site
   * @param entry the type of the entry
   * @param prefix the number of parameters before the arguments
   * @return true if the dispatch method can call the entry directly
   */
  static boolean direct(MethodType site, MethodType entry, int prefix) {
    if (entry.parameterCount() != site.parameterCount() + 1
        || entry.returnType() != site.returnType()
        || entry.parameterType(prefix) != OptimizedCode.class) return false;
    for (int k = 1; k < site.parameterCount(); k++)
      if (site.parameterType(k) != entry.parameterType(k < prefix ? k : k + 1)) return false;
    return true;
  }

  private static void body(
      CodeBuilder m, ClassDesc self, MethodType type, MethodTypeDesc desc, List<Callee> callees) {
    int n = callees.size();
    for (int k = 0; k < n; k++) {
      var callee = callees.get(k);
      var next = m.newLabel();
      // The body still runs the linked code.
      data(m, DATA * k + 1, SITE)
          .invokevirtual(SITE, "getTarget", MethodTypeDesc.of(ConstantDescs.CD_MethodHandle));
      data(m, DATA * n, ConstantDescs.CD_MethodHandle).if_acmpne(next);
      // The callee is the linked body, its owner is the realm and the call nests.
      data(m, DATA * k, CODE);
      load(m, type, F_CALLEE);
      load(m, type, F_REALM);
      load(m, type, F_DEPTH);
      load(m, type, F_NESTING);
      m.invokestatic(GUARDS, "lean", LEAN).ifeq(next);
      m.aload(F_REALM).aload(F_CALLER).iload(F_PC);
      m.invokestatic(STEPS, callee.exact() ? "callStepExact" : "callStep", STEP);
      MethodTypeDesc entry = callee.entry().type().describeConstable().orElseThrow();
      if (callee.direct()) {
        // The callee runs one level deeper, as FramelessSite.next tells.
        load(m, type, 0);
        m.checkcast(entry.parameterType(0));
        for (int p = 1; p < F_DEPTH; p++) load(m, type, p);
        load(m, type, F_DEPTH).iconst_1().iadd();
        load(m, type, F_NESTING).iconst_1().iadd();
        load(m, type, F_RECEIVER);
        data(m, DATA * k + 2, OPTIMIZED);
        for (int p = PREFIX; p < type.parameterCount(); p++) load(m, type, p);
      } else for (int p = 0; p < type.parameterCount(); p++) load(m, type, p);
      m.invokedynamic(
          DynamicCallSiteDesc.of(CONSTANT, ConstantDescs.DEFAULT_NAME, entry, DATA * k + 3));
      m.return_(TypeKind.from(type.returnType()));
      m.labelBinding(next);
    }
    m.getstatic(self, "rest", ConstantDescs.CD_MethodHandle);
    for (int p = 0; p < type.parameterCount(); p++) load(m, type, p);
    m.invokevirtual(ConstantDescs.CD_MethodHandle, "invokeExact", desc);
    m.return_(TypeKind.from(type.returnType()));
  }

  private static CodeBuilder data(CodeBuilder m, int index, ClassDesc type) {
    return m.ldc(
        DynamicConstantDesc.ofNamed(
            ConstantDescs.BSM_CLASS_DATA_AT, ConstantDescs.DEFAULT_NAME, type, index));
  }

  private static CodeBuilder load(CodeBuilder m, MethodType type, int parameter) {
    int slot = 0;
    for (int p = 0; p < parameter; p++) slot += TypeKind.from(type.parameterType(p)).slotSize();
    return m.loadLocal(TypeKind.from(type.parameterType(parameter)), slot);
  }
}
