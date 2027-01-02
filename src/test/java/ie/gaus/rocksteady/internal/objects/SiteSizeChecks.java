package ie.gaus.rocksteady.internal.objects;

import static org.assertj.core.api.Assertions.assertThat;

import ie.gaus.rocksteady.internal.runtime.Construction;
import ie.gaus.rocksteady.internal.runtime.Handover;
import ie.gaus.rocksteady.internal.runtime.Scopes;
import java.io.IOException;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.lang.classfile.MethodModel;
import org.junit.jupiter.api.Test;

/// C2 copies a small method into each hot call site and calls a large one. A property site must
/// copy only its hit test, so these checks read the sizes from the class files.
final class SiteSizeChecks {
  // The bytes of bytecode of a method, or 0 if the class has no method of that name.
  private static int size(Class<?> owner, String method) throws IOException {
    String file = owner.getName().substring(owner.getPackageName().length() + 1) + ".class";
    byte[] bytes;
    try (var in = owner.getResourceAsStream(file)) {
      bytes = in.readAllBytes();
    }
    for (MethodModel m : ClassFile.of().parse(bytes).methods())
      if (m.methodName().equalsString(method))
        return m.findAttribute(Attributes.code()).orElseThrow().codeLength();
    return 0;
  }

  private static Class<?> nested(String name) throws ClassNotFoundException {
    return Class.forName(PropertySites.class.getName() + "$" + name);
  }

  @Test
  void hitTestsAreCopied() throws Exception {
    assertThat(size(nested("ReadSite"), "named"))
        .isPositive()
        .isLessThanOrEqualTo(CachePolicy.INLINE_BYTES);
    assertThat(size(nested("ReadSite"), "method"))
        .isPositive()
        .isLessThanOrEqualTo(CachePolicy.INLINE_BYTES);
    assertThat(size(nested("ReadSite"), "computed"))
        .isPositive()
        .isLessThanOrEqualTo(CachePolicy.INLINE_BYTES);
    for (String method :
        new String[] {
          "slotNamed",
          "stringMethod",
          "arrayMethod",
          "stringLength",
          "arrayLength",
          "deepMethod",
          "sharedMethod"
        })
      assertThat(size(nested("ReadSite"), method))
          .as(method)
          .isPositive()
          .isLessThanOrEqualTo(CachePolicy.INLINE_BYTES);
    for (String method : new String[] {"assign", "assignSlot", "assignAdd", "assignSlotted"})
      assertThat(size(nested("WriteSite"), method))
          .as(method)
          .isPositive()
          .isLessThanOrEqualTo(CachePolicy.INLINE_BYTES);
  }

  @Test
  void otherCasesAreCalled() throws Exception {
    assertThat(size(nested("ReadSite"), "find")).isGreaterThan(CachePolicy.INLINE_BYTES);
    assertThat(size(nested("WriteSite"), "store")).isGreaterThan(CachePolicy.INLINE_BYTES);
  }

  // An element site copies only its test of an ordinary array.
  @Test
  void elementTestsAreCopied() throws Exception {
    assertThat(size(ElementSites.class, "read"))
        .isPositive()
        .isLessThanOrEqualTo(CachePolicy.INLINE_BYTES);
    assertThat(size(ElementSites.class, "write"))
        .isPositive()
        .isLessThanOrEqualTo(CachePolicy.INLINE_BYTES);
  }

  // A name cache copies its hit test.
  @Test
  void nameTestsAreCopied() throws Exception {
    for (String method : new String[] {"framedGet", "framelessGetCoarse", "cachedGet"})
      assertThat(size(Scopes.class, method))
          .as(method)
          .isPositive()
          .isLessThanOrEqualTo(CachePolicy.INLINE_BYTES);
  }

  // A frame handover runs at each call of a function that needs a frame, so C2 must copy it.
  @Test
  void handoverIsCopied() throws Exception {
    assertThat(size(Handover.class, "materialize"))
        .isPositive()
        .isLessThanOrEqualTo(CachePolicy.INLINE_BYTES);
  }

  // Each new object and each add in a constructor runs these, so C2 must copy them.
  @Test
  void constructionIsCopied() throws Exception {
    for (String method : new String[] {"begin", "finish"})
      assertThat(size(Construction.class, method))
          .as(method)
          .isPositive()
          .isLessThanOrEqualTo(CachePolicy.INLINE_BYTES);
    assertThat(size(ShapedMap.class, "appendInPlace"))
        .isPositive()
        .isLessThanOrEqualTo(CachePolicy.INLINE_BYTES);
    assertThat(size(JsObject.class, "appendInPlace"))
        .isPositive()
        .isLessThanOrEqualTo(CachePolicy.INLINE_BYTES);
    // C2 copies a method of at most 35 bytes (MaxInlineSize) into each caller, also into one that
    // is not hot. A write to a slot is in most property sites, so its common case must fit.
    assertThat(size(JsObject.class, "setSlot")).isPositive().isLessThanOrEqualTo(35);
    assertThat(size(JsObject.class, "ownPrototype"))
        .isPositive()
        .isLessThanOrEqualTo(CachePolicy.INLINE_BYTES);
  }
}
