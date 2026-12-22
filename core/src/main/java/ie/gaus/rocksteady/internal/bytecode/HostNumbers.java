package ie.gaus.rocksteady.internal.bytecode;

import ie.gaus.rocksteady.internal.runtime.Functions.Closure;
import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import java.lang.classfile.ClassFile;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.DynamicConstantDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/**
 * A typed host entry as an object. The host has no call site of its own to hold the entry's handle
 * as a constant, so a handle called from the realm is an indirect call the JIT cannot see through.
 * Each entry gets a class with the handle as a constant instead: the realm's call is then a virtual
 * call, inlined while a host calls one or two functions and a table call after that.
 */
public abstract class HostNumbers {
  public abstract double call(Closure c, RuntimeRealm realm, double x, double y);

  private static final MethodType TYPE =
      MethodType.methodType(
          double.class, Closure.class, RuntimeRealm.class, double.class, double.class);

  // The same for every entry. Only the handle, which is the class's data, differs.
  private static final byte[] BYTES;

  static {
    ClassDesc parent = HostNumbers.class.describeConstable().orElseThrow();
    MethodTypeDesc type = TYPE.describeConstable().orElseThrow();
    BYTES =
        ClassFile.of()
            .build(
                ClassDesc.of(HostNumbers.class.getPackageName(), "HostEntry"),
                c ->
                    c.withFlags(ClassFile.ACC_FINAL | ClassFile.ACC_SUPER)
                        .withSuperclass(parent)
                        .withMethodBody(
                            ConstantDescs.INIT_NAME,
                            ConstantDescs.MTD_void,
                            0,
                            m ->
                                m.aload(0)
                                    .invokespecial(
                                        parent, ConstantDescs.INIT_NAME, ConstantDescs.MTD_void)
                                    .return_())
                        .withMethodBody(
                            "call",
                            type,
                            ClassFile.ACC_PUBLIC,
                            m ->
                                m.ldc(
                                        DynamicConstantDesc.ofNamed(
                                            ConstantDescs.BSM_CLASS_DATA,
                                            ConstantDescs.DEFAULT_NAME,
                                            ConstantDescs.CD_MethodHandle))
                                    .aload(1)
                                    .aload(2)
                                    .dload(3)
                                    .dload(5)
                                    .invokevirtual(
                                        ConstantDescs.CD_MethodHandle, "invokeExact", type)
                                    .dreturn()));
  }

  static HostNumbers of(MethodHandle entry) {
    try {
      var lookup =
          MethodHandles.lookup().defineHiddenClassWithClassData(BYTES, entry.asType(TYPE), true);
      return (HostNumbers)
          lookup.findConstructor(lookup.lookupClass(), MethodType.methodType(void.class)).invoke();
    } catch (RuntimeException | Error e) {
      throw e;
    } catch (Throwable e) {
      throw new AssertionError(e);
    }
  }
}
