module org.scriptajav.intl {
  requires transitive org.scriptajav.core;
  requires org.scriptajav.time;

  provides scriptajav.internal.runtime.OptionalLibraries.LocaleFactory with
      scriptajav.internal.intl.Intl.Factory;
}
