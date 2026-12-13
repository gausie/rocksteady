package scriptajav;

import static scriptajav.Engine.UNDEFINED;
import static scriptajav.Values.arg;
import static scriptajav.Values.number;
import static scriptajav.Values.string;

import java.util.*;
import java.util.concurrent.*;

/** A Test262 agent cluster. Only messages, shared storage and text cross realm boundaries. */
final class Agents implements AutoCloseable {
  private record Message(BinaryData.Shared memory, double id) {}

  private record Timer(long due, Object callback) {}

  private final Queue<String> reports = new ConcurrentLinkedQueue<>();
  private final ExecutionMode execution;

  Agents(ExecutionMode execution) {
    this.execution = execution;
  }

  private final List<Worker> workers = new ArrayList<>();
  private final PriorityQueue<Timer> timers =
      new PriorityQueue<>(Comparator.comparingLong(Timer::due));
  private final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
  private volatile Throwable failure;
  private volatile boolean closed;

  private static JsException cancelled() {
    return new JsException("Cancelled", "Agent deadline or interruption");
  }

  void check() {
    if (failure != null) throw new JsException("HostError", failure.toString());
    if (closed || Thread.currentThread().isInterrupted() || System.nanoTime() - deadline >= 0)
      throw cancelled();
  }

  private JsObject base(Realm r) {
    r.blockDeadline = deadline;
    var agent = new JsObject(r, r.objectPrototype);
    r.method(agent, "monotonicNow", 0, (s, a) -> System.nanoTime() / 1e6);
    r.method(
        agent,
        "sleep",
        1,
        (s, a) -> {
          check();
          try {
            Thread.sleep(Math.clamp((long) number(arg(a, 0)), 0, 15000));
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw cancelled();
          }
          check();
          return UNDEFINED;
        });
    return agent;
  }

  JsObject install(Realm r) {
    JsObject agent = base(r);
    r.method(
        agent,
        "start",
        1,
        (s, a) -> {
          check();
          if (workers.size() >= 32) throw cancelled();
          var worker = new Worker(string(arg(a, 0)));
          workers.add(worker);
          worker.thread.start();
          return UNDEFINED;
        });
    r.method(
        agent,
        "broadcast",
        2,
        (s, a) -> {
          if (!(arg(a, 0) instanceof ArrayBuffer buffer) || !buffer.shared)
            throw new JsException("TypeError", "Expected shared buffer");
          var msg = new Message(buffer.memory, (int) number(arg(a, 1)));
          for (var w : workers) w.queue.add(msg);
          return UNDEFINED;
        });
    r.method(
        agent,
        "getReport",
        0,
        (s, a) -> {
          check();
          return reports.poll();
        });
    r.export(
        "setTimeout",
        a -> {
          timers.add(
              new Timer(
                  System.nanoTime()
                      + TimeUnit.MILLISECONDS.toNanos(
                          Math.clamp((long) number(arg(a, 1)), 0, 15000)),
                  arg(a, 0)));
          return UNDEFINED;
        });
    return agent;
  }

  void drain(Realm realm, List<String> signals) {
    while (signals.isEmpty()) {
      check();
      realm.drainJobs();
      if (!signals.isEmpty()) break;
      if (!timers.isEmpty() && System.nanoTime() - timers.peek().due >= 0)
        realm.call(timers.remove().callback);
      else java.util.concurrent.locks.LockSupport.parkNanos(1_000_000);
    }
    check();
  }

  private final class Worker implements Runnable {
    final BlockingQueue<Message> queue = new LinkedBlockingQueue<>();
    final Thread thread = Thread.ofVirtual().unstarted(this);
    final String source;
    Object receive;
    boolean leaving;

    Worker(String source) {
      this.source = source;
    }

    public void run() {
      try {
        Realm realm = new Realm(100_000_000, execution);
        JsObject agent = base(realm);
        realm.method(
            agent,
            "receiveBroadcast",
            1,
            (s, a) -> {
              receive = arg(a, 0);
              return UNDEFINED;
            });
        realm.method(
            agent,
            "report",
            1,
            (s, a) -> {
              reports.add(string(arg(a, 0)));
              return UNDEFINED;
            });
        realm.method(
            agent,
            "leaving",
            0,
            (s, a) -> {
              leaving = true;
              return UNDEFINED;
            });
        realm.namespaceWithAgent("$262", Map.of(), agent);
        realm.run(Engine.compile(source));
        while (!leaving && !closed) {
          check();
          realm.drainJobs();
          if (leaving) break;
          Message msg = queue.poll(1, TimeUnit.MILLISECONDS);
          if (msg != null) realm.call(receive, realm.sharedBuffer(msg.memory), msg.id);
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      } catch (Throwable e) {
        if (!closed) failure = e;
      }
    }
  }

  public void close() {
    closed = true;
    for (var w : workers) w.thread.interrupt();
    for (var w : workers)
      try {
        w.thread.join(1000);
        if (w.thread.isAlive()) throw new IllegalStateException("Agent failed to exit");
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw cancelled();
      }
  }
}
