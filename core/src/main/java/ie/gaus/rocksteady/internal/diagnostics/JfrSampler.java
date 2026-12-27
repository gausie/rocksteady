package ie.gaus.rocksteady.internal.diagnostics;

import java.time.Duration;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedFrame;
import jdk.jfr.consumer.RecordingStream;

/// The sampler of the diagnostic mode. JFR takes the samples. Only this class uses the JFR API, and
/// a realm loads it only if the module jdk.jfr is present.
final class JfrSampler implements Runnable {
  private static final String EVENT = "jdk.ExecutionSample";
  private final RecordingStream stream;

  private JfrSampler(RecordingStream stream) {
    this.stream = stream;
  }

  /// Starts to sample a thread.
  ///
  /// @return the action that stops the sampler
  static Runnable start(Duration period, Thread thread, SampleCounts counts) {
    var stream = new RecordingStream();
    try {
      stream.enable(EVENT).withPeriod(period);
      long id = thread.threadId();
      stream.onEvent(EVENT, event -> add(event, id, counts));
      stream.startAsync();
    } catch (RuntimeException | Error e) {
      stream.close();
      throw e;
    }
    return new JfrSampler(stream);
  }

  private static void add(RecordedEvent event, long thread, SampleCounts counts) {
    var sampled = event.getThread("sampledThread");
    if (sampled == null || sampled.getJavaThreadId() != thread || event.getStackTrace() == null)
      return;
    var frames = event.getStackTrace().getFrames();
    var classes = new String[frames.size()];
    var methods = new String[frames.size()];
    var lines = new int[frames.size()];
    for (int k = 0; k < classes.length; k++) {
      RecordedFrame frame = frames.get(k);
      classes[k] = frame.getMethod().getType().getName();
      methods[k] = frame.getMethod().getName();
      lines[k] = frame.getLineNumber();
    }
    counts.add(classes, methods, lines);
  }

  // Stops the sampler. The stop gives the last samples to the counts first.
  @Override
  public void run() {
    try {
      stream.stop();
    } catch (IllegalStateException e) {
      // The stream did not start or stopped already.
    }
    stream.close();
  }
}
