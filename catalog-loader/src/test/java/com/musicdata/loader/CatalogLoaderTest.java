package com.musicdata.loader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.musicdata.loader.ImportState.Status;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

class CatalogLoaderTest {

  @TempDir Path temp;
  private Path files;
  private FakeCatalogApi api;
  private CountDownLatch stop = new CountDownLatch(1);
  private int workers = 1;

  @BeforeEach
  void setUp() throws IOException {
    api = new FakeCatalogApi();
    files = Files.createDirectory(temp.resolve("files"));
  }

  @AfterEach
  void tearDown() {
    api.close();
  }

  @Test
  void importsInBatchesOfTheConfiguredSizeOnce() throws Exception {
    Path file = write("a.jsonl", 1, tracks(1, 7));

    assertTrue(load(3));
    assertEquals(List.of(3, 3, 1), api.batchSizes);
    assertEquals(7, api.stored.size());
    ImportState state = state(file);
    assertEquals(Status.COMPLETED, state.status);
    assertEquals(7, state.linesDone);
    assertEquals(7, state.imported);

    assertTrue(load(3));
    assertEquals(3, api.batchSizes.size(), "a finished file is not sent again");
  }

  @Test
  void onlyTheFailedTracksOfABatchAreSentAgain() throws Exception {
    Path file = write("a.jsonl", 1, tracks(1, 4));
    Set<String> failedOnce = new HashSet<>();
    api.outcome =
        id -> (id.equals(id(2)) || id.equals(id(3))) && failedOnce.add(id) ? "FAILED" : "IMPORTED";

    assertTrue(load(4));
    assertEquals(List.of(4, 2), api.batchSizes);
    assertEquals(4, api.stored.size());
    assertEquals(4, state(file).imported);
  }

  @Test
  void badRecordsAndDuplicatesDoNotStopTheRest() throws Exception {
    Path file = write("a.jsonl", 1, track(1, "x") + "\n\n{bad\n" + tracks(2, 4));
    api.outcome =
        id -> id.equals(id(2)) ? "DUPLICATE" : id.equals(id(3)) ? "INVALID" : "IMPORTED";

    assertTrue(load(10));
    ImportState state = state(file);
    assertEquals(2, state.imported);
    assertEquals(1, state.duplicates);
    assertEquals(2, state.rejected);
    assertEquals(
        List.of(
            new ImportState.Rejection(3, null, "malformed JSON"),
            new ImportState.Rejection(5, id(3), "why")),
        state.rejections);
    assertEquals(List.of(4), api.batchSizes, "neither is retried");
  }

  @Test
  void anInterruptedImportContinuesAfterTheLastFinishedBatch() throws Exception {
    Path file = write("a.jsonl", 1, tracks(1, 6));
    api.httpStatus = request -> request <= 2 ? 200 : 503;

    assertFalse(load(2));
    ImportState stopped = state(file);
    assertEquals(Status.FAILED, stopped.status);
    assertEquals(4, stopped.linesDone);
    assertTrue(stopped.error.contains("HTTP 503"), stopped.error);

    api.httpStatus = request -> 200;
    api.batchSizes.clear();
    assertTrue(load(2));
    assertEquals(List.of(2), api.batchSizes);
    assertEquals(6, api.stored.size());
    assertEquals(6, state(file).imported);
  }

  @Test
  void aDamagedProgressFileOnlyRestartsItsOwnFile() throws Exception {
    Path damaged = write("a.jsonl", 1, tracks(1, 2));
    assertTrue(load(10));
    Path progress =
        ImportState.file(temp.resolve("state"), damaged.toRealPath().toString(), api.url());
    int day = 2;
    for (String content : List.of("", "null", "{\"source\":", "{\"fromALaterVersion\":1}")) {
      Files.writeString(progress, content);
      Path other = write("b.jsonl", day++, tracks(3, 3));
      assertTrue(load(10), content);
      assertEquals(2, state(damaged).imported, content);
      assertEquals(Status.COMPLETED, state(other).status, content);
    }
  }

  @Test
  void aBusyApiIsTriedAgain() throws Exception {
    Path file = write("a.jsonl", 1, tracks(1, 2));
    api.httpStatus = request -> request == 1 ? 429 : 200;
    assertTrue(load(2));
    assertEquals(2, state(file).imported);
  }

