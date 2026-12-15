declare module "catalog" {
  export function lookup(sku: string): number;
  export function lookup(sku: string, count: number): number;
  export function current(): Line;
  export function echo(item: Line): Line;
  export function discount(price: number, member: boolean): number;
  export function pass(value: unknown): unknown;
  export class Line {
    constructor(sku: string, count: number);
    readonly sku: string;
    quantity: number;
    static empty(): Line;
    add(n: number): Line;
    reset(): void;
  }
}
