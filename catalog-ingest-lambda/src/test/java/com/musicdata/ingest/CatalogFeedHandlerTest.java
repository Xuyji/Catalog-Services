package com.musicdata.ingest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.LambdaLogger;
import com.amazonaws.services.lambda.runtime.events.S3Event;
import com.amazonaws.services.lambda.runtime.events.models.s3.S3EventNotification.S3BucketEntity;
import com.amazonaws.services.lambda.runtime.events.models.s3.S3EventNotification.S3Entity;
import com.amazonaws.services.lambda.runtime.events.models.s3.S3EventNotification.S3EventNotificationRecord;
import com.amazonaws.services.lambda.runtime.events.models.s3.S3EventNotification.S3ObjectEntity;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Proxy;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;

/** Runs the handler against an in-memory bucket. It does not exercise S3 or Lambda themselves. */
class CatalogFeedHandlerTest {

  private final Map<String, String> bucket = new TreeMap<>();
  private final CatalogFeedHandler handler = new CatalogFeedHandler(new InMemoryS3());

  @Test
  void sameFileNameFromTwoLabelsGivesTwoOutputs() {
    deliver("incoming/labelA/tracks.jsonl", track("USRC17607839", "Song A"));
    deliver("incoming/labelB/tracks.jsonl", track("GBAYE0601498", "Song B"));

    assertTrue(bucket.get("curated/catalog/labelA/tracks.jsonl").contains("Song A"));
    assertTrue(bucket.get("curated/catalog/labelB/tracks.jsonl").contains("Song B"));
  }

  @Test
  void redeliveryOverwritesTheFirstOutput() {
    deliver("incoming/labelA/tracks.jsonl", track("USRC17607839", "Old title"));
    deliver("incoming/labelA/tracks.jsonl", track("USRC17607839", "New title"));

    // The whole key is asserted, so a date or other clock-based part would fail here.
    assertEquals(
        Set.of("incoming/labelA/tracks.jsonl", "curated/catalog/labelA/tracks.jsonl"),
        bucket.keySet());
    assertTrue(bucket.get("curated/catalog/labelA/tracks.jsonl").contains("New title"));
  }

  @Test
  void rejectedLinesAreQuarantinedPerLabel() {
    var summary = deliver("incoming/label A/tracks.jsonl", "{not json");

    assertEquals(new CatalogFeedHandler.Summary(1, 0, 1), summary);
    assertTrue(
        bucket.get("quarantine/label A/tracks.jsonl.errors.jsonl").contains("malformed JSON"));
  }

  private CatalogFeedHandler.Summary deliver(String key, String body) {
    bucket.put(key, body);
    // S3 URL-encodes keys in event notifications.
    var object =
        new S3ObjectEntity(
            URLEncoder.encode(key, StandardCharsets.UTF_8), (long) body.length(), null, null, null);
    var s3 = new S3Entity(null, new S3BucketEntity("test-bucket", null, null), object, null);
    var record =
        new S3EventNotificationRecord(
            "us-east-1", "ObjectCreated:Put", "aws:s3", null, "2.1", null, null, s3, null);
    return handler.handleRequest(new S3Event(List.of(record)), context());
  }

  private static String track(String isrc, String title) {
    return """
        {"isrc":"%s","title":"%s","artist_name":"Artist","duration_ms":210000,"release_date":"2026-09-01"}"""
        .formatted(isrc, title);
  }

  /** The handler only uses the logger. */
  private static Context context() {
    LambdaLogger silent =
        new LambdaLogger() {
          @Override
          public void log(String message) {}

          @Override
          public void log(byte[] message) {}
        };
    return (Context)
        Proxy.newProxyInstance(
            Context.class.getClassLoader(), new Class<?>[] {Context.class}, (p, m, a) -> silent);
  }

  private final class InMemoryS3 implements S3Client {
    @Override
    public ResponseInputStream<GetObjectResponse> getObject(GetObjectRequest request) {
      byte[] body = bucket.get(request.key()).getBytes(StandardCharsets.UTF_8);
      return new ResponseInputStream<>(
          GetObjectResponse.builder().build(),
          AbortableInputStream.create(new ByteArrayInputStream(body)));
    }

    @Override
    public PutObjectResponse putObject(PutObjectRequest request, RequestBody body) {
      try (var in = body.contentStreamProvider().newStream()) {
        bucket.put(request.key(), new String(in.readAllBytes(), StandardCharsets.UTF_8));
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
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
