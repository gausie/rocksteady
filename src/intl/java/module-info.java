module org.rocksteady.intl {
  requires transitive org.rocksteady.core;
  requires org.rocksteady.time;

  provides rocksteady.internal.runtime.OptionalLibraries.LocaleFactory with
      rocksteady.internal.intl.Intl.Factory;
}
