package com.musicdata.ingest;

import static com.musicdata.ingest.LambdaTestSupport.created;
import static com.musicdata.ingest.LambdaTestSupport.track;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;

/** Runs the handler against an in-memory bucket. It does not exercise S3 or Lambda themselves. */
class CatalogFeedHandlerTest {

  private static final String IN = "incoming/labelA/tracks.jsonl";
  private static final String CURATED = "curated/catalog/labelA/tracks.jsonl";
  private static final String QUARANTINE = "quarantine/labelA/tracks.jsonl.errors.jsonl";

  private final InMemoryS3 s3 = new InMemoryS3();
  private final List<JsonNode> logs = new ArrayList<>();
  private final CatalogFeedHandler handler = new CatalogFeedHandler(s3);

  @Test
  void sameFileNameFromTwoLabelsGivesTwoOutputs() {
    upload(IN, track("USRC17607839", "Song A"));
    upload("incoming/labelB/tracks.jsonl", track("GBAYE0601498", "Song B"));
    notify(IN, "01");
    notify("incoming/labelB/tracks.jsonl", "02");

    assertTrue(s3.body(CURATED).contains("Song A"));
    assertTrue(s3.body("curated/catalog/labelB/tracks.jsonl").contains("Song B"));
  }

  @Test
  void redeliveryOverwritesTheFirstOutput() {
    upload(IN, track("USRC17607839", "Old title"));
    notify(IN, "01");
    upload(IN, track("USRC17607839", "New title"));
    notify(IN, "02");

    // The whole key is asserted, so a date or other clock-based part would fail here.
    assertEquals(Set.of(IN, CURATED), s3.objects.keySet());
    assertTrue(s3.body(CURATED).contains("New title"));
  }

  @Test
  void rejectedLinesAreQuarantinedPerLabel() {
    upload("incoming/label A/tracks.jsonl", "{not json");

    assertEquals(
        new CatalogFeedHandler.Summary(1, 0, 1), notify("incoming/label A/tracks.jsonl", "01"));
    assertTrue(
        s3.body("quarantine/label A/tracks.jsonl.errors.jsonl").contains("malformed JSON"));
  }

  @Test
  void correctedRedeliveryEmptiesTheOldQuarantineFile() {
    upload(IN, "{not json");
    notify(IN, "01");
    upload(IN, track("USRC17607839", "Fixed"));
    notify(IN, "02");

    assertEquals("", s3.body(QUARANTINE));
    assertTrue(s3.body(CURATED).contains("Fixed"));
  }

  // Duplicate and out-of-order events

  @Test
  void duplicateEventIsSkippedWithoutWriting() {
    upload(IN, track("USRC17607839", "Song"));
    notify(IN, "0A");
    int puts = s3.puts;

    assertEquals(new CatalogFeedHandler.Summary(0, 0, 0), notify(IN, "0A"));
    assertEquals(puts, s3.puts);
    assertEquals("DUPLICATE", lastLog().get("outcome").asText());
  }

  @Test
  void lateEventForAnOlderVersionIsSkipped() {
    upload(IN, track("USRC17607839", "Song"));
    notify(IN, "0B");
    notify(IN, "0A");

    assertEquals("DUPLICATE", lastLog().get("outcome").asText());
  }

  @Test
  void sequencersOfDifferentLengthAreRightPadded() {
    assertTrue(CatalogFeedHandler.compareSequencers("0A", "0A01") < 0);
    assertTrue(CatalogFeedHandler.compareSequencers("0B", "0A01") > 0);
    assertEquals(0, CatalogFeedHandler.compareSequencers("0a", "0A00"));
  }

  @Test
  void simultaneousRunCannotOverwriteTheWinner() {
    upload(IN, track("USRC17607839", "Old title"));
    // While event 01 is being processed, event 02 finishes with the newer file.
    s3.beforeNextPut =
        () -> {
          upload(IN, track("USRC17607839", "New title"));
          notify(IN, "02");
        };

    S3Exception conflict = assertThrows(S3Exception.class, () -> notify(IN, "01"));
    assertEquals(412, conflict.statusCode());
    assertTrue(s3.body(CURATED).contains("New title"));

    notify(IN, "01"); // Lambda's retry
    assertEquals("DUPLICATE", lastLog().get("outcome").asText());
    assertTrue(s3.body(CURATED).contains("New title"));
  }

  @Test
  void curatedFileSaysWhenItWasDelivered() {
    upload(IN, track("USRC17607839", "Song"));
    notify(IN, "01");
    assertEquals("2026-12-01T09:30:00Z", deliveredAt());
    // The test event always has the same time. A newer version must still get a later one.
    notify(IN, "02");
    assertEquals("2026-12-01T09:30:00.001Z", deliveredAt());
    notify(IN, "02");
    assertEquals("2026-12-01T09:30:00.001Z", deliveredAt());
  }

