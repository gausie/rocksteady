package scriptajav;

import embedding.Installation;
import java.util.Map;

/** The Test262 agent harness uses another realm on a worker thread. */
public final class InstallationChecks {
  public static void main(String[] args) {
    Installation.main(args);
    String globals =
        Installation.globals(Boolean.parseBoolean(args[0]), Boolean.parseBoolean(args[1]));
    try (var agents = new Agents(Engine.Execution.TIERED)) {
      var realm = new Engine.Realm();
      realm.namespaceWithAgent("$262", Map.of(), agents.install(realm));
      var result =
          realm.run(
              Engine.compile(
                  """
                  $262.agent.start(`
                    $262.agent.report(%s);
                    $262.agent.leaving();
                  `);
                  let message;
                  while ((message = $262.agent.getReport()) === null) $262.agent.sleep(1);
                  message;
                  """
                      .formatted(globals)));
      if (!"true".equals(result)) throw new AssertionError("Unexpected worker result " + result);
    }
  }
}
