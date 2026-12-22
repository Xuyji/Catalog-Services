package com.musicdata.ingest;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.LambdaLogger;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import com.amazonaws.services.lambda.runtime.events.S3Event;
import com.amazonaws.services.lambda.runtime.events.models.s3.S3EventNotification.S3EventNotificationRecord;
import com.fasterxml.jackson.core.JsonProcessingException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.stream.Collectors;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

/**
 * AWS Lambda triggered by S3 {@code ObjectCreated} events under {@code incoming/}.
 *
 * <p>Each label delivery is validated and normalized, then written to:
 *
 * <ul>
 *   <li>{@code curated/catalog/<path under incoming/>}: clean records for downstream jobs;
 *   <li>{@code quarantine/<path under incoming/>.errors.jsonl}: rejected lines with a reason, for
 *       the label-ops team.
 * </ul>
 *
 * <p>Output keys depend only on the full input key, never on the clock. A file delivered twice, even
 * days apart, overwrites the same objects, and two labels using the same file name stay separate.
 */
public class CatalogFeedHandler implements RequestHandler<S3Event, CatalogFeedHandler.Summary> {

  private static final String INCOMING = "incoming/";

  public record Summary(int files, int validRecords, int rejectedRecords) {}

  private final S3Client s3;
  private final CatalogFeedProcessor processor = new CatalogFeedProcessor();

  /** Used by the Lambda runtime. Client is created once per container and reused across calls. */
  public CatalogFeedHandler() {
    this(S3Client.builder().httpClientBuilder(UrlConnectionHttpClient.builder()).build());
  }

  CatalogFeedHandler(S3Client s3) {
    this.s3 = s3;
  }

  @Override
  public Summary handleRequest(S3Event event, Context context) {
    LambdaLogger log = context.getLogger();
    int files = 0;
    int valid = 0;
    int rejected = 0;

    for (S3EventNotificationRecord record : event.getRecords()) {
      String bucket = record.getS3().getBucket().getName();
      String key = URLDecoder.decode(record.getS3().getObject().getKey(), StandardCharsets.UTF_8);
      if (!key.startsWith(INCOMING)) {
        log.log("Skipping key outside incoming/: " + key);
        continue;
      }

      CatalogFeedProcessor.Result result;
      try (var in = s3.getObject(GetObjectRequest.builder().bucket(bucket).key(key).build())) {
        result = processor.process(new InputStreamReader(in, StandardCharsets.UTF_8), key);
      } catch (java.io.IOException e) {
        throw new UncheckedIOException(e);
      }

      put(bucket, curatedKey(key), toJsonLines(result.valid()));
      if (!result.rejected().isEmpty()) {
        put(bucket, quarantineKey(key), toJsonLines(result.rejected()));
      }

      files++;
      valid += result.valid().size();
      rejected += result.rejected().size();
      log.log(String.format(
          "file=%s valid=%d rejected=%d", key, result.valid().size(), result.rejected().size()));
    }
    return new Summary(files, valid, rejected);
  }

  static String curatedKey(String incomingKey) {
    return "curated/catalog/" + incomingKey.substring(INCOMING.length());
  }

  static String quarantineKey(String incomingKey) {
    return "quarantine/" + incomingKey.substring(INCOMING.length()) + ".errors.jsonl";
  }

  static String toJsonLines(List<?> records) {
    return records.stream()
        .map(r -> {
          try {
            return CatalogFeedProcessor.MAPPER.writeValueAsString(r);
          } catch (JsonProcessingException e) {
            throw new UncheckedIOException(e);
          }
        })
        .collect(Collectors.joining("\n"));
  }

  private void put(String bucket, String key, String body) {
    s3.putObject(
        PutObjectRequest.builder().bucket(bucket).key(key).contentType("application/x-ndjson").build(),
        RequestBody.fromString(body, StandardCharsets.UTF_8));
  }
}
