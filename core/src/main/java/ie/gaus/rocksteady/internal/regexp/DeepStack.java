package ie.gaus.rocksteady.internal.regexp;

import java.util.function.Supplier;

// Runs a match that overflowed the caller's stack on a thread with a large one. The caller waits,
// so the realm is still used by one thread at a time, and an interrupt of the caller is passed
// on so that the budget's interrupt check still sees it.
final class DeepStack {
  private DeepStack() {}

  // Reserved, not committed: the memory is only used as deep as the match goes.
  static final long STACK_BYTES = 512L * 1024 * 1024;

  static <T> T call(Supplier<T> task) {
    var result = new Object[1];
    var failure = new Throwable[1];
    Thread worker =
        new Thread(
            null,
            () -> {
              try {
                result[0] = task.get();
              } catch (Throwable t) {
                failure[0] = t;
              }
            },
            "rocksteady-regexp",
            STACK_BYTES);
    worker.setDaemon(true);
    worker.start();
    boolean interrupted = false;
    while (true) {
      try {
        worker.join();
        break;
      } catch (InterruptedException e) {
        interrupted = true;
        worker.interrupt();
      }
    }
    if (interrupted) Thread.currentThread().interrupt();
    Throwable t = failure[0];
    if (t instanceof StackOverflowError || t instanceof IndexOutOfBoundsException)
      throw RegExp.matchingLimit();
    if (t instanceof RuntimeException e) throw e;
    if (t instanceof Error e) throw e;
    @SuppressWarnings("unchecked")
    T value = (T) result[0];
    return value;
  }
}
