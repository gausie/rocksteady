package ie.gaus.rocksteady.internal.runtime;

import ie.gaus.rocksteady.Realm;
import java.util.function.Function;

/** Lets the command line reach a realm's runtime without a public accessor on Realm. */
public final class RealmAccess {
  private static volatile Function<Realm, RuntimeRealm> runtime;

  private RealmAccess() {}

  public static void install(Function<Realm, RuntimeRealm> accessor) {
    runtime = accessor;
  }

  public static RuntimeRealm runtime(Realm realm) {
    return runtime.apply(realm);
  }
}
