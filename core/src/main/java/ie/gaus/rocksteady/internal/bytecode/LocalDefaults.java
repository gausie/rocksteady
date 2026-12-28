package ie.gaus.rocksteady.internal.bytecode;

import static java.lang.constant.ConstantDescs.CD_Object;

import java.lang.classfile.CodeBuilder;
import java.lang.classfile.CodeElement;
import java.lang.classfile.CodeTransform;
import java.lang.classfile.Instruction;
import java.lang.classfile.TypeKind;
import java.lang.classfile.instruction.StoreInstruction;
import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/// Gives each local that a method stores a value of its type before the code of the method.
///
/// The JVM keeps the stack map frames of a class in metaspace. A frame that has the same locals as
/// the frame before it takes one byte. A local that the code stores first in the middle of the
/// method makes the next frames full frames, which list all the locals. A large entry has many such
/// frames, and they took more bytes than its code. With a value in each local from the start, most
/// frames are the same. The JIT removes the stores, because the code writes each local before it
/// reads it.
final class LocalDefaults implements CodeTransform {
  // The first slot after the parameters.
  private final int first;
  // The type of each reference local, or null for Object. The frames then show that type.
  private final ClassDesc[] references;
  private final List<CodeElement> code = new ArrayList<>();
  // The kind of each local that the code stores, or VOID if it stores more than one kind.
  private final Map<Integer, TypeKind> stored = new TreeMap<>();

  /// @param first the first slot after the parameters
  /// @param references the type of each reference local, or null for Object
  LocalDefaults(int first, ClassDesc[] references) {
    this.first = first;
    this.references = references;
  }

  /// The first slot after the parameters of a static method of this type.
  static int first(MethodTypeDesc type) {
    int slots = 0;
    for (var p : type.parameterList()) slots += TypeKind.from(p).slotSize();
    return slots;
  }

  @Override
  public void accept(CodeBuilder b, CodeElement e) {
    code.add(e);
    if (e instanceof StoreInstruction s && s.slot() >= first)
      stored.merge(s.slot(), s.typeKind(), (x, y) -> x == y ? x : TypeKind.VOID);
  }

  @Override
  public void atEnd(CodeBuilder b) {
    int bytes = 0;
    for (var e : code) if (e instanceof Instruction i) bytes += i.sizeInBytes();
    // A small method has few frames, and the JIT inlines a callee only if its bytecode is small.
    if (bytes < TierPolicy.LOCAL_DEFAULTS) {
      code.forEach(b::with);
      return;
    }
    // One value of each type, copied to each local of that type.
    Map<Object, List<Integer>> groups = new LinkedHashMap<>();
    stored.forEach(
        (slot, kind) -> {
          if (kind == TypeKind.VOID) return;
          // The second slot of a long or a double that the code also uses alone.
          if (kind.slotSize() == 2 && stored.containsKey(slot + 1)) return;
          Object key = kind == TypeKind.REFERENCE ? type(slot) : kind;
          groups.computeIfAbsent(key, k -> new ArrayList<>()).add(slot);
        });
    groups.forEach(
        (key, slots) -> {
          TypeKind kind = key instanceof ClassDesc ? TypeKind.REFERENCE : (TypeKind) key;
          switch (kind) {
            case REFERENCE -> b.aconst_null().checkcast((ClassDesc) key);
            case LONG -> b.lconst_0();
            case FLOAT -> b.fconst_0();
            case DOUBLE -> b.dconst_0();
            default -> b.iconst_0();
          }
          for (int k = 0; k < slots.size(); k++) {
            if (k + 1 < slots.size()) {
              if (kind.slotSize() == 2) b.dup2();
              else b.dup();
            }
            b.storeLocal(kind, slots.get(k));
          }
        });
    code.forEach(b::with);
  }

  private ClassDesc type(int slot) {
    var type = slot < references.length ? references[slot] : null;
    return type != null ? type : CD_Object;
  }
}
