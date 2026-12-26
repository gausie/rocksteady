package ie.gaus.rocksteady.internal.ir;

/// A decorator of a class or a class element. Both fields are registers. Receiver is -1 if the
/// decorator has no this value.
public record Decorator(int function, int receiver) {}
