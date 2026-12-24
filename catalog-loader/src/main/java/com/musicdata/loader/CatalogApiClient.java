package com.musicdata.loader;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

/** Sends batches to catalog-api, and sends again whatever failed for a reason that may pass. */
final class CatalogApiClient {

  /** {@code status} is one of {@link #FINAL}: nothing here is worth sending again. */
  record Result(String status, String detail) {}

  private static final List<String> FINAL = List.of("IMPORTED", "STALE", "DUPLICATE", "INVALID");

  private final HttpClient http =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
  private final URI endpoint;
  private final int maxAttempts;
  private final Duration firstDelay;
  private final CountDownLatch stop;

  /** @param stop counted down when the loader should finish */
  CatalogApiClient(String api, int maxAttempts, Duration firstDelay, CountDownLatch stop) {
    this.endpoint = URI.create(api + "/v1/tracks/batch");
    this.maxAttempts = maxAttempts;
    this.firstDelay = firstDelay;
    this.stop = stop;
  }

  /**
   * One result per item, in order.
   *
   * @throws IOException if any item still has no final result after every attempt, or the API
   *     refuses the request itself. Items that were stored stay stored; sending them again is safe.
   */
  List<Result> send(List<ObjectNode> items, Instant deliveredAt)
      throws IOException, InterruptedException {
    Result[] results = new Result[items.size()];
    List<Integer> open = new ArrayList<>();
    for (int i = 0; i < results.length; i++) {
      open.add(i);
    }
    Duration delay = firstDelay;
    for (int attempt = 1; ; attempt++) {
      String problem = attempt(items, deliveredAt, results, open);
      open.removeIf(i -> results[i] != null);
      if (open.isEmpty()) {
        return Arrays.asList(results);
      }
      if (attempt == maxAttempts) {
        throw new IOException(
            open.size() + " track(s) not stored after " + attempt + " attempts: " + problem);
      }
      // Between half and all of the delay, so that several loaders do not retry in step.
      long wait = ThreadLocalRandom.current().nextLong(delay.toMillis() / 2, delay.toMillis() + 1);
      System.err.printf("  %d track(s) to send again in %d ms: %s%n", open.size(), wait, problem);
      if (stop.await(wait, TimeUnit.MILLISECONDS)) {
        throw new IOException("asked to stop while waiting to try again: " + problem);
      }
      delay = delay.multipliedBy(2);
    }
  }

  /** Fills in final results. Returns why any others are missing. */
  private String attempt(
      List<ObjectNode> items, Instant deliveredAt, Result[] results, List<Integer> open)
      throws IOException, InterruptedException {
    ObjectNode body = CuratedTrack.MAPPER.createObjectNode();
    body.put("deliveredAt", deliveredAt.toString());
    var tracks = body.putArray("tracks");
    open.forEach(i -> tracks.add(items.get(i)));
    HttpResponse<String> response;
    try {
      response =
          http.send(
              HttpRequest.newBuilder(endpoint)
                  .timeout(Duration.ofSeconds(60))
                  .header("Content-Type", "application/json")
                  .POST(HttpRequest.BodyPublishers.ofByteArray(
                      CuratedTrack.MAPPER.writeValueAsBytes(body)))
                  .build(),
              HttpResponse.BodyHandlers.ofString());
    } catch (IOException e) {
      return "no answer from " + endpoint + " (" + e + ")";
    }
    int status = response.statusCode();
    if (status >= 500 || status == 429) {
      return "HTTP " + status;
    }
    if (status != 200) {
      throw new IOException(endpoint + " refused the batch: HTTP " + status + " " + response.body());
    }
    JsonNode answers;
    try {
      answers = CuratedTrack.MAPPER.readTree(response.body()).path("results");
    } catch (JsonProcessingException e) {
      throw new IOException(endpoint + " did not answer with JSON. Is it catalog-api?");
    }
    if (answers.size() != open.size()) {
      throw new IOException(
          "sent " + open.size() + " tracks but got " + answers.size() + " results");
    }
    String problem = null;
    for (int n = 0; n < open.size(); n++) {
      String outcome = answers.get(n).path("status").asText();
      String detail = answers.get(n).path("detail").asText("");
      if (FINAL.contains(outcome)) {
        results[open.get(n)] = new Result(outcome, detail);
      } else if (problem == null) {
        problem = outcome + " " + detail;
      }
    }
    return problem;
  }
}
