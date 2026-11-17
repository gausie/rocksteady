function order(id, quantity) {
  const total = price(id) * quantity;
  if (total >= 100) return total * 0.9;
  return total;
}
order;
