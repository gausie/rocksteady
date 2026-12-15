/** JavaScript execution and the native binding API. */
module org.rocksteady.core {
  exports rocksteady;
  exports rocksteady.nativeapi;
  exports rocksteady.internal.runtime to
      org.rocksteady.intl,
      org.rocksteady.temporal;
  exports rocksteady.internal.objects to
      org.rocksteady.intl,
      org.rocksteady.temporal;
  exports rocksteady.internal.builtins to
      org.rocksteady.intl,
      org.rocksteady.temporal;

  uses rocksteady.internal.runtime.OptionalLibraries.LocaleFactory;
  uses rocksteady.internal.runtime.OptionalLibraries.DateFactory;
}
