package ie.gaus.rocksteady.internal.diagnostics;

import static org.assertj.core.api.Assertions.assertThat;

import ie.gaus.rocksteady.internal.runtime.RuntimeRealm;
import java.lang.classfile.ClassFile;
import java.lang.classfile.Opcode;
import java.lang.classfile.instruction.FieldInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.net.URI;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/// The engine reads the probe of a realm and calls [Probes] only in slow paths. These checks read
/// the class files of the engine and compare each method that does it with a list. Thus a hook in a
/// new place, for example a hot helper, needs a change of this list and a review.
final class ProbeSiteChecks {
  // The methods that can read RuntimeRealm.probe or call Probes, as "class#method".
  private static final Set<String> ALLOWED =
      Set.of(
          "ElementSites#readOther",
          "ElementSites#writeOther",
          "EvalScope#frame",
          "FramelessSite#miss",
          "Handover#adoptFrameless",
          "Handover#materialize",
          "Handover#observe",
          "ModuleLoader#link",
          "ObjectOps#deleteProperty",
          "PropertySites$ReadSite#remember",
          "PropertySites$WriteSite#remember",
          "ScriptRunner#evaluateCommand",
          "ScriptRunner#executeCommonJS",
          "ScriptRunner#run",
          "ScriptRunner#runScript",
          "Scopes#assign",
          "Scopes#cachedGet",
          "Scopes#delete",
          "Scopes#enter",
          "Scopes#fill",
          "Scopes#implicitGlobal",
          "Scopes#observed",
          "TierSupport#deoptimize",
          "TierSupport#exit");

  private static final String PROBES = "ie/gaus/rocksteady/internal/diagnostics/Probes";
  private static final String REALM = "ie/gaus/rocksteady/internal/runtime/RuntimeRealm";
  private static final String OWN_PACKAGE = "ie/gaus/rocksteady/internal/diagnostics/";

  private static Set<String> hooks() throws Exception {
    URI location = RuntimeRealm.class.getProtectionDomain().getCodeSource().getLocation().toURI();
    Path root = Path.of(location);
    var found = new TreeSet<String>();
    if (Files.isDirectory(root)) scan(root, found);
    else
      try (var jar = FileSystems.newFileSystem(root, Map.of())) {
        scan(jar.getPath("/"), found);
      }
    return found;
  }

  private static void scan(Path root, Set<String> found) throws Exception {
    try (var files = Files.walk(root)) {
      for (Path file : files.filter(f -> f.toString().endsWith(".class")).toList()) {
        var model = ClassFile.of().parse(Files.readAllBytes(file));
        String owner = model.thisClass().asInternalName();
        if (!owner.startsWith("ie/gaus/rocksteady/") || owner.startsWith(OWN_PACKAGE)) continue;
        for (var method : model.methods()) {
          var code = method.code();
          if (code.isEmpty()) continue;
          for (var element : code.get()) {
            boolean hook =
                element instanceof FieldInstruction f
                        && f.opcode() == Opcode.GETFIELD
                        && f.owner().asInternalName().equals(REALM)
                        && f.name().equalsString("probe")
                    || element instanceof InvokeInstruction i
                        && i.owner().asInternalName().equals(PROBES);
            if (hook)
              found.add(owner.substring(owner.lastIndexOf('/') + 1) + "#" + method.methodName());
          }
        }
      }
    }
  }

  @Test
  void hooksStayInTheirSlowPaths() throws Exception {
    assertThat(hooks()).containsExactlyInAnyOrderElementsOf(ALLOWED);
  }
}
