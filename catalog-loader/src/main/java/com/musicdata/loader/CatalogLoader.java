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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.services.s3.S3Client;

/**
 * Imports curated track files into catalog-api, in batches.
 *
 * <p>Progress is saved after every batch. After a crash, at most one batch is sent again, and that
 * changes nothing because the API updates tracks by id. Two loaders on different computers are also
 * safe: they repeat work, but the newest delivery of each track wins.
 */
public final class CatalogLoader {

  static final String USAGE =
      """
      Usage: catalog-loader SOURCE [options]
        SOURCE             s3://bucket/curated/catalog/, one s3:// file, or a local file or folder
        --api URL          catalog-api address (default http://localhost:8090)
        --batch-size N     lines per batch, 1 to 500 (default 100)
        --max-attempts N   tries per batch before stopping, 1 to 10 (default 5)
        --state-dir DIR    where progress is kept (default .catalog-loader)
      Exit code: 0 all files finished, 1 not all finished (run again to continue), 2 wrong usage.""";

  /** By then the API or S3 is the problem, not the files. */
  private static final int MAX_FAILED_IN_A_ROW = 3;

  private final CuratedSource source;
  private final CatalogApiClient client;
  private final String api;
  private final int batchSize;
  private final Path stateDir;
  private final CountDownLatch stop;

  CatalogLoader(
      CuratedSource source,
      CatalogApiClient client,
      String api,
      int batchSize,
      Path stateDir,
      CountDownLatch stop) {
    this.source = source;
    this.client = client;
    this.api = api;
    this.batchSize = batchSize;
    this.stateDir = stateDir;
    this.stop = stop;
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
    int maxAttempts = 5;
    Path stateDir = Path.of(".catalog-loader");
    CuratedSource source;
    CatalogApiClient client;
    try {
      for (int i = 0; i < args.length; i++) {
        switch (args[i]) {
          case "--api" -> api = value(args, ++i).replaceAll("/+$", "");
          case "--batch-size" -> batchSize = number(args, ++i, 500);
          case "--max-attempts" -> maxAttempts = number(args, ++i, 10);
          case "--state-dir" -> stateDir = Path.of(value(args, ++i));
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
    } catch (IllegalArgumentException e) {
      System.err.println(e.getMessage() + "\n" + USAGE);
      return 2;
    } catch (SdkException e) { // for example, no AWS region is set
      System.err.println("S3: " + e.getMessage());
      return 2;
    }
    return new CatalogLoader(source, client, api, batchSize, stateDir, stop).load() ? 0 : 1;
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
            return false;
          }
        }
      }
      return allDone;
    } catch (SdkException e) {
      System.err.println("S3: " + e.getMessage());
      return false;
    }
  }

  private boolean load(CuratedSource.Item item) throws IOException, InterruptedException {
    ImportState state = ImportState.load(stateDir, item, api);
    if (state.status == Status.COMPLETED) {
      System.out.println(item.name() + ": already imported");
      return true;
    }
    System.out.println(
        item.name() + (state.linesDone > 0 ? ": continuing after line " + state.linesDone : ""));
    state.status = Status.RUNNING;
    state.error = null;
    state.save(stateDir);
    try {
      CuratedSource.Content content = item.content().read();
      List<String> lines = new String(content.bytes(), StandardCharsets.UTF_8).lines().toList();
      Map<String, Integer> lastLines = lastLines(lines);
      while (state.linesDone < lines.size()) {
        if (stop.getCount() == 0) {
          throw new IOException("asked to stop");
        }
        importBatch(lines, lastLines, content.deliveredAt(), state);
      }
      state.status = Status.COMPLETED;
    } catch (IOException | SdkException | DateTimeParseException e) {
      state.status = Status.FAILED;
      state.error = e.getMessage();
      System.err.println("  stopped after line " + state.linesDone + ": " + e.getMessage());
    }
    state.save(stateDir);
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

  /** Changes the state only once the whole batch has a final result. */
  private void importBatch(
      List<String> lines, Map<String, Integer> lastLines, Instant deliveredAt, ImportState state)
      throws IOException, InterruptedException {
    int end = Math.min(state.linesDone + batchSize, lines.size());
    List<ObjectNode> items = new ArrayList<>();
    List<Integer> itemLines = new ArrayList<>();
    int repeated = 0;
    List<Rejection> rejections = new ArrayList<>();
    for (int lineNumber = state.linesDone + 1; lineNumber <= end; lineNumber++) {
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
    List<CatalogApiClient.Result> results =
        items.isEmpty() ? List.of() : client.send(items, deliveredAt);

    state.outdated += repeated;
    for (int i = 0; i < results.size(); i++) {
      switch (results.get(i).status()) {
        case "IMPORTED" -> state.imported++;
        case "DUPLICATE" -> state.duplicates++;
        case "STALE" -> state.outdated++;
        default ->
            rejections.add(
                new Rejection(
                    itemLines.get(i),
                    items.get(i).path("trackId").asText(),
                    results.get(i).detail()));
      }
    }
    rejections.forEach(state::reject);
    state.linesDone = end;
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
