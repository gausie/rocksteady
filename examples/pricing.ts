interface Product {
  price: number;
  quantity: number;
}

function total(item: Product): number {
  const amount: number = item.price * item.quantity;
  return amount >= 100 ? amount * 0.9 : amount;
}

print(total({ price: 40, quantity: 3 }));
