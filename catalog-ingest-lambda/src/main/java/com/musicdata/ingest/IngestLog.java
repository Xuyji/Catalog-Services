package com.musicdata.ingest;

import com.amazonaws.services.lambda.runtime.Context;
import com.fasterxml.jackson.core.JsonProcessingException;
import java.io.UncheckedIOException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One JSON log line per file. The {@code _aws} block is CloudWatch's embedded metric format, so
 * CloudWatch turns the numbers into metrics without extra API calls or permissions.
 */
final class IngestLog {

  enum Outcome { PROCESSED, DUPLICATE, REJECTED_FILE, IGNORED, FAILED }

  /**
   * CloudWatch's free tier covers 10 custom metrics per account, and the loader has the other five.
   * Files received, failures and duration are not here because Lambda reports them itself.
   */
  static final List<Map<String, String>> METRICS =
      List.of(
          Map.of("Name", "FilesProcessed", "Unit", "Count"),
          Map.of("Name", "DuplicateEvents", "Unit", "Count"),
          Map.of("Name", "FilesRejected", "Unit", "Count"),
          Map.of("Name", "ValidRecords", "Unit", "Count"),
          Map.of("Name", "RejectedRecords", "Unit", "Count"));

  private final Context context;
  private final long startNanos = System.nanoTime();

  Outcome outcome;
  String bucket;
  String key;
  /** One per version of a file. The same for a repeated event and for every retry. */
  String correlationId;
  /** The write time that the catalog will use for these tracks. */
  Instant deliveredAt;
  String reason;
  long bytes;
  int validRecords;
  int rejectedRecords;

  IngestLog(Context context) {
    this.context = context;
  }

  void failed(RuntimeException e) {
    outcome = Outcome.FAILED;
    reason = e.toString();
    write();
  }

  void write() {
    Map<String, Object> line = new LinkedHashMap<>();
    line.put(
        "_aws",
        Map.of(
            "Timestamp", System.currentTimeMillis(),
            "CloudWatchMetrics",
                List.of(
                    Map.of(
                        "Namespace", "CatalogIngest",
                        "Dimensions", List.of(List.of("FunctionName")),
                        "Metrics", METRICS))));
    line.put("timestamp", Instant.now().toString());
    line.put("service", "catalog-ingest");
    line.put("event", "file_ingested");
    line.put("correlationId", correlationId);
    line.put("FunctionName", context.getFunctionName());
    line.put("requestId", context.getAwsRequestId());
    line.put("level", outcome == Outcome.FAILED ? "ERROR" : "INFO");
    line.put("outcome", outcome);
    line.put("bucket", bucket);
    line.put("key", key);
    line.put("reason", reason);
    line.put("bytes", bytes);
    line.put("deliveredAt", deliveredAt == null ? null : deliveredAt.toString());
    line.put("FilesProcessed", outcome == Outcome.PROCESSED ? 1 : 0);
    line.put("DuplicateEvents", outcome == Outcome.DUPLICATE ? 1 : 0);
    line.put("FilesRejected", outcome == Outcome.REJECTED_FILE ? 1 : 0);
    line.put("ValidRecords", validRecords);
    line.put("RejectedRecords", rejectedRecords);
    long millis = (System.nanoTime() - startNanos) / 1_000_000;
    line.put("durationMs", millis);
    line.put("recordsPerSecond", (validRecords + rejectedRecords) * 1000L / Math.max(1, millis));
    try {
      context.getLogger().log(CatalogFeedProcessor.MAPPER.writeValueAsString(line));
    } catch (JsonProcessingException e) {
      throw new UncheckedIOException(e);
    }
  }
}
