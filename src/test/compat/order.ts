interface Line { sku: string; units: number; price: number; }
type Basket = Line[];
const input: Basket = JSON.parse('[{"sku":"A","units":3,"price":100},{"sku":"B","units":1,"price":50}]');
function total(lines: Basket, discount: number = 0): number {
  const gross = lines.reduce((sum: number, line: Line) => sum + line.units * line.price, 0);
  return Math.round(gross * (1 - discount));
}
print(JSON.stringify({items: input.map(line => line.sku), cents: total(input, 0.1)}));
