import ie.gaus.rocksteady.Engine;
import ie.gaus.rocksteady.Realm;
import java.util.Map;

class Embed {
  public static void main(String[] args) {
    var realm = new Realm();
    realm.function(
        "record",
        (context, values) -> {
          System.out.println(Engine.display(values.get(0)));
          return Engine.UNDEFINED;
        });
    var sources =
        Map.of(
            "prices", "export const price = n => n * 2;",
            "main",
                """
                import {price} from 'prices';
                export const total = [5, 7, 9].map(price).reduce((a,b) => a+b);
                Promise.resolve(total).then(record);
                """);
    var exports = realm.runModule("main", sources::get);
    if (!Double.valueOf(42).equals(exports.get("total"))) throw new AssertionError();
    realm.drainJobs();
  }
}
