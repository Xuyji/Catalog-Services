package com.musicdata.loader;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.musicdata.loader.CuratedTrack.InvalidRecordException;
import com.musicdata.loader.ImportState.Rejection;
import com.musicdata.loader.ImportState.Status;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.s3.S3Client;

/**
 * Imports curated track files into catalog-api, in batches.
 *
 * <p>Progress is saved after every batch. After a crash, only the batches that were on their way are
 * sent again, and that changes nothing because the API updates tracks by id. Two loaders on different computers are also
 * safe: they repeat work, but the newest delivery of each track wins.
 */
public final class CatalogLoader {

  static final String USAGE =
      """
      Usage: catalog-loader SOURCE [options]
        SOURCE             s3://bucket/curated/catalog/, one s3:// file, or a local file or folder
        --api URL          catalog-api address (default http://localhost:8090)
        --batch-size N     lines per batch, 1 to 500 (default 100)
        --workers N        batches sent at the same time, 1 to 32 (default 8)
        --max-attempts N   tries per batch before stopping, 1 to 10 (default 5)
        --state-dir DIR    where progress and the log are kept (default .catalog-loader)
        --log-group NAME   CloudWatch log group that also gets the log (default none)
      Exit code: 0 all files finished, 1 not all finished (run again to continue), 2 wrong usage.""";

  /** By then the API or S3 is the problem, not the files. */
  private static final int MAX_FAILED_IN_A_ROW = 3;

  private final CuratedSource source;
  private final CatalogApiClient client;
  private final String api;
  private final int batchSize;
  private final int workers;
  private final Path stateDir;
  private final CountDownLatch stop;
  private final EventLog log;

  CatalogLoader(
      CuratedSource source,
      CatalogApiClient client,
      String api,
      int batchSize,
      int workers,
      Path stateDir,
      CountDownLatch stop,
      EventLog log) {
    this.source = source;
    this.client = client;
    this.api = api;
    this.batchSize = batchSize;
    this.workers = workers;
    this.stateDir = stateDir;
    this.stop = stop;
    this.log = log;
  }

