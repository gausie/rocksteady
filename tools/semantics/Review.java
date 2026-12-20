import ie.gaus.rocksteady.Engine;
import ie.gaus.rocksteady.ModuleResolver;
import java.nio.file.Files;
import java.nio.file.Path;

/** Execute both files using only Rocksteady's public embedding API. */
class Review {
  public static void main(String[] args) throws Exception {
    var root = Path.of(args[0]).toRealPath();
    var realm =
        Engine.realm()
            .modules(ModuleResolver.builder().directory(root).build())
            .onUnhandledRejection(
                reason -> {
                  throw new AssertionError(Engine.display(reason));
                })
            .build();
    realm.export(
        "recordResult",
        values -> {
          System.out.println(Engine.display(values[0]));
          return Engine.UNDEFINED;
        });
    realm.evaluate(Files.readString(root.resolve("script.js")), "script.js");
    realm.drainJobs();
    realm.run("entry.mjs");
    realm.drainJobs();
  }
}
