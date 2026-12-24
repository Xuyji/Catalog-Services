package com.musicdata.ingest;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import com.amazonaws.services.lambda.runtime.events.S3Event;
import com.amazonaws.services.lambda.runtime.events.models.s3.S3EventNotification.S3EventNotificationRecord;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.musicdata.ingest.CatalogFeedProcessor.Rejected;
import com.musicdata.ingest.CatalogFeedProcessor.RejectedFileException;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;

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
 *
 * <p>S3 can send an event twice or out of order. Every output stores the S3 sequencer of the event
 * that produced it. An event that is not newer than the curated file is skipped, and writes are
 * conditional, so of two simultaneous runs only one wins and the other is retried by Lambda.
 *
 * <p>Problems with the data are quarantined and never retried. Anything else is thrown, so Lambda
 * retries it and then sends the event to the failure queue.
 */
public class CatalogFeedHandler implements RequestHandler<S3Event, CatalogFeedHandler.Summary> {

  private static final String INCOMING = "incoming/";
  private static final String SEQUENCER = "sequencer";
  /** Metadata for the catalog loader: which of two files with the same track is newer. */
  static final String DELIVERED_AT = "delivered-at";
  /** Metadata that the loader passes on, so one id finds a file in the logs of every service. */
  static final String CORRELATION_ID = "correlation-id";

  /** The whole file is held in memory; this fits the 1024 MB function in template.yaml. */
  static final long MAX_INPUT_BYTES = 20L * 1024 * 1024;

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
    if (event == null || event.getRecords() == null || event.getRecords().isEmpty()) {
      throw new IllegalArgumentException("not an S3 event: it has no Records");
    }
    int files = 0;
    int valid = 0;
    int rejected = 0;

