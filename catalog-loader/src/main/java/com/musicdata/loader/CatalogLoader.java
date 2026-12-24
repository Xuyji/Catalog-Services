package com.musicdata.loader;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.musicdata.loader.CuratedTrack.InvalidRecordException;
import com.musicdata.loader.ImportState.Rejection;
import com.musicdata.loader.ImportState.Status;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.services.s3.S3Client;

/**
 * Imports curated track files into catalog-api, in batches.
 *
 * <p>Progress is saved after every batch. After a crash, at most one batch is sent again, and that
 * changes nothing because the API updates tracks by id.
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
      Exit code: 0 all files finished, 1 stopped early (run again to continue), 2 wrong usage.""";

  private final CuratedSource source;
  private final CatalogApiClient client;
  private final String api;
  private final int batchSize;
  private final Path stateDir;

  CatalogLoader(
      CuratedSource source, CatalogApiClient client, String api, int batchSize, Path stateDir) {
    this.source = source;
    this.client = client;
    this.api = api;
    this.batchSize = batchSize;
    this.stateDir = stateDir;
  }

  public static void main(String[] args) throws Exception {
    System.exit(run(args));
  }

  static int run(String[] args) throws IOException, InterruptedException {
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
      client = new CatalogApiClient(api, maxAttempts, Duration.ofSeconds(1));
    } catch (IllegalArgumentException e) {
      System.err.println(e.getMessage() + "\n" + USAGE);
      return 2;
    } catch (SdkException e) { // for example, no AWS region is set
      System.err.println("S3: " + e.getMessage());
      return 2;
    }
    return new CatalogLoader(source, client, api, batchSize, stateDir).load() ? 0 : 1;
  }

  /** Returns false if it stopped before every file was finished. */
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
      for (CuratedSource.Item item : items) {
        // Stop at the first unfinished file. A newer file loaded before it would be overwritten
        // with older data when the import is run again.
        if (!load(item)) {
          return false;
        }
      }
      return true;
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
    try (BufferedReader reader =
        new BufferedReader(new InputStreamReader(item.content().open(), StandardCharsets.UTF_8))) {
      for (int skipped = 0; skipped < state.linesDone; skipped++) {
        reader.readLine();
      }
      List<String> lines = new ArrayList<>();
      for (String line; (line = reader.readLine()) != null; ) {
        lines.add(line);
        if (lines.size() == batchSize) {
          importBatch(lines, state);
          lines.clear();
        }
      }
      if (!lines.isEmpty()) {
        importBatch(lines, state);
      }
      state.status = Status.COMPLETED;
    } catch (IOException | SdkException e) {
      state.status = Status.FAILED;
      state.error = e.getMessage();
      System.err.println("  stopped after line " + state.linesDone + ": " + e.getMessage());
    }
    state.save(stateDir);
    System.out.printf(
        "  %s: %d imported, %d duplicates skipped, %d rejected%s%n",
        state.status,
        state.imported,
        state.duplicates,
        state.rejected,
        state.rejected > 0
            ? " (see " + ImportState.file(stateDir, state.source, api) + ")"
            : "");
    return state.status == Status.COMPLETED;
  }

  /** Changes the state only once the whole batch has a final result. */
  private void importBatch(List<String> lines, ImportState state)
      throws IOException, InterruptedException {
    // By track id. If a track is repeated, only its last line is sent, so a retry cannot put an
    // older line on top of a newer one.
    Map<String, ObjectNode> items = new LinkedHashMap<>();
    Map<String, Integer> itemLines = new HashMap<>();
    int repeated = 0;
    List<Rejection> rejections = new ArrayList<>();
    for (int i = 0; i < lines.size(); i++) {
      int lineNumber = state.linesDone + i + 1;
      if (lines.get(i).isBlank()) {
        continue;
      }
      try {
        ObjectNode item = CuratedTrack.toImportItem(lines.get(i));
        String trackId = item.path("trackId").asText();
        if (items.put(trackId, item) != null) {
          repeated++;
        }
        itemLines.put(trackId, lineNumber);
      } catch (InvalidRecordException e) {
        rejections.add(new Rejection(lineNumber, null, e.getMessage()));
      }
    }
    List<String> trackIds = List.copyOf(items.keySet());
    List<CatalogApiClient.Result> results =
        items.isEmpty() ? List.of() : client.send(List.copyOf(items.values()));

    state.duplicates += repeated;
    for (int i = 0; i < results.size(); i++) {
      String trackId = trackIds.get(i);
      switch (results.get(i).status()) {
        case "IMPORTED" -> state.imported++;
        case "DUPLICATE" -> state.duplicates++;
        default ->
            rejections.add(
                new Rejection(itemLines.get(trackId), trackId, results.get(i).detail()));
      }
    }
    rejections.forEach(state::reject);
    state.linesDone += lines.size();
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
