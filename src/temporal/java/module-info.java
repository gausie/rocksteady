module org.scriptajav.temporal {
  requires transitive org.scriptajav.core;
  requires org.scriptajav.time;

  provides scriptajav.internal.runtime.OptionalLibraries.DateFactory with
      scriptajav.internal.temporal.Temporal.Factory;
}
