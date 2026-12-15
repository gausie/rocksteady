module org.rocksteady.temporal {
  requires transitive org.rocksteady.core;
  requires org.rocksteady.time;

  provides rocksteady.internal.runtime.OptionalLibraries.DateFactory with
      rocksteady.internal.temporal.Temporal.Factory;
}
