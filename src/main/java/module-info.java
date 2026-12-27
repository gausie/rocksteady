/** Complete distribution. Use separately from the component modules. */
module ie.gaus.rocksteady {
  requires static jdk.jfr;

  exports ie.gaus.rocksteady;
  exports ie.gaus.rocksteady.nativeapi;

  uses ie.gaus.rocksteady.internal.runtime.OptionalLibraries.LocaleFactory;
  uses ie.gaus.rocksteady.internal.runtime.OptionalLibraries.DateFactory;

  provides ie.gaus.rocksteady.internal.runtime.OptionalLibraries.LocaleFactory with
      ie.gaus.rocksteady.internal.intl.Intl.Factory;
  provides ie.gaus.rocksteady.internal.runtime.OptionalLibraries.DateFactory with
      ie.gaus.rocksteady.internal.temporal.Temporal.Factory;
}
