/** Complete distribution. Use separately from the component modules. */
module org.rocksteady {
  exports rocksteady;
  exports rocksteady.nativeapi;

  uses rocksteady.internal.runtime.OptionalLibraries.LocaleFactory;
  uses rocksteady.internal.runtime.OptionalLibraries.DateFactory;

  provides rocksteady.internal.runtime.OptionalLibraries.LocaleFactory with
      rocksteady.internal.intl.Intl.Factory;
  provides rocksteady.internal.runtime.OptionalLibraries.DateFactory with
      rocksteady.internal.temporal.Temporal.Factory;
}
