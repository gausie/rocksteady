package scriptajav.cli;

import java.nio.file.*;
import scriptajav.Engine;
import scriptajav.JsException;
import scriptajav.Realm;

public class Main {
  public static void main(String[] args) throws Exception {
    try {
      var realm = new Realm();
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
      System.exit(1);
    }
  }
}
