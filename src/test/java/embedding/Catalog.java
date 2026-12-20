package embedding;

import ie.gaus.rocksteady.bindings.*;
import ie.gaus.rocksteady.nativeapi.NativeContext;
import ie.gaus.rocksteady.nativeapi.NativeObject;

/** A small host API used by the compiler, distribution and runtime tests. */
@JsModule("catalog")
public final class Catalog {
  private final Item item = new Item("tea", 1);

  @JsFunction
  public double lookup(String sku) {
    return sku.equals("tea") ? 7 : 3;
  }

  @JsFunction("lookup")
  public double price(String sku, int count) {
    return lookup(sku) * count;
  }

  @JsFunction
  public Item current() {
    return item;
  }

  @JsStaticFunction
  public static Item echo(Item item) {
    return item;
  }

  @JsStaticFunction
  public static double discount(NativeContext ctx, double price, boolean member) {
    if (price < 0) throw ctx.typeError("negative price");
    return member ? price * 0.8 : price;
  }

  @JsStaticFunction
  public static Object pass(Object value) {
    return value;
  }

  public void hidden() {}

  @JsType("Line")
  public static final class Item extends NativeObject {
    private final String sku;
    private int count;

    @JsConstructor
    public Item(String sku, int count) {
      this.sku = sku;
      this.count = count;
    }

    @JsStaticFunction("empty")
    public static Item create() {
      return new Item("", 0);
    }

    @JsProperty
    public String sku() {
      return sku;
    }

    @JsProperty("quantity")
    public int count() {
      return count;
    }

    @JsProperty("quantity")
    public void setCount(int value) {
      count = value;
    }

    @JsFunction
    public Item add(int n) {
      count += n;
      return this;
    }

    @JsFunction
    public void reset() {
      count = 0;
    }

    public void hidden() {}
  }
}