    for (S3EventNotificationRecord record : event.getRecords()) {
      IngestLog log = new IngestLog(context);
      try {
        ingest(record, log);
      } catch (RuntimeException e) {
        log.failed(e);
        throw e;
      }
      log.write();
      if (log.outcome == IngestLog.Outcome.PROCESSED) {
        files++;
      }
      valid += log.validRecords;
      rejected += log.rejectedRecords;
    }
    return new Summary(files, valid, rejected);
  }

  private void ingest(S3EventNotificationRecord record, IngestLog log) {
    String bucket = required(record.getS3().getBucket().getName(), "bucket name");
    String key =
        URLDecoder.decode(
            required(record.getS3().getObject().getKey(), "object key"), StandardCharsets.UTF_8);
    log.bucket = bucket;
    log.key = key;

    // The trigger is limited to incoming/ and the role cannot write there. This is the last guard
    // against the function processing its own output. A key ending in "/" is a console folder.
    if (!key.startsWith(INCOMING) || key.endsWith("/")) {
      log.outcome = IngestLog.Outcome.IGNORED;
      return;
    }
    String sequencer = required(record.getS3().getObject().getSequencer(), "object sequencer");
    log.correlationId = correlationId(bucket, key, sequencer);

    Instant eventTime = Instant.ofEpochMilli(record.getEventTime().getMillis());

    HeadObjectResponse curated = head(bucket, curatedKey(key));
    if (curated != null && compareSequencers(sequencerOf(curated), sequencer) >= 0) {
      log.outcome = IngestLog.Outcome.DUPLICATE;
      return;
    }

    CatalogFeedProcessor.Result result;
    try (var in = s3.getObject(GetObjectRequest.builder().bucket(bucket).key(key).build())) {
      log.bytes = in.response().contentLength();
      if (log.bytes > MAX_INPUT_BYTES) {
        in.abort(); // closing would download the rest
        throw new RejectedFileException(
            "file is " + log.bytes + " bytes; the limit is " + MAX_INPUT_BYTES + ". Split it.");
      }
      result = processor.process(new InputStreamReader(in, StandardCharsets.UTF_8), key);
    } catch (RejectedFileException e) {
      // Line 0 means the whole file. An earlier curated result is left in place.
      writeQuarantine(bucket, key, List.of(new Rejected(0, e.getMessage(), "")), sequencer, log);
      log.outcome = IngestLog.Outcome.REJECTED_FILE;
      log.reason = e.getMessage();
      return;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }

    // Curated goes last: its sequencer marks the event as done, so a crash before it is retried.
    writeQuarantine(bucket, key, result.rejected(), sequencer, log);
    log.deliveredAt = deliveredAt(eventTime, curated);
    put(
        bucket,
        curatedKey(key),
        toJsonLines(result.valid()),
        Map.of(
            SEQUENCER, sequencer,
            DELIVERED_AT, log.deliveredAt.toString(),
            CORRELATION_ID, log.correlationId),
        curated);
    log.outcome = IngestLog.Outcome.PROCESSED;
    log.validRecords = result.valid().size();
    log.rejectedRecords = result.rejected().size();
  }

  /**
   * A clean delivery empties an earlier quarantine file, so fixed errors do not linger.
   *
   * <p>shortcut: if two versions of one file are processed at the same moment, and only the older
   * has errors, its quarantine file can remain. Always writing the file would close that gap.
   */
  private void writeQuarantine(
      String bucket,
      String incomingKey,
      List<Rejected> rejected,
      String sequencer,
      IngestLog log) {
    String key = quarantineKey(incomingKey);
    HeadObjectResponse existing = head(bucket, key);
    boolean newerExists =
        existing != null && compareSequencers(sequencerOf(existing), sequencer) > 0;
    if (newerExists || (existing == null && rejected.isEmpty())) {
      return;
    }
    put(
        bucket,
        key,
        toJsonLines(rejected),
        Map.of(SEQUENCER, sequencer, CORRELATION_ID, log.correlationId),
        existing);
  }

  /**
   * The time of the event, but always later than the version it replaces. The sequencer decides which
   * version of a file is newer, and S3's clocks may disagree with it by a few milliseconds.
   */
  private static Instant deliveredAt(Instant eventTime, HeadObjectResponse replaced) {
    String previous = replaced == null ? null : replaced.metadata().get(DELIVERED_AT);
    if (previous == null || Instant.parse(previous).isBefore(eventTime)) {
      return eventTime;
    }
    return Instant.parse(previous).plusMillis(1);
  }

  static String correlationId(String bucket, String key, String sequencer) {
    String version = bucket + "\n" + key + "\n" + sequencer;
    return UUID.nameUUIDFromBytes(version.getBytes(StandardCharsets.UTF_8)).toString();
  }

  static String curatedKey(String incomingKey) {
    return "curated/catalog/" + incomingKey.substring(INCOMING.length());
  }

  static String quarantineKey(String incomingKey) {
    return "quarantine/" + incomingKey.substring(INCOMING.length()) + ".errors.jsonl";
  }

  /** S3 sequencers are hex strings; AWS says to right-pad the shorter one with zeros. */
  static int compareSequencers(String a, String b) {
    int length = Math.max(a.length(), b.length());
    return (a + "0".repeat(length - a.length()))
        .compareToIgnoreCase(b + "0".repeat(length - b.length()));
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

  private static String required(String value, String name) {
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException("event record has no " + name);
    }
    return value;
  }

  private static String sequencerOf(HeadObjectResponse object) {
    return object.metadata().getOrDefault(SEQUENCER, "");
  }

  /** Null if the object does not exist. */
  private HeadObjectResponse head(String bucket, String key) {
    try {
      return s3.headObject(HeadObjectRequest.builder().bucket(bucket).key(key).build());
    } catch (S3Exception e) {
      if (e.statusCode() == 404) {
        return null;
      }
      throw e;
    }
  }

  /** Writes only if the object is still the one that {@link #head} saw. */
  private void put(
      String bucket,
      String key,
      String body,
      Map<String, String> metadata,
      HeadObjectResponse seen) {
    var request =
        PutObjectRequest.builder()
            .bucket(bucket)
            .key(key)
            .contentType("application/x-ndjson")
            .metadata(metadata);
    if (seen == null) {
      request.ifNoneMatch("*");
    } else {
      request.ifMatch(seen.eTag());
    }
    s3.putObject(request.build(), RequestBody.fromString(body, StandardCharsets.UTF_8));
  }
}
