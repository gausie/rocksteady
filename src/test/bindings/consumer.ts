import { Line, current, discount, echo, lookup, pass } from "catalog";
import { Amount, amount } from "Host";

const order: Line = echo(new Line("tea", 3)).add(2);
order.quantity = current().quantity + 5;
const result: number = discount(lookup(order.sku, order.quantity), true);
const price: number = lookup(Line.empty().sku);
const cleared: void = order.reset();
const value: number = amount().value;

// @ts-expect-error Only a host can create this native record.
new Amount();

// @ts-expect-error A getter without a setter is read-only.
order.sku = "milk";
// @ts-expect-error There is no three-argument overload.
lookup("milk", 2, false);
// @ts-expect-error A strict integer conversion needs a numeric input.
lookup("milk", "2");
// @ts-expect-error Java methods without an export are invisible.
order.hidden();
// @ts-expect-error Java Object returns an unknown guest value.
const unchecked: number = pass(price);
// @ts-expect-error NativeContext does not consume a guest argument.
discount({}, 42, false);
