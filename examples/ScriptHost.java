import ie.gaus.rocksteady.Engine;
import ie.gaus.rocksteady.ModuleCache;
import ie.gaus.rocksteady.ModuleResolver;
import ie.gaus.rocksteady.Realm;
import ie.gaus.rocksteady.nativeapi.NativeContext;
import ie.gaus.rocksteady.nativeapi.NativeModule;
import ie.gaus.rocksteady.nativeapi.NativeType;
import java.util.List;
import java.util.Map;

/** Share code and native definitions across invocations. Each request has fresh guest state. */
class ScriptHost {
  record Item(int price) {}

  private static final NativeContext.Key<List<Item>> CART = new NativeContext.Key<>();
  private static final NativeType<Item> ITEM =
      NativeType.<Item>builder("Item")
          .sealed()
          .property("price", (item, context, args) -> item.price())
          .build();
  private static final NativeModule SHOP =
      NativeModule.builder()
          .type(ITEM)
          .function(
              "forEachItem",
              1,
              (context, args) -> {
                Object visit = args.get(0);
                for (Item item : context.get(CART)) {
                  context.call(visit, context.wrap(ITEM, item));
                }
                return Engine.UNDEFINED;
              })
          .build();
  private static final ModuleCache CODE = new ModuleCache(16, 256 * 1024);
  private static final Map<String, String> FILES =
      Map.of(
          "cart.cjs",
          """
          const {forEachItem} = require('shop');
          exports.total = 0;
          exports.main = async function () {
            forEachItem(item => { this.total += item.price; });
            return this.total;
          };
          """);
  private static final ModuleResolver MODULES =
      ModuleResolver.builder().nativeModule("shop", SHOP).resolver(FILES::get).build();

  static Object run(List<Item> items) {
    var realm = Realm.builder().modules(MODULES).moduleCache(CODE).commonJS().build();
    realm.nativeContext().bind(CART, List.copyOf(items));
    var module = realm.requireMain("cart.cjs");
    var main = realm.entryPoint(module, "main");
    return realm.await(main.call());
  }

  public static void main(String[] args) {
    System.out.println(Engine.display(run(List.of(new Item(12), new Item(30)))));
    System.out.println(Engine.display(run(List.of(new Item(7)))));
  }
}
