/** Complete distribution. Use separately from the component modules. */
module org.scriptajav {
  exports scriptajav;
  exports scriptajav.nativeapi;

  uses scriptajav.internal.runtime.OptionalLibraries.LocaleFactory;
  uses scriptajav.internal.runtime.OptionalLibraries.DateFactory;

  provides scriptajav.internal.runtime.OptionalLibraries.LocaleFactory
      with scriptajav.internal.intl.Intl.Factory;
  provides scriptajav.internal.runtime.OptionalLibraries.DateFactory
      with scriptajav.internal.temporal.Temporal.Factory;
}