  @Test
  void aFailedFileDoesNotHoldUpTheOthersOrReplaceThemLater() throws Exception {
    Path older = write("b-older.jsonl", 1, track(1, "old title"));
    write("a-newer.jsonl", 2, track(1, "new title"));
    api.httpStatus = request -> request <= 2 ? 500 : 200; // both tries of the older file
    assertFalse(load(10));
    assertEquals("new title", title(1));

    assertTrue(load(10));
    assertEquals("new title", title(1));
    assertEquals(1, state(older).outdated);
  }

  @Test
  void threeFailedFilesInARowStopTheImport() throws Exception {
    for (int n = 1; n <= 5; n++) {
      write(n + ".jsonl", n, track(n, "Song"));
    }
    api.httpStatus = request -> 503;
    assertFalse(load(10));
    assertEquals(6, api.batchSizes.size(), "three files, two tries each");
  }

  @Test
  void aStopRequestFinishesTheCurrentBatch() throws Exception {
    Path file = write("a.jsonl", 1, tracks(1, 6));
    api.httpStatus =
        request -> {
          stop.countDown();
          return 200;
        };
    assertFalse(load(2));
    assertEquals(2, state(file).linesDone);
    assertEquals(2, api.stored.size());

    stop = new CountDownLatch(1);
    api.httpStatus = request -> 200;
    assertTrue(load(2));
    assertEquals(List.of(2, 2, 2), api.batchSizes);
  }

  @Test
  @Timeout(10)
  void aStopRequestDoesNotWaitForTheNextRetry() throws Exception {
    Path file = write("a.jsonl", 1, tracks(1, 2));
    api.httpStatus =
        request -> {
          stop.countDown();
          return 503;
        };
    var client = new CatalogApiClient(api.url(), 5, Duration.ofHours(1), stop);
    assertFalse(
        new CatalogLoader(
                CuratedSource.local(files), client, api.url(), 10, workers, temp.resolve("state"), stop, log())
            .load());
    assertTrue(state(file).error.contains("asked to stop"), state(file).error);
  }

  @Test
  @Timeout(20)
  void severalWorkersSendAtOnce() throws Exception {
    Path file = write("a.jsonl", 1, tracks(1, 40));
    workers = 4;
    CountDownLatch together = new CountDownLatch(4);
    api.httpStatus =
        request -> {
          together.countDown();
          try {
            return together.await(5, TimeUnit.SECONDS) ? 200 : 400; // 400: they came one by one
          } catch (InterruptedException e) {
            throw new IllegalStateException(e);
          }
        };
    assertTrue(load(5));
    assertEquals(40, api.stored.size());
    assertEquals(40, state(file).imported);
  }

  @Test
  void progressNeverSkipsAnUnfinishedBatch() throws Exception {
    Path file = write("a.jsonl", 1, tracks(1, 40));
    workers = 4;
    // The second batch never works. Later ones do.
    api.outcome = id -> id.equals(id(7)) ? "FAILED" : "IMPORTED";
    assertFalse(load(5));
    assertEquals(5, state(file).linesDone);
    assertEquals(5, state(file).imported);

    api.outcome = id -> "IMPORTED";
    assertTrue(load(5));
    assertEquals(40, api.stored.size());
    assertEquals(40, state(file).imported);
  }

  @Test
  void theSameFileDeliveredAgainAddsNothing() throws Exception {
    write("a.jsonl", 1, tracks(1, 3));
    load(10);
    var before = Map.copyOf(api.stored);
    write("a.jsonl", 2, tracks(1, 3));
    assertTrue(load(10));
    assertEquals(before, api.stored);
    assertEquals(List.of(3, 3), api.batchSizes);
  }

  @Test
  void aChangedFileIsImportedAgainFromTheStart() throws Exception {
    write("a.jsonl", 1, tracks(1, 3));
    load(10);
    Path file = write("a.jsonl", 2, track(1, "corrected"));

    assertTrue(load(10));
    assertEquals("corrected", title(1));
    assertEquals(1, state(file).imported);
  }

  @Test
  void onlyTheLastLineOfARepeatedTrackIsSent() throws Exception {
    Path file = write("a.jsonl", 1, track(1, "first") + "\n" + track(1, "last"));
    assertTrue(load(1)); // also when the lines are in different batches
    assertEquals(List.of(1), api.batchSizes);
    assertEquals("last", title(1));
    assertEquals(1, state(file).outdated);
  }

