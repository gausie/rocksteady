/** JavaScript execution and the native binding API. */
module ie.gaus.rocksteady.core {
  requires static jdk.jfr;

  exports ie.gaus.rocksteady;
  exports ie.gaus.rocksteady.nativeapi;
  exports ie.gaus.rocksteady.internal.runtime to
      ie.gaus.rocksteady.intl,
      ie.gaus.rocksteady.temporal;
  exports ie.gaus.rocksteady.internal.objects to
      ie.gaus.rocksteady.intl,
      ie.gaus.rocksteady.temporal;
  exports ie.gaus.rocksteady.internal.builtins to
      ie.gaus.rocksteady.intl,
      ie.gaus.rocksteady.temporal;

  uses ie.gaus.rocksteady.internal.runtime.OptionalLibraries.LocaleFactory;
  uses ie.gaus.rocksteady.internal.runtime.OptionalLibraries.DateFactory;
}
