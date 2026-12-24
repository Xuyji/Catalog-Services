package com.musicdata.loader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;

/** The real AWS client, talking to a stand-in for CloudWatch Logs. */
class EventLogTest {

  @TempDir Path dir;
  private final List<List<JsonNode>> calls = new ArrayList<>();
  private int status = 200;
  private HttpServer server;
  private CloudWatchLogsClient client;

  @BeforeEach
  void start() throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          JsonNode body = CuratedTrack.MAPPER.readTree(exchange.getRequestBody().readAllBytes());
          boolean put = exchange.getRequestHeaders().getFirst("X-Amz-Target").endsWith("PutLogEvents");
          if (put && status == 200) {
            List<JsonNode> lines = new ArrayList<>();
            for (JsonNode event : body.get("logEvents")) {
              lines.add(CuratedTrack.MAPPER.readTree(event.get("message").asText()));
            }
            calls.add(lines);
          }
          exchange.getResponseHeaders().add("Content-Type", "application/x-amz-json-1.1");
          exchange.sendResponseHeaders(status, 2);
          exchange.getResponseBody().write("{}".getBytes());
          exchange.close();
        });
    server.start();
    client =
        CloudWatchLogsClient.builder()
            .httpClientBuilder(UrlConnectionHttpClient.builder())
            .endpointOverride(URI.create("http://127.0.0.1:" + server.getAddress().getPort()))
            .region(Region.US_EAST_1)
            .credentialsProvider(
                StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
            .build();
  }

  @AfterEach
  void stop() {
    client.close();
    server.stop(0);
  }

  @Test
  void everyLineIsSentOnceEvenIfARunCouldNotSend() throws Exception {
    EventLog first = new EventLog(dir, client, "group");
    first.write("INFO", "one", Map.of());
    first.send();
    first.send();
    status = 400;
    first.write("INFO", "two \u97f3", Map.of());
    first.send(); // refused, and that is no reason to fail
    status = 200;
    // The process was killed in the middle of a line.
    Files.writeString(dir.resolve("events.jsonl"), "{\"cut\n", StandardOpenOption.APPEND);

    EventLog next = new EventLog(dir, client, "group");
    next.write("INFO", "three", Map.of());
    next.send();
    assertEquals(List.of(List.of("one"), List.of("two \u97f3", "three")), sent());
  }

  @Test
  void manyLinesAreSplitIntoSeveralCalls() {
    EventLog log = new EventLog(dir, client, "group");
    for (int n = 0; n < 30; n++) {
      log.write("INFO", "e" + n, Map.of("text", "x".repeat(100_000)));
    }
    log.send();
    assertEquals(4, calls.size());
    assertEquals(30, calls.stream().mapToInt(List::size).sum());
  }

  @Test
  void onlyLinesWithMetricsAreMarkedForCloudWatch() {
    EventLog log = new EventLog(dir, client, "group");
    log.write("INFO", "plain", Map.of("lines", 1));
    log.write("INFO", "end", Map.of("RecordsImported", 5, "ImportDuration", 20));
    log.send();
    assertFalse(calls.get(0).get(0).has("_aws"));
    JsonNode end = calls.get(0).get(1);
    JsonNode directive = end.at("/_aws/CloudWatchMetrics/0");
    assertEquals("CatalogImport", directive.get("Namespace").asText());
    assertEquals("group", end.get(directive.at("/Dimensions/0/0").asText()).asText());
    assertEquals(2, directive.get("Metrics").size());
    for (JsonNode metric : directive.get("Metrics")) {
      assertTrue(end.get(metric.get("Name").asText()).isNumber());
    }
    assertEquals(5, EventLog.METRICS.size(), "ten are free, and the function has five");
  }

  private List<List<String>> sent() {
    return calls.stream()
        .map(lines -> lines.stream().map(l -> l.get("event").asText()).toList())
        .toList();
  }
}
