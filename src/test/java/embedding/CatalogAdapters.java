package embedding;

import embedding.Catalog.Item;
import ie.gaus.rocksteady.Engine;
import ie.gaus.rocksteady.nativeapi.NativeModule;
import ie.gaus.rocksteady.nativeapi.NativeType;
import java.util.List;
import java.util.Objects;

/** One Java catalog registered three ways. Only the selected implementation initializes. */
final class CatalogAdapters {
  static NativeModule create(String mode, Catalog host) {
    return switch (mode) {
      case "Generated" -> CatalogBindings.create(host);
      case "Explicit" -> Explicit.create(host);
      case "Metadata" -> Metadata.create(host);
      default -> throw new IllegalArgumentException(mode);
    };
  }

  private static final class Explicit {
    private static final NativeType<Item> TYPE =
        NativeType.<Item>builder("Line")
            .constructor(2, (ctx, args) -> new Item(args.getString(0), args.getInt(1)))
            .staticFunction("empty", 0, (ctx, args) -> ctx.wrap(Explicit.TYPE, Item.create()))
            .method(
                "add", 1, (item, ctx, args) -> ctx.wrap(Explicit.TYPE, item.add(args.getInt(0))))
            .method(
                "reset",
                0,
                (item, ctx, args) -> {
                  item.reset();
                  return Engine.UNDEFINED;
                })
            .property("sku", (item, ctx, args) -> Objects.requireNonNull(item.sku()))
            .property(
                "quantity",
                (item, ctx, args) -> item.count(),
                (item, ctx, args) -> {
                  item.setCount(args.getInt(0));
                  return Engine.UNDEFINED;
                })
            .build();

    static NativeModule create(Catalog catalog) {
      Objects.requireNonNull(catalog);
      return NativeModule.builder()
          .type(TYPE)
          .function("lookup", 1, (ctx, args) -> catalog.lookup(args.getString(0)))
          .function("lookup", 2, (ctx, args) -> catalog.price(args.getString(0), args.getInt(1)))
          .function("current", 0, (ctx, args) -> ctx.wrap(TYPE, catalog.current()))
          .function("echo", 1, (ctx, args) -> ctx.wrap(TYPE, Catalog.echo(args.get(0, TYPE))))
          .function(
              "discount",
              2,
              (ctx, args) -> Catalog.discount(ctx, args.getDouble(0), args.getBoolean(1)))
          .function("pass", 1, (ctx, args) -> Catalog.pass(args.get(0)))
          .build();
    }
  }

  private static final class Metadata {
    private record Function(String name, int arity, NativeModule.Function body) {}

    private record Method(String name, int arity, NativeType.Method<Item> body) {}

    private record Property(
        String name, NativeType.Method<Item> getter, NativeType.Method<Item> setter) {}

    private static final NativeType<Item> TYPE = registerType();

    // A host schema enumerates the exported names and typed callbacks. Only registration
    // traverses these lists. Invocations see ordinary native functions and methods.
    private static NativeType<Item> registerType() {
      var statics = List.of(new Function("empty", 0, (ctx, args) -> ctx.wrap(TYPE, Item.create())));
      var methods =
          List.of(
              new Method("add", 1, (item, ctx, args) -> ctx.wrap(TYPE, item.add(args.getInt(0)))),
              new Method(
                  "reset",
                  0,
                  (item, ctx, args) -> {
                    item.reset();
                    return Engine.UNDEFINED;
                  }));
      var properties =
          List.of(
              new Property("sku", (item, ctx, args) -> Objects.requireNonNull(item.sku()), null),
              new Property(
                  "quantity",
                  (item, ctx, args) -> item.count(),
                  (item, ctx, args) -> {
                    item.setCount(args.getInt(0));
                    return Engine.UNDEFINED;
                  }));
      var builder =
          NativeType.<Item>builder("Line")
              .constructor(2, (ctx, args) -> new Item(args.getString(0), args.getInt(1)));
      for (var fn : statics) builder.staticFunction(fn.name, fn.arity, fn.body);
      for (var method : methods) builder.method(method.name, method.arity, method.body);
      for (var p : properties) builder.property(p.name, p.getter, p.setter);
      return builder.build();
    }

    static NativeModule create(Catalog catalog) {
      Objects.requireNonNull(catalog);
      var functions =
          List.of(
              new Function("lookup", 1, (ctx, args) -> catalog.lookup(args.getString(0))),
              new Function(
                  "lookup", 2, (ctx, args) -> catalog.price(args.getString(0), args.getInt(1))),
              new Function("current", 0, (ctx, args) -> ctx.wrap(TYPE, catalog.current())),
              new Function(
                  "echo", 1, (ctx, args) -> ctx.wrap(TYPE, Catalog.echo(args.get(0, TYPE)))),
              new Function(
                  "discount",
                  2,
                  (ctx, args) -> Catalog.discount(ctx, args.getDouble(0), args.getBoolean(1))),
              new Function("pass", 1, (ctx, args) -> Catalog.pass(args.get(0))));
      var builder = NativeModule.builder().type(TYPE);
      for (var fn : functions) builder.function(fn.name, fn.arity, fn.body);
      return builder.build();
    }
  }
}