  @Test
  void aRefusedRequestIsNotRetried() throws Exception {
    write("a.jsonl", 1, tracks(1, 2));
    api.httpStatus = request -> 404;
    assertFalse(load(10));
    assertEquals(1, api.batchSizes.size());
  }

  /** The function and catalog-api are tested with the same two files. */
  @Test
  void speaksWithTheApiAsAgreed() throws Exception {
    Path contracts = Path.of("../contracts");
    Path file = write("a.jsonl", 1, Files.readString(contracts.resolve("curated-tracks.jsonl")));
    Files.setLastModifiedTime(file, FileTime.from(Instant.parse("2026-11-02T10:00:00Z")));
    JsonNode agreed =
        CuratedTrack.MAPPER.readTree(contracts.resolve("catalog-api/import-batch.json").toFile());
    api.reply = answer -> agreed.at("/response/body").toString();

    assertTrue(load(100));
    assertEquals(
        agreed.at("/request/body"), CuratedTrack.MAPPER.readTree(api.lastRequest.toString()));
    assertEquals(1, state(file).imported);
    assertEquals(1, state(file).duplicates);
  }

  @Test
  void aLostAnswerIsSentAgain() throws Exception {
    Path file = write("a.jsonl", 1, tracks(1, 4));
    // The API stored the tracks, but the connection broke before it could say so.
    api.reply = answer -> api.batchSizes.size() == 1 ? null : answer;
    assertTrue(load(2));
    assertEquals(List.of(2, 2, 2), api.batchSizes);
    assertEquals(4, api.stored.size());
    assertEquals(4, state(file).imported);
  }

  @Test
  void anAnswerThatCannotBeTrustedNeverCountsAsImported() throws Exception {
    Path file = write("a.jsonl", 1, tracks(1, 4));
    for (String bad : List.of("<html>login</html>", "{}", "{\"results\":[{\"status\":\"IMPORTED\"}]}")) {
      api.reply = answer -> bad;
      assertFalse(load(2), bad);
      assertEquals(Status.FAILED, state(file).status, bad);
      assertEquals(0, state(file).linesDone, bad);
    }
    api.reply = answer -> answer.replace("IMPORTED", "SOMETHING_NEW"); // a later version of the API
    assertFalse(load(2));
    assertEquals(0, state(file).imported);

    api.reply = answer -> answer;
    assertTrue(load(2));
    assertEquals(4, state(file).imported);
  }

  @Test
  void anUnreachableApiStopsTheImport() throws Exception {
    Path file = write("a.jsonl", 1, tracks(1, 2));
    api.close();
    assertFalse(load(10));
    assertTrue(state(file).error.contains("no answer"), state(file).error);
  }

  @Test
  void theLogTellsTheStoryOfAnImport() throws Exception {
    Path file = write("a.jsonl", 1, tracks(1, 6) + "\n{bad");
    api.httpStatus = request -> request <= 2 ? 200 : 503;
    assertFalse(load(2));
    api.httpStatus = request -> 200;
    assertTrue(load(2));

    ImportState state = state(file);
    List<JsonNode> starts = events("import_started");
    assertEquals(List.of(0, 4), starts.stream().map(e -> e.get("afterLine").asInt()).toList());
    assertEquals("1970-01-02T00:00:00Z", starts.get(0).get("deliveredAt").asText());
    assertEquals(3, events("batch_done").size());
    JsonNode retry = events("batch_retry").get(0);
    assertEquals(5, retry.get("firstLine").asInt());
    assertEquals("HTTP 503", retry.get("reason").asText());

    List<JsonNode> ends = events("import_finished");
    assertEquals(List.of("FAILED", "COMPLETED"), ends.stream().map(e -> e.get("outcome").asText()).toList());
    assertEquals(6, ends.get(1).get("imported").asInt(), "of the whole import");
    // The metrics add up over the runs of one import.
    for (var expected :
        Map.of("RecordsImported", 6, "RecordsRefused", 1, "ImportFailures", 1, "BatchRetries", 1)
            .entrySet()) {
      int sum = ends.stream().mapToInt(e -> e.get(expected.getKey()).asInt()).sum();
      assertEquals(expected.getValue(), sum, expected.getKey());
    }

    // Both ids are on every line, and the API got them.
    for (String name : List.of("import_started", "batch_done", "batch_retry", "import_finished")) {
      for (JsonNode event : events(name)) {
        assertEquals(state.correlationId, event.get("correlationId").asText());
        assertEquals(state.importId, event.get("importId").asText());
      }
    }
    assertEquals(Set.of(state.correlationId + " " + state.importId), Set.copyOf(api.ids));
  }

