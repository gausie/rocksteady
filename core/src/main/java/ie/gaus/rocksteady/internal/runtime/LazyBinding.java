package ie.gaus.rocksteady.internal.runtime;

/// A global binding that a built-in fills on its first read.
///
/// @param init fills the binding
public record LazyBinding(Runnable init) {}