  public static void main(String[] args) throws Exception {
    CountDownLatch stop = new CountDownLatch(1);
    CountDownLatch finished = new CountDownLatch(1);
    // On Ctrl+C or SIGTERM, let the current batch finish and save its progress.
    Runtime.getRuntime()
        .addShutdownHook(
            new Thread(
                () -> {
                  stop.countDown();
                  try {
                    finished.await(25, TimeUnit.SECONDS);
                  } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                  }
                }));
    int exitCode = 1;
    try {
      exitCode = run(args, stop);
    } finally {
      finished.countDown();
    }
    System.exit(exitCode);
  }

  static int run(String[] args, CountDownLatch stop) throws IOException, InterruptedException {
    String from = null;
    String api = "http://localhost:8090";
    int batchSize = 100;
    int workers = 8;
    int maxAttempts = 5;
    Path stateDir = Path.of(".catalog-loader");
    String logGroup = null;
    CloudWatchLogsClient cloudWatch = null;
    CuratedSource source;
    CatalogApiClient client;
    try {
      for (int i = 0; i < args.length; i++) {
        switch (args[i]) {
          case "--api" -> api = value(args, ++i).replaceAll("/+$", "");
          case "--batch-size" -> batchSize = number(args, ++i, 500);
          case "--workers" -> workers = number(args, ++i, 32);
          case "--max-attempts" -> maxAttempts = number(args, ++i, 10);
          case "--state-dir" -> stateDir = Path.of(value(args, ++i));
          case "--log-group" -> logGroup = value(args, ++i);
          default -> {
            if (from != null || args[i].startsWith("--")) {
              throw new IllegalArgumentException("unexpected argument: " + args[i]);
            }
            from = args[i];
          }
        }
      }
      if (from == null) {
        throw new IllegalArgumentException("SOURCE is missing");
      }
      if (from.startsWith("s3://")) {
        source =
            CuratedSource.s3(
                S3Client.builder().httpClientBuilder(UrlConnectionHttpClient.builder()).build(),
                from);
      } else if (Files.exists(Path.of(from))) {
        source = CuratedSource.local(Path.of(from));
      } else {
        throw new IllegalArgumentException("no such file or folder: " + from);
      }
      client = new CatalogApiClient(api, maxAttempts, Duration.ofSeconds(1), stop);
      if (logGroup != null) {
        cloudWatch =
            CloudWatchLogsClient.builder()
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                // Short, because it is waited for when the loader is asked to stop
                .overrideConfiguration(c -> c.apiCallTimeout(Duration.ofSeconds(10)))
                .build();
      }
    } catch (IllegalArgumentException e) {
      System.err.println(e.getMessage() + "\n" + USAGE);
      return 2;
    } catch (SdkException e) { // for example, no AWS region is set
      System.err.println("AWS: " + e.getMessage());
      return 2;
    }
    EventLog log = new EventLog(stateDir, cloudWatch, logGroup);
    boolean done =
        new CatalogLoader(source, client, api, batchSize, workers, stateDir, stop, log).load();
    return done ? 0 : 1;
  }

  /** Returns false if any file is unfinished. */
  boolean load() throws IOException, InterruptedException {
    Files.createDirectories(stateDir);
    try (FileChannel channel =
            FileChannel.open(
                stateDir.resolve("lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        FileLock lock = channel.tryLock()) {
      if (lock == null) {
        System.err.println("Another import is using " + stateDir);
        return false;
      }
      List<CuratedSource.Item> items = source.list();
      if (items.isEmpty()) {
        System.out.println("No files found.");
      }
      boolean allDone = true;
      int failedInARow = 0;
      for (CuratedSource.Item item : items) {
        if (stop.getCount() == 0) {
          return false;
        }
        // One bad file does not hold up the rest. Loading a newer file first is safe, because the
        // API never replaces a track with an older delivery.
        if (load(item)) {
          failedInARow = 0;
        } else {
          allDone = false;
          if (++failedInARow == MAX_FAILED_IN_A_ROW) {
            System.err.println("Stopping: " + failedInARow + " files failed in a row.");
            log.write("ERROR", "loader_gave_up", Map.of("failedFiles", failedInARow));
            log.send();
            return false;
          }
        }
      }
      return allDone;
    } catch (SdkException e) {
      System.err.println("S3: " + e.getMessage());
      log.write(
          "ERROR", "source_unreadable", Map.of("reason", "" + e.getMessage(), "ImportFailures", 1));
      log.send();
      return false;
    }
  }

  private boolean load(CuratedSource.Item item) throws IOException, InterruptedException {
    ImportState state = ImportState.load(stateDir, item, api);
    if (state.status == Status.COMPLETED) {
      System.out.println(item.name() + ": already imported");
      return true;
    }
    long start = System.nanoTime();
    int importedBefore = state.imported;
    int rejectedBefore = state.rejected;
    int linesBefore = state.linesDone;
    EventLog.Import events = null;
    System.out.println(
        item.name() + (state.linesDone > 0 ? ": continuing after line " + state.linesDone : ""));
    state.status = Status.RUNNING;
    state.error = null;
    state.save(stateDir);
    try {
      CuratedSource.Content content = item.content().read();
      List<String> lines = new String(content.bytes(), StandardCharsets.UTF_8).lines().toList();
      Map<String, Integer> lastLines = lastLines(lines);
      state.correlationId = content.correlationId();
      events = events(state);
      events.write(
          "INFO",
          "import_started",
          Map.of(
              "lines", lines.size(),
              "afterLine", linesBefore,
              "deliveredAt", content.deliveredAt().toString()));
      importLines(lines, lastLines, content.deliveredAt(), state, events);
      state.status = Status.COMPLETED;
    } catch (IOException | SdkException | DateTimeParseException e) {
      state.status = Status.FAILED;
      state.error = e.getMessage();
      System.err.println("  stopped after line " + state.linesDone + ": " + e.getMessage());
    }
    state.save(stateDir);
    events = events == null ? events(state) : events; // the file could not be read
    // A person or a deployment may stop the loader. That is not a failure.
    boolean stopped = state.status == Status.FAILED && stop.getCount() == 0;
    boolean failed = state.status == Status.FAILED && !stopped;
    long millis = Math.max(1, (System.nanoTime() - start) / 1_000_000);
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("outcome", stopped ? "STOPPED" : state.status.toString());
    result.put("reason", state.error);
    result.put("linesDone", state.linesDone);
    result.put("imported", state.imported);
    result.put("duplicates", state.duplicates);
    result.put("outdated", state.outdated);
    result.put("rejected", state.rejected);
    result.put("recordsPerSecond", (state.linesDone - linesBefore) * 1000L / millis);
    // These become metrics, so they only count this run: an import may take several.
    result.put("RecordsImported", state.imported - importedBefore);
    result.put("RecordsRefused", state.rejected - rejectedBefore);
    result.put("ImportFailures", failed ? 1 : 0);
    result.put("BatchRetries", events.retries().sum());
    result.put("ImportDuration", millis);
    events.write(failed ? "ERROR" : stopped ? "WARN" : "INFO", "import_finished", result);
    log.send();
    System.out.printf(
        "  %s: %d imported, %d duplicates skipped, %d outdated, %d rejected%s%n",
        state.status,
        state.imported,
        state.duplicates,
        state.outdated,
        state.rejected,
        state.rejected > 0
            ? " (see " + ImportState.file(stateDir, state.source, api) + ")"
            : "");
    return state.status == Status.COMPLETED;
  }

  private EventLog.Import events(ImportState state) {
    return new EventLog.Import(
        log, state.correlationId, state.importId, state.source, new LongAdder());
  }

  /**
   * The last valid line of each track. Only that one is sent: every line of a file has the same
   * delivery time, so the API could not tell which of two is newer.
   */
  private static Map<String, Integer> lastLines(List<String> lines) {
    Map<String, Integer> last = new HashMap<>();
    for (int i = 0; i < lines.size(); i++) {
      try {
        last.put(CuratedTrack.toImportItem(lines.get(i)).path("trackId").asText(), i + 1);
      } catch (InvalidRecordException e) {
        // reported when its batch is imported
      }
    }
    return last;
  }

  /**
   * Sends several batches at once, but saves them in file order. So everything up to
   * {@code linesDone} is always finished, whichever batch fails.
   */
  private void importLines(
      List<String> lines,
      Map<String, Integer> lastLines,
      Instant deliveredAt,
      ImportState state,
      EventLog.Import events)
      throws IOException, InterruptedException {
    Deque<Future<Batch>> sent = new ArrayDeque<>();
    int next = state.linesDone;
    ExecutorService threads = Executors.newFixedThreadPool(workers);
    try {
      while (true) {
        while (sent.size() < workers && next < lines.size() && stop.getCount() > 0) {
          int start = next;
          next = Math.min(start + batchSize, lines.size());
          int end = next;
          sent.add(threads.submit(() -> sendBatch(lines, start, end, lastLines, deliveredAt, events)));
        }
        if (sent.isEmpty()) {
          break;
        }
        save(sent.remove().get(), state);
      }
    } catch (ExecutionException e) {
      throw e.getCause() instanceof IOException cause ? cause : new IOException(e.getCause());
    } finally {
      threads.shutdownNow();
      threads.awaitTermination(5, TimeUnit.SECONDS);
    }
    if (next < lines.size()) {
      throw new IOException("asked to stop");
    }
  }

  private record Batch(
      int end,
      int repeated,
      List<ObjectNode> items,
      List<Integer> itemLines,
      List<CatalogApiClient.Result> results,
      List<Rejection> rejections) {}

  private Batch sendBatch(
      List<String> lines,
      int start,
      int end,
      Map<String, Integer> lastLines,
      Instant deliveredAt,
      EventLog.Import events)
      throws IOException, InterruptedException {
    List<ObjectNode> items = new ArrayList<>();
    List<Integer> itemLines = new ArrayList<>();
    int repeated = 0;
    List<Rejection> rejections = new ArrayList<>();
    for (int lineNumber = start + 1; lineNumber <= end; lineNumber++) {
      String line = lines.get(lineNumber - 1);
      if (line.isBlank()) {
        continue;
      }
      try {
        ObjectNode item = CuratedTrack.toImportItem(line);
        if (lastLines.get(item.path("trackId").asText()) == lineNumber) {
          items.add(item);
          itemLines.add(lineNumber);
        } else {
          repeated++;
        }
      } catch (InvalidRecordException e) {
        rejections.add(new Rejection(lineNumber, null, e.getMessage()));
      }
    }
    if (items.isEmpty()) {
      return new Batch(end, repeated, items, itemLines, List.of(), rejections);
    }
    CatalogApiClient.Sent sent = client.send(items, deliveredAt, events, start + 1);
    Map<String, Object> done = new LinkedHashMap<>();
    done.put("firstLine", start + 1);
    done.put("lastLine", end);
    done.put("tracks", items.size());
    done.put("attempts", sent.attempts());
    done.put("apiMs", sent.apiMs());
    done.put("storeMs", sent.storeMs());
    events.write("INFO", "batch_done", done);
    return new Batch(end, repeated, items, itemLines, sent.results(), rejections);
  }

  private void save(Batch batch, ImportState state) throws IOException {
    List<Rejection> rejections = new ArrayList<>(batch.rejections());
    state.outdated += batch.repeated();
    for (int i = 0; i < batch.results().size(); i++) {
      CatalogApiClient.Result result = batch.results().get(i);
      switch (result.status()) {
        case "IMPORTED" -> state.imported++;
        case "DUPLICATE" -> state.duplicates++;
        case "STALE" -> state.outdated++;
        default ->
            rejections.add(
                new Rejection(
                    batch.itemLines().get(i),
                    batch.items().get(i).path("trackId").asText(),
                    result.detail()));
      }
    }
    rejections.forEach(state::reject);
    state.linesDone = batch.end();
    state.save(stateDir);
    System.out.println("  " + state.linesDone + " lines done");
  }

  private static String value(String[] args, int i) {
    if (i >= args.length) {
      throw new IllegalArgumentException(args[i - 1] + " needs a value");
    }
    return args[i];
  }

  private static int number(String[] args, int i, int max) {
    String text = value(args, i);
    if (!text.matches("\\d{1,4}") || Integer.parseInt(text) < 1 || Integer.parseInt(text) > max) {
      throw new IllegalArgumentException(args[i - 1] + " must be from 1 to " + max);
    }
    return Integer.parseInt(text);
  }
}
