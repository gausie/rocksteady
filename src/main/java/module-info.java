/** JavaScript execution and the native binding API. */
module org.scriptajav.core {
  exports scriptajav;
  exports scriptajav.nativeapi;
  exports scriptajav.internal.runtime to
      org.scriptajav.intl,
      org.scriptajav.temporal;
  exports scriptajav.internal.objects to
      org.scriptajav.intl,
      org.scriptajav.temporal;
  exports scriptajav.internal.builtins to
      org.scriptajav.intl,
      org.scriptajav.temporal;

  uses scriptajav.internal.runtime.OptionalLibraries.LocaleFactory;
  uses scriptajav.internal.runtime.OptionalLibraries.DateFactory;
}
