type Amount = number;

function subtotal(price: Amount, quantity: number): Amount {
  return price * quantity;
}

function invoice(price: Amount, quantity: number): Amount {
  const total: Amount = subtotal(price, quantity);
  if (total >= 100) return total * 0.9;
  return total;
}

print(invoice(40, 3));
