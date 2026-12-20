package ie.gaus.rocksteady.cli;

import ie.gaus.rocksteady.Engine;
import ie.gaus.rocksteady.JsException;
import java.nio.file.*;

public class Main {
  public static void main(String[] args) throws Exception {
    try {
      var realm = Engine.realm().captureStack().build();
      realm.export(
          "print",
          values -> {
            for (Object v : values) System.out.println(Engine.display(v));
            return Engine.UNDEFINED;
          });
      Object value =
          args.length == 0
              ? realm.run(
                  Engine.compile(
                      new String(
                          System.in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)))
              : realm.run(Path.of(args[0]));
      realm.drainJobs();
      if (value != Engine.UNDEFINED) System.out.println(Engine.display(value));
    } catch (JsException e) {
      System.err.println(e.getMessage());
      for (var frame : e.frames()) System.err.println("    at " + frame);
      System.exit(1);
    }
  }
}
