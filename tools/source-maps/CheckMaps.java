import ie.gaus.rocksteady.ExecutionMode;
import ie.gaus.rocksteady.JsException;
import ie.gaus.rocksteady.JsFrame;
import ie.gaus.rocksteady.ModuleResolver;
import ie.gaus.rocksteady.Realm;
import ie.gaus.rocksteady.SourceMaps;
import java.nio.file.Files;
import java.nio.file.Path;

/** Check positions from real bundlers against an independent source map reader. */
public class CheckMaps {
  public static void main(String[] args) throws Exception {
    Path root = Path.of(args[0]).toRealPath();
    var files = ModuleResolver.builder().directory(root).build();
    var maps = new SourceMaps(files);
    var modules = ModuleResolver.builder().directory(root).sourceMaps(maps).build();
    var inputs = Files.readAllLines(root.resolve("locations.tsv"));
    for (var mode : ExecutionMode.values()) {
      for (String line : inputs) {
        String[] fields = line.split("\t");
        String script = fields[0], side = fields[1], type = fields[2];
        var realm =
            Realm.builder().modules(modules).execution(mode).commonJS().captureStack().build();
        try {
          var loaded = realm.requireMain(script);
          var main = realm.entryPoint(loaded, "main");
          realm.await(main.call(side, type));
          throw new AssertionError("Missing failure for " + line);
        } catch (JsException e) {
          switch (type) {
            case "syntax" -> {
              if (e.kind() != JsException.Kind.SYNTAX_ERROR) throw e;
            }
            case "reject" -> {
              if (!e.detail().equals("reject-" + side)) throw e;
            }
            case "runtime" -> {
              if (!e.hasThrownValue() || !("runtime-" + side).equals(e.thrownValue())) throw e;
            }
            default -> throw new AssertionError(type);
          }
          if (e.frames().isEmpty()) throw new AssertionError(line, e);
          check(e.frames().getFirst(), script, fields[3], fields[4], line);
          check(maps.original(e.frames()).getFirst(), fields[5], fields[6], fields[7], line);
        }
      }
      System.out.println(mode + " verified " + inputs.size() + " generated and original locations");
    }
  }

  private static void check(JsFrame frame, String name, String line, String column, String input) {
    if (!frame.source().replace('\\', '/').endsWith("/" + name)
        || frame.line() != Integer.parseInt(line)
        || frame.column() != Integer.parseInt(column)) {
      throw new AssertionError(input + " got " + frame);
    }
  }
}
