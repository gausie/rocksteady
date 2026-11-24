function subtotal(price, quantity) {
  return price * quantity;
}

function invoice(price, quantity) {
  const total = subtotal(price, quantity);
  if (total >= 100) return total * 0.9;
  return total;
}

print(invoice(40, 3));