  @Test
  void beingStoppedIsNotAFailure() throws Exception {
    write("a.jsonl", 1, tracks(1, 6));
    api.httpStatus =
        request -> {
          stop.countDown();
          return 200;
        };
    assertFalse(load(2));
    JsonNode end = events("import_finished").get(0);
    assertEquals("STOPPED", end.get("outcome").asText());
    assertEquals(0, end.get("ImportFailures").asInt());
  }

  @Test
  void aSecondCatalogGetsItsOwnImport() throws Exception {
    write("a.jsonl", 1, tracks(1, 2));
    load(10);
    try (FakeCatalogApi other = new FakeCatalogApi()) {
      assertTrue(load(10, other.url()));
      assertEquals(2, other.stored.size());
    }
  }

  @Test
  void wrongUsageIsExitCode2() throws Exception {
    String file = write("a.jsonl", 1, "").toString();
    assertEquals(2, run());
    assertEquals(2, run("no-such-file"));
    assertEquals(2, run(file, "--batch-size", "501"));
    assertEquals(2, run(file, "--batch-size"));
    assertEquals(2, run(file, "--unknown"));
    assertEquals(2, run(file, "--workers", "0"));
    assertEquals(2, run(file, "--api", "not a url"));
    assertEquals(2, run("s3://"));
  }

  @Test
  void runsFromTheCommandLine() throws Exception {
    String file = write("a.jsonl", 1, tracks(1, 5)).toString();
    String state = temp.resolve("state").toString();
    assertEquals(
        0,
        run(file, "--api", api.url() + "/", "--batch-size", "2", "--workers", "1", "--state-dir", state));
    assertEquals(List.of(2, 2, 1), api.batchSizes);
  }

  private int run(String... args) throws Exception {
    return CatalogLoader.run(args, stop);
  }

  private boolean load(int batchSize) throws Exception {
    return load(batchSize, api.url());
  }

  private boolean load(int batchSize, String url) throws Exception {
    CatalogApiClient client = new CatalogApiClient(url, 2, Duration.ofMillis(1), stop);
    return new CatalogLoader(
            CuratedSource.local(files), client, url, batchSize, workers, temp.resolve("state"), stop, log())
        .load();
  }

  private EventLog log() throws IOException {
    return new EventLog(Files.createDirectories(temp.resolve("state")), null, null);
  }

  private List<JsonNode> events(String event) throws IOException {
    List<JsonNode> found = new ArrayList<>();
    for (String line : Files.readAllLines(temp.resolve("state/events.jsonl"))) {
      JsonNode json = CuratedTrack.MAPPER.readTree(line);
      if (json.path("event").asText().equals(event)) {
        found.add(json);
      }
    }
    return found;
  }

  private ImportState state(Path file) throws IOException {
    Path saved =
        ImportState.file(temp.resolve("state"), file.toRealPath().toString(), api.url());
    return CuratedTrack.MAPPER.readValue(saved.toFile(), ImportState.class);
  }

  private Path write(String name, int day, String content) throws IOException {
    Path file = Files.writeString(files.resolve(name), content);
    return Files.setLastModifiedTime(file, FileTime.fromMillis(day * 86_400_000L));
  }

  private String title(int n) {
    return api.stored.get(id(n)).path("track").path("title").asText();
  }

  private static String id(int n) {
    return "t-usrc1%07d".formatted(n);
  }

  private static String tracks(int from, int to) {
    return IntStream.rangeClosed(from, to)
        .mapToObj(n -> track(n, "Song " + n))
        .collect(Collectors.joining("\n"));
  }

  static String track(int n, String title) {
    return CuratedTrackTest.VALID
        .replace("t-usrc17607839", id(n))
        .replace("USRC17607839", "USRC1%07d".formatted(n))
        .replace("Song", title);
  }
}
