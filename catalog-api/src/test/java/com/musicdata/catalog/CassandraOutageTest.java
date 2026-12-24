package com.musicdata.catalog;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.musicdata.catalog.model.Track;
import com.musicdata.catalog.repository.TrackByIsrcRepository;
import com.musicdata.catalog.repository.TrackRepository;
import com.musicdata.catalog.service.CatalogService;
import com.musicdata.catalog.service.ConsistencyCheck;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.data.cassandra.core.CassandraOperations;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ContextConfiguration;

/** The whole API with its normal settings, while a real Cassandra stops answering. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ContextConfiguration(initializers = TestCassandra.class)
@Tag("docker")
class CassandraOutageTest {

  private static final int BATCH = 25;

  @Autowired TestRestTemplate http;
  @Autowired CatalogService catalog;
  @Autowired TrackRepository tracks;
  @Autowired TrackByIsrcRepository tracksByIsrc;
  @Autowired CassandraOperations cassandra;
  @Autowired ObjectMapper mapper;

  @Test
  void anOutageIsReportedQuicklyAndLeavesNothingBehind() throws Exception {
    assertEquals(BATCH, count(send(numbers(0)), "IMPORTED"));

    TestCassandra.pause();
    try {
      Instant start = Instant.now();
      JsonNode results = send(numbers(BATCH));
      Duration took = Duration.between(start, Instant.now());
      assertEquals(BATCH, count(results, "FAILED"), results::toString);
      // The loader gives up on an answer after 60 seconds.
      assertTrue(took.toSeconds() < 20, took::toString);

      ResponseEntity<String> read = http.getForEntity("/v1/tracks/t-outage-0", String.class);
      assertTrue(read.getStatusCode().is5xxServerError(), read::toString);
      assertFalse(read.getBody().contains("Exception"), "internals leak: " + read.getBody());
      // Restarting the API would not help, so Kubernetes must not be told to.
      assertEquals(
          200, http.getForEntity("/actuator/health/liveness", String.class).getStatusCode().value());
    } finally {
      TestCassandra.unpause();
    }

    importAll(numbers(BATCH), Instant.now().plusSeconds(60));
    assertEveryTrackIsStoredOnce(2 * BATCH);
  }

  @Test
  void anOutageInTheMiddleOfAnImportLeavesNoHalfWrittenTrack() throws Exception {
    int workers = 4;
    int perWorker = 20;
    AtomicInteger sent = new AtomicInteger();
    Instant giveUp = Instant.now().plusSeconds(120);
    ExecutorService threads = Executors.newFixedThreadPool(workers);
    List<Future<Integer>> imports = new ArrayList<>();
    try {
      for (int w = 0; w < workers; w++) {
        int worker = w;
        imports.add(
            threads.submit(
                () -> {
                  int sentAgain = 0;
                  for (int b = 0; b < perWorker; b++) {
                    int first = 1000 + (worker * perWorker + b) * BATCH;
                    sent.incrementAndGet();
                    sentAgain += importAll(numbers(first), giveUp);
                  }
                  return sentAgain;
                }));
      }
      while (sent.get() < workers * perWorker / 4) {
        Thread.sleep(1);
      }
      TestCassandra.pause();
      Thread.sleep(2000);
      TestCassandra.unpause();

      int sentAgain = 0;
      for (Future<Integer> one : imports) {
        sentAgain += one.get();
      }
      assertTrue(sentAgain > 0, "the outage came too late to interrupt anything");
      System.out.println("Tracks sent again after the outage: " + sentAgain);
    } finally {
      threads.shutdownNow();
    }
    for (int n = 1000; n < 1000 + workers * perWorker * BATCH; n++) {
      assertTrue(tracks.existsById("t-outage-" + n), "t-outage-" + n + " is missing");
    }
    assertEquals(0, new ConsistencyCheck(catalog, tracks, tracksByIsrc, cassandra).check(false));
  }

  /** Sends only what failed again, like catalog-loader. Returns how many tracks that were. */
  private int importAll(List<Integer> numbers, Instant giveUp) throws Exception {
    int sentAgain = 0;
    List<Integer> open = numbers;
    while (true) {
      JsonNode results = send(open);
      List<Integer> failed = new ArrayList<>();
      for (int i = 0; i < open.size(); i++) {
        String status = results.get(i).get("status").asText();
        if (status.equals("FAILED")) {
          failed.add(open.get(i));
        } else {
          assertEquals("IMPORTED", status, results::toString);
        }
      }
      if (failed.isEmpty()) {
        return sentAgain;
      }
      assertTrue(Instant.now().isBefore(giveUp), "still failing long after the outage");
      Thread.sleep(200);
      open = failed;
      sentAgain += failed.size();
    }
  }

  private JsonNode send(List<Integer> numbers) throws Exception {
    ObjectNode request = mapper.createObjectNode().put("deliveredAt", "2026-11-02T10:00:00Z");
    for (int n : numbers) {
      request
          .withArray("tracks")
          .addPOJO(
              mapper.readTree(
                  """
                  {"trackId":"t-outage-%d","artistName":"Artist","track":{"isrc":"QZOUT%07d",
                   "title":"Song","artistId":"a-outage-%d","durationMs":1000,"releaseDate":"2026-09-01"}}"""
                      .formatted(n, n, n % 10)));
    }
    ResponseEntity<JsonNode> response =
        http.postForEntity("/v1/tracks/batch", request, JsonNode.class);
    assertEquals(200, response.getStatusCode().value(), response::toString);
    return response.getBody().get("results");
  }

  private void assertEveryTrackIsStoredOnce(int tracksExpected) throws Exception {
    long found =
        tracks.findAll().stream().map(Track::trackId).filter(id -> id.startsWith("t-outage-"))
            .mapToInt(id -> Integer.parseInt(id.substring(9))).filter(n -> n < 1000).count();
    assertEquals(tracksExpected, found);
    assertEquals(0, new ConsistencyCheck(catalog, tracks, tracksByIsrc, cassandra).check(false));
  }

  private static long count(JsonNode results, String status) {
    return results.findValuesAsText("status").stream().filter(status::equals).count();
  }

  private static List<Integer> numbers(int first) {
    List<Integer> numbers = new ArrayList<>();
    for (int n = first; n < first + BATCH; n++) {
      numbers.add(n);
    }
    return numbers;
  }
}
