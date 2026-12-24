package com.musicdata.loader;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** The batch endpoint over real HTTP. Like the real one, it keeps the newest delivery. */
final class FakeCatalogApi implements AutoCloseable {

  final Map<String, JsonNode> stored = new LinkedHashMap<>();
  private final Map<String, Instant> times = new HashMap<>();
  final List<Integer> batchSizes = new ArrayList<>();
  /** Status of one track, by id. */
  Function<String, String> outcome = id -> "IMPORTED";
  /** HTTP status of the next request. */
  Function<Integer, Integer> httpStatus = request -> 200;

  private final HttpServer server;

  FakeCatalogApi() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/v1/tracks/batch",
        exchange -> {
          JsonNode body =
              CuratedTrack.MAPPER.readTree(exchange.getRequestBody().readAllBytes());
          JsonNode tracks = body.path("tracks");
          Instant deliveredAt = Instant.parse(body.path("deliveredAt").asText());
          batchSizes.add(tracks.size());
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
          byte[] reply = CuratedTrack.MAPPER.writeValueAsBytes(answer);
          exchange.sendResponseHeaders(status, reply.length);
          exchange.getResponseBody().write(reply);
          exchange.close();
        });
    server.start();
  }

  String url() {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  @Override
  public void close() {
    server.stop(0);
  }
}
