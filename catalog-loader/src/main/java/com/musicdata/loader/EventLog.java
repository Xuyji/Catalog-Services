package com.musicdata.loader;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.LongAdder;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.cloudwatchlogs.model.InputLogEvent;

/**
 * What the loader did, as one JSON object per line in {@code events.jsonl} next to the progress
 * files. With a log group, the same lines also go to CloudWatch, which turns the numbers under
 * {@code _aws} into metrics.
 *
 * <p>How much of the file CloudWatch has is saved too. So lines from a run that was killed, or that
 * had no connection, are sent by the next one.
 *
 * <p>shortcut: the file only grows, by about 300 bytes for each batch. Rotate it if that matters.
 */
final class EventLog {

  /** One file's import. The ids are on every line and are sent to the API. */
  record Import(EventLog log, String correlationId, String importId, String source, LongAdder retries) {

    void write(String level, String event, Map<String, ?> fields) {
      ObjectNode line = log.line(level, event);
      line.put("correlationId", correlationId);
      line.put("importId", importId);
      line.put("source", source);
      fields.forEach(line::putPOJO);
      log.append(line);
    }
  }

  /** All that the loader publishes. The function has five more, and ten are free. */
  static final Map<String, String> METRICS =
      Map.of(
          "RecordsImported", "Count",
          "RecordsRefused", "Count",
          "ImportFailures", "Count",
          "BatchRetries", "Count",
          "ImportDuration", "Milliseconds");

  // Limits of one PutLogEvents call
  private static final int MAX_EVENTS = 10_000;
  private static final int MAX_BYTES = 1_000_000;
  private static final int BYTES_PER_EVENT = 26;
  private static final Duration MAX_SPAN = Duration.ofHours(23);

  private final Path file;
  private final Path sentFile;
  private final CloudWatchLogsClient cloudWatch;
  private final String logGroup;
  private final String stream = Instant.now().toString().replace(':', '.') + "-" + UUID.randomUUID();
  private boolean streamCreated;

  /** @param cloudWatch null to only write the file */
  EventLog(Path stateDir, CloudWatchLogsClient cloudWatch, String logGroup) {
    this.file = stateDir.resolve("events.jsonl");
    this.sentFile = stateDir.resolve("events.sent");
    this.cloudWatch = cloudWatch;
    this.logGroup = logGroup;
  }

  void write(String level, String event, Map<String, ?> fields) {
    ObjectNode line = line(level, event);
    fields.forEach(line::putPOJO);
    append(line);
  }

  private ObjectNode line(String level, String event) {
    return CuratedTrack.MAPPER
        .createObjectNode()
        .put("level", level)
        .put("service", "catalog-loader")
        .put("event", event);
  }

  private synchronized void append(ObjectNode fields) {
    Instant now = Instant.now(); // inside the lock, because CloudWatch wants lines in order of time
    ObjectNode line = CuratedTrack.MAPPER.createObjectNode().put("timestamp", now.toString());
    line.setAll(fields);
    List<Map<String, String>> metrics =
        METRICS.entrySet().stream()
            .filter(m -> fields.has(m.getKey()))
            .map(m -> Map.of("Name", m.getKey(), "Unit", m.getValue()))
            .toList();
    if (!metrics.isEmpty()) {
      line.put("LogGroup", logGroup == null ? "none" : logGroup);
      line.putPOJO(
          "_aws",
          Map.of(
              "Timestamp", now.toEpochMilli(),
              "CloudWatchMetrics",
                  List.of(
                      Map.of(
                          "Namespace", "CatalogImport",
                          "Dimensions", List.of(List.of("LogGroup")),
                          "Metrics", metrics))));
    }
    try {
      Files.writeString(
          file,
          CuratedTrack.MAPPER.writeValueAsString(line) + "\n",
          StandardOpenOption.CREATE,
          StandardOpenOption.APPEND);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** Sends what CloudWatch does not have yet. An import never fails because of this. */
  synchronized void send() {
    if (cloudWatch == null || !Files.exists(file)) {
      return;
    }
    try (FileChannel channel = FileChannel.open(file)) {
      long sent = Files.exists(sentFile) ? Long.parseLong(Files.readString(sentFile).strip()) : 0;
      channel.position(sent > channel.size() ? 0 : sent); // someone emptied the file
      long position = channel.position();
      BufferedReader lines =
          new BufferedReader(
              new InputStreamReader(Channels.newInputStream(channel), StandardCharsets.UTF_8));
      List<InputLogEvent> events = new ArrayList<>();
      int bytes = 0;
      for (String line = lines.readLine(); line != null; line = lines.readLine()) {
        int length = line.getBytes(StandardCharsets.UTF_8).length;
        long time = time(line);
        if (!events.isEmpty()
            && (events.size() == MAX_EVENTS
                || bytes + length + BYTES_PER_EVENT > MAX_BYTES
                || time - events.get(0).timestamp() > MAX_SPAN.toMillis())) {
          put(events, position);
          events.clear();
          bytes = 0;
        }
        position += length + 1;
        if (time > 0) {
          events.add(InputLogEvent.builder().timestamp(time).message(line).build());
          bytes += length + BYTES_PER_EVENT;
        }
      }
      if (!events.isEmpty()) {
        put(events, position);
      }
    } catch (SdkException | IOException | NumberFormatException e) {
      System.err.println("CloudWatch did not get the log, the next run sends it: " + e.getMessage());
    }
  }

  private void put(List<InputLogEvent> events, long position) throws IOException {
    if (!streamCreated) {
      cloudWatch.createLogStream(r -> r.logGroupName(logGroup).logStreamName(stream));
      streamCreated = true;
    }
    cloudWatch.putLogEvents(
        r -> r.logGroupName(logGroup).logStreamName(stream).logEvents(List.copyOf(events)));
    Files.writeString(sentFile, Long.toString(position));
  }

  /** 0 for a line that a crash cut short. */
  private static long time(String line) {
    try {
      JsonNode json = CuratedTrack.MAPPER.readTree(line);
      return Instant.parse(json.path("timestamp").asText()).toEpochMilli();
    } catch (IOException | java.time.DateTimeException e) {
      return 0;
    }
  }
}
