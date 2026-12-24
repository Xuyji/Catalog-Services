package com.musicdata.ingest;

import static com.musicdata.ingest.LambdaTestSupport.created;
import static com.musicdata.ingest.LambdaTestSupport.track;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.adobe.testing.s3mock.junit5.S3MockExtension;
import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.S3Exception;

/**
 * The handler with the real AWS SDK client over HTTP, against S3Mock on this computer. It checks
 * requests, metadata, encoding and conditional writes. It does not check IAM, bucket settings, the
 * trigger or CloudWatch: only a deployment can.
 */
class S3IntegrationTest {

  @RegisterExtension
  static final S3MockExtension SERVER = S3MockExtension.builder().silent().build();

  private static final String IN = "incoming/label A/tücks+1.jsonl";
  private static final String CURATED = "curated/catalog/label A/tücks+1.jsonl";
  private static final String QUARANTINE = "quarantine/label A/tücks+1.jsonl.errors.jsonl";
  private static int buckets;

  private final S3Client s3 =
      S3Client.builder()
          .httpClientBuilder(UrlConnectionHttpClient.builder())
          .endpointOverride(URI.create("http://localhost:" + SERVER.getHttpPort()))
          .region(Region.US_EAST_1)
          .forcePathStyle(true)
          .credentialsProvider(
              StaticCredentialsProvider.create(AwsBasicCredentials.create("local", "local")))
          .build();
  private final List<JsonNode> logs = new ArrayList<>();
  private final CatalogFeedHandler handler = new CatalogFeedHandler(s3);
  private String bucket;

  @BeforeEach
  void createBucket() {
    bucket = "deliveries-" + ++buckets;
    s3.createBucket(b -> b.bucket(bucket));
  }

  @Test
  void deliveryIsProcessedAndADuplicateChangesNothing() {
    upload(track("USRC17607839", "Sóng") + "\n{not json");
    assertEquals(new CatalogFeedHandler.Summary(1, 1, 1), notify("01"));

    assertTrue(read(CURATED).contains("Sóng"));
    assertTrue(read(QUARANTINE).contains("malformed JSON"));
    var first = s3.headObject(b -> b.bucket(bucket).key(CURATED));
    assertEquals("01", first.metadata().get("sequencer"));
    assertEquals("application/x-ndjson", first.contentType());

    assertEquals(new CatalogFeedHandler.Summary(0, 0, 0), notify("01"));
    assertEquals(
        first.lastModified(), s3.headObject(b -> b.bucket(bucket).key(CURATED)).lastModified());
  }

  @Test
  void correctedRedeliveryReplacesBothOutputs() {
    upload("{not json");
    notify("01");
    upload(track("USRC17607839", "Fixed"));
    notify("02");

    assertTrue(read(CURATED).contains("Fixed"));
    assertEquals("", read(QUARANTINE));
  }

  @Test
  void missingFileAndMissingBucketFail() {
    assertThrows(S3Exception.class, () -> notify("01"));
    bucket = "no-such-bucket";
    assertThrows(S3Exception.class, () -> notify("01"));
    assertEquals("FAILED", logs.get(1).get("outcome").asText());
  }

  @Test
  void oversizedFileIsRejectedWithoutReadingIt() {
    upload("x".repeat((int) CatalogFeedHandler.MAX_INPUT_BYTES + 1));
    notify("01");

    assertEquals("REJECTED_FILE", logs.get(0).get("outcome").asText());
    assertTrue(read(QUARANTINE).contains("Split it."));
  }

  private void upload(String body) {
    s3.putObject(b -> b.bucket(bucket).key(IN), RequestBody.fromString(body));
  }

  private String read(String key) {
    return s3.getObjectAsBytes(b -> b.bucket(bucket).key(key)).asUtf8String();
  }

  private CatalogFeedHandler.Summary notify(String sequencer) {
    return handler.handleRequest(
        created(bucket, IN, sequencer), LambdaTestSupport.context(logs));
  }
}
