module ie.gaus.rocksteady.temporal {
  requires transitive ie.gaus.rocksteady.core;
  requires ie.gaus.rocksteady.time;

  provides ie.gaus.rocksteady.internal.runtime.OptionalLibraries.DateFactory with
      ie.gaus.rocksteady.internal.temporal.Temporal.Factory;
}
