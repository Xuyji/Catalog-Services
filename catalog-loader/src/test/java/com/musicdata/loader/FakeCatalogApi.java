package com.musicdata.loader;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Function;
import java.util.function.UnaryOperator;

/** The batch endpoint over real HTTP. Like the real one, it keeps the newest delivery. */
final class FakeCatalogApi implements AutoCloseable {

  final Map<String, JsonNode> stored = new ConcurrentHashMap<>();
  private final Map<String, Instant> times = new ConcurrentHashMap<>();
  final List<Integer> batchSizes = new CopyOnWriteArrayList<>();
  /** Correlation id and import id of each request. */
  final List<String> ids = new CopyOnWriteArrayList<>();
  /** Status of one track, by id. */
  Function<String, String> outcome = id -> "IMPORTED";
  /** HTTP status of the next request. */
  Function<Integer, Integer> httpStatus = request -> 200;
  /** Changes the answer before it is sent. Null cuts the connection instead. */
  UnaryOperator<String> reply = answer -> answer;
  /** The last request body. */
  volatile JsonNode lastRequest;

  private final HttpServer server;
  private final ExecutorService threads = Executors.newCachedThreadPool();

  FakeCatalogApi() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/v1/tracks/batch",
        exchange -> {
          JsonNode body =
              CuratedTrack.MAPPER.readTree(exchange.getRequestBody().readAllBytes());
          lastRequest = body;
          JsonNode tracks = body.path("tracks");
          Instant deliveredAt = Instant.parse(body.path("deliveredAt").asText());
          batchSizes.add(tracks.size());
          var headers = exchange.getRequestHeaders();
          ids.add(headers.getFirst("X-Correlation-Id") + " " + headers.getFirst("X-Import-Id"));
          int status = httpStatus.apply(batchSizes.size());
          var answer = CuratedTrack.MAPPER.createObjectNode();
          var results = answer.putArray("results");
          if (status == 200) {
            for (JsonNode track : tracks) {
              String id = track.path("trackId").asText();
              String result = outcome.apply(id);
              if (deliveredAt.isBefore(times.getOrDefault(id, Instant.MIN))) {
                result = "STALE";
              } else if (result.equals("IMPORTED")) {
                stored.put(id, track);
                times.put(id, deliveredAt);
              }
              results.addObject().put("trackId", id).put("status", result).put("detail", "why");
            }
          }
          String text = reply.apply(CuratedTrack.MAPPER.writeValueAsString(answer));
          if (text != null) {
            byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
          }
          exchange.close();
        });
    server.setExecutor(threads);
    server.start();
  }

  String url() {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  @Override
  public void close() {
    server.stop(0);
    threads.shutdownNow();
  }
}