  @Test
  void deliveryTimeIsTheEventTimeUnlessTheReplacedVersionIsAhead() {
    upload(IN, track("USRC17607839", "Song"));
    replacing("2026-12-01T09:29:59Z");
    assertEquals("2026-12-01T09:30:00Z", deliveredAt());
    replacing("2026-12-01T10:00:00Z");
    assertEquals("2026-12-01T10:00:00.001Z", deliveredAt());
  }

  private void replacing(String previousDelivery) {
    s3.store(CURATED, "", Map.of("sequencer", "00", "delivered-at", previousDelivery));
    notify(IN, "01");
  }

  @Test
  void lateEventKeepsTheErrorsOfANewerRejectedFile() {
    upload(IN, "x".repeat((int) CatalogFeedHandler.MAX_INPUT_BYTES + 1));
    notify(IN, "02");
    upload(IN, "{not json");
    notify(IN, "01");
    assertTrue(s3.body(QUARANTINE).contains("the limit is 20971520"));
  }

  private String deliveredAt() {
    return s3.objects.get(CURATED).metadata().get("delivered-at");
  }

  // Failure paths

  @Test
  void crashBetweenTheTwoWritesIsRepairedByTheRetry() {
    upload(IN, track("USRC17607839", "Song") + "\n{not json");
    s3.failOnce = CURATED;

    assertThrows(S3Exception.class, () -> notify(IN, "01"));
    assertFalse(s3.objects.containsKey(CURATED));
    assertEquals("FAILED", lastLog().get("outcome").asText());
    assertEquals("ERROR", lastLog().get("level").asText());
    assertTrue(lastLog().get("reason").asText().contains("injected failure"));

    assertEquals(new CatalogFeedHandler.Summary(1, 1, 1), notify(IN, "01"));
    assertTrue(s3.body(QUARANTINE).contains("malformed JSON"));
  }

  @Test
  void missingInputFileFailsInsteadOfWritingAnEmptyResult() {
    S3Exception e = assertThrows(S3Exception.class, () -> notify(IN, "01"));

    assertEquals(404, e.statusCode());
    assertTrue(s3.objects.isEmpty());
  }

  @Test
  void forbiddenIsNotMistakenForMissing() {
    upload(IN, track("USRC17607839", "Song"));
    s3.headStatus = 403;

    assertThrows(S3Exception.class, () -> notify(IN, "01"));
    assertEquals(0, s3.puts);
  }

  @Test
  void oversizedFileIsQuarantinedAndTheEarlierResultKept() {
    upload(IN, track("USRC17607839", "Good"));
    notify(IN, "01");
    upload(IN, "x".repeat((int) CatalogFeedHandler.MAX_INPUT_BYTES + 1));
    notify(IN, "02");

    assertEquals("REJECTED_FILE", lastLog().get("outcome").asText());
    assertTrue(s3.body(QUARANTINE).contains("the limit is 20971520"));
    assertTrue(s3.body(CURATED).contains("Good"));
  }

  @Test
  void fileOfOnlyBadLinesIsRejectedAsAWhole() {
    upload(IN, "x\n".repeat(CatalogFeedProcessor.MAX_REJECTED + 1));
    notify(IN, "01");

    assertEquals("REJECTED_FILE", lastLog().get("outcome").asText());
    assertTrue(s3.body(QUARANTINE).contains("more than 10000 lines were rejected"));
    assertFalse(s3.objects.containsKey(CURATED));
  }

  @Test
  void badEventsFailWithAClearMessage() {
    assertBadEvent("{}", "it has no Records");
    assertBadEvent("{\"Records\":[]}", "it has no Records");
    assertBadEvent("{\"Records\":[{\"eventTime\":\"2026-12-01T09:30:00Z\"}]}", "no bucket name");
    assertBadEvent(
        """
        {"Records":[{"eventTime":"2026-12-01T09:30:00Z",
          "s3":{"bucket":{"name":"b"},"object":{"key":"incoming/a"}}}]}""",
        "no object sequencer");
  }

