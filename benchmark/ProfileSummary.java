import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Predicate;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedFrame;
import jdk.jfr.consumer.RecordingFile;

/**
 * Summarizes a Java Flight Recorder file: where request threads wait, and where all threads use CPU.
 * Usage: java ProfileSummary.java recording.jfr
 */
public class ProfileSummary {

  public static void main(String[] args) throws Exception {
    Map<String, Double> waiting = new HashMap<>();
    Map<String, Double> cpuByThread = new HashMap<>();
    Map<String, Double> cpuByCaller = new HashMap<>();
    Map<String, Double> cpuByMethod = new HashMap<>();
    try (var recording = new RecordingFile(Path.of(args[0]))) {
      while (recording.hasMoreEvents()) {
        RecordedEvent event = recording.readEvent();
        String type = event.getEventType().getName();
        if (event.getStackTrace() == null) {
          continue;
        }
        if (type.equals("jdk.ThreadPark") && event.getThread() != null
            && String.valueOf(event.getThread().getJavaName()).startsWith("http-nio")) {
          String caller = first(event, m -> m.startsWith("com.musicdata."));
          if (caller != null) { // otherwise the thread is idle
            waiting.merge(caller, event.getDuration().toNanos() / 1e6, Double::sum);
          }
        } else if (type.equals("jdk.ExecutionSample")) {
          var thread = event.getThread("sampledThread");
          String name = thread == null ? "?" : String.valueOf(thread.getJavaName());
          cpuByThread.merge(name.replaceAll("[-:#]?\\d+", ""), 1.0, Double::sum);
          cpuByMethod.merge(first(event, m -> true), 1.0, Double::sum);
          String own = first(event, m -> m.startsWith("com.musicdata."));
          cpuByCaller.merge(own == null ? "(not in this project's code)" : own, 1.0, Double::sum);
        }
      }
    }
    print("Request threads: time waiting, by line of this project (ms)", waiting);
    print("CPU samples, by thread", cpuByThread);
    print("CPU samples, by line of this project", cpuByCaller);
    print("CPU samples, by method", cpuByMethod);
  }

  private static String first(RecordedEvent event, Predicate<String> wanted) {
    for (RecordedFrame frame : event.getStackTrace().getFrames()) {
      String type = frame.getMethod().getType().getName();
      if (wanted.test(type) && !type.contains("$$SpringCGLIB")) {
        return type.replaceAll("^com\\.musicdata\\.\\w+\\.", "") + "." + frame.getMethod().getName()
            + (type.startsWith("com.musicdata.") ? ":" + frame.getLineNumber() : "");
      }
    }
    return null;
  }

  private static void print(String title, Map<String, Double> values) {
    double total = values.values().stream().mapToDouble(d -> d).sum();
    System.out.printf("%n%s: total %.0f%n", title, total);
    values.entrySet().stream()
        .sorted(Map.Entry.<String, Double>comparingByValue().reversed())
        .limit(15)
        .forEach(e -> System.out.printf("%6.1f%%  %10.0f  %s%n", 100 * e.getValue() / total, e.getValue(), e.getKey()));
  }
}
