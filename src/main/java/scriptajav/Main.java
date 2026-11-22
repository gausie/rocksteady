package scriptajav;

import java.nio.file.*;

public class Main {
  public static void main(String[] args) throws Exception {
    String source =
        args.length == 0
            ? new String(System.in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
            : Files.readString(Path.of(args[0]));
    try {
      var realm = new Engine.Realm();
      realm.export(
          "print",
          values -> {
            for (Object v : values) System.out.println(Engine.display(v));
            return Engine.UNDEFINED;
          });
      Object value = realm.run(Engine.compile(source));
      realm.drainJobs();
      if (value != Engine.UNDEFINED) System.out.println(Engine.display(value));
    } catch (Engine.Error e) {
      System.err.println(e.getMessage());
      System.exit(1);
    }
  }
}
