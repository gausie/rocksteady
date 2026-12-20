module ie.gaus.rocksteady.intl {
  requires transitive ie.gaus.rocksteady.core;
  requires ie.gaus.rocksteady.time;

  provides ie.gaus.rocksteady.internal.runtime.OptionalLibraries.LocaleFactory with
      ie.gaus.rocksteady.internal.intl.Intl.Factory;
}