  private void assertBadEvent(String json, String message) {
    var e =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                handler.handleRequest(
                    LambdaTestSupport.parse(json), LambdaTestSupport.context(logs)));
    assertTrue(e.getMessage().contains(message), e.getMessage());
  }

  // Recursion

  @ParameterizedTest
  @ValueSource(strings = {CURATED, QUARANTINE, "incoming/", "incoming/labelA/", "other.jsonl"})
  void ownOutputsAndFolderMarkersAreIgnored(String key) {
    upload(key, track("USRC17607839", "Song"));
    notify(key, "01");

    assertEquals(Set.of(key), s3.objects.keySet());
    assertEquals(0, s3.puts);
    assertEquals("IGNORED", lastLog().get("outcome").asText());
  }

  // Logs and metrics

  @Test
  void oneIdFollowsAFileVersionThroughRepeatsAndIntoTheCuratedFile() {
    upload(IN, track("USRC17607839", "Song") + "\n{not json");
    s3.failOnce = CURATED;
    assertThrows(RuntimeException.class, () -> notify(IN, "01"));
    String id = lastLog().get("correlationId").asText();
    notify(IN, "01"); // Lambda's retry
    assertEquals(id, lastLog().get("correlationId").asText());
    assertEquals(id, s3.objects.get(CURATED).metadata().get("correlation-id"));
    assertEquals(
        id, s3.objects.get(CatalogFeedHandler.quarantineKey(IN)).metadata().get("correlation-id"));
    assertEquals(
        s3.objects.get(CURATED).metadata().get("delivered-at"),
        lastLog().get("deliveredAt").asText());
    notify(IN, "01"); // S3 sends the event again
    assertEquals("DUPLICATE", lastLog().get("outcome").asText());
    assertEquals(id, lastLog().get("correlationId").asText());

    notify(IN, "02"); // the file is delivered again
    assertNotEquals(id, lastLog().get("correlationId").asText());
  }

  @Test
  void logLineCarriesCloudWatchMetrics() {
    upload(IN, track("USRC17607839", "Song") + "\n{not json");
    notify(IN, "01");

    JsonNode line = lastLog();
    assertEquals("PROCESSED", line.get("outcome").asText());
    assertEquals("request-1", line.get("requestId").asText());
    assertEquals(IN, line.get("key").asText());
    assertEquals(1, line.get("ValidRecords").asInt());
    assertEquals(1, line.get("RejectedRecords").asInt());

    JsonNode directive = line.at("/_aws/CloudWatchMetrics/0");
    assertEquals("CatalogIngest", directive.get("Namespace").asText());
    assertTrue(line.get(directive.at("/Dimensions/0/0").asText()).isTextual());
    assertEquals(5, directive.get("Metrics").size(), "ten are free, and the loader has five");
    for (JsonNode metric : directive.get("Metrics")) {
      assertTrue(line.path(metric.get("Name").asText()).isNumber(), metric.toString());
    }
  }

  private JsonNode lastLog() {
    return logs.get(logs.size() - 1);
  }

  private void upload(String key, String body) {
    s3.store(key, body, Map.of());
  }

  private CatalogFeedHandler.Summary notify(String key, String sequencer) {
    return handler.handleRequest(
        created("test-bucket", key, sequencer), LambdaTestSupport.context(logs));
  }

  private record StoredObject(String body, Map<String, String> metadata, String eTag) {}

  private static final class InMemoryS3 implements S3Client {
    final Map<String, StoredObject> objects = new TreeMap<>();
    int puts;
    int headStatus = 404;
    String failOnce;
    Runnable beforeNextPut;
    private int version;

    void store(String key, String body, Map<String, String> metadata) {
      objects.put(key, new StoredObject(body, metadata, "\"" + ++version + "\""));
    }

    String body(String key) {
      return objects.get(key).body();
    }

    private static S3Exception error(int status, String message) {
      return (S3Exception) S3Exception.builder().statusCode(status).message(message).build();
    }

    @Override
    public HeadObjectResponse headObject(HeadObjectRequest request) {
      StoredObject o = objects.get(request.key());
      if (o == null) {
        throw error(headStatus, "head " + request.key());
      }
      return HeadObjectResponse.builder().metadata(o.metadata()).eTag(o.eTag()).build();
    }

    @Override
    public ResponseInputStream<GetObjectResponse> getObject(GetObjectRequest request) {
      StoredObject o = objects.get(request.key());
      if (o == null) {
        throw error(404, "The specified key does not exist.");
      }
      byte[] body = o.body().getBytes(StandardCharsets.UTF_8);
      return new ResponseInputStream<>(
          GetObjectResponse.builder().contentLength((long) body.length).build(),
          AbortableInputStream.create(new ByteArrayInputStream(body)));
    }

    @Override
    public PutObjectResponse putObject(PutObjectRequest request, RequestBody body) {
      if (beforeNextPut != null) {
        Runnable hook = beforeNextPut;
        beforeNextPut = null;
        hook.run();
      }
      if (request.key().equals(failOnce)) {
        failOnce = null;
        throw error(500, "injected failure");
      }
      StoredObject current = objects.get(request.key());
      boolean allowed =
          request.ifNoneMatch() != null
              ? current == null
              : current != null && current.eTag().equals(request.ifMatch());
      if (!allowed) {
        throw error(412, "At least one of the pre-conditions you specified did not hold");
      }
      try (var in = body.contentStreamProvider().newStream()) {
        store(
            request.key(),
            new String(in.readAllBytes(), StandardCharsets.UTF_8),
            request.metadata());
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
      puts++;
      return PutObjectResponse.builder().build();
    }

    @Override
    public String serviceName() {
      return "s3";
    }

    @Override
    public void close() {}
  }
}
