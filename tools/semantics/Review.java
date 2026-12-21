import ie.gaus.rocksteady.Engine;
import ie.gaus.rocksteady.ModuleResolver;
import ie.gaus.rocksteady.Realm;
import java.nio.file.Files;
import java.nio.file.Path;

/** Execute both files using only Rocksteady's public embedding API. */
class Review {
  public static void main(String[] args) throws Exception {
    var root = Path.of(args[0]).toRealPath();
    var realm =
        Realm.builder()
            .modules(ModuleResolver.builder().directory(root).build())
            .onUnhandledRejection(
                reason -> {
                  throw new AssertionError(Engine.display(reason));
                })
            .build();
    realm.function(
        "recordResult",
        (context, values) -> {
          System.out.println(Engine.display(values.get(0)));
          return Engine.UNDEFINED;
        });
    realm.runCommand(Files.readString(root.resolve("script.js")), "script.js");
    realm.drainJobs();
    realm.runModule("entry.mjs");
    realm.drainJobs();
  }
}
