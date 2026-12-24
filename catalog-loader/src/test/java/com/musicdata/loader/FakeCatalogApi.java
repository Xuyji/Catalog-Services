package com.musicdata.loader;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** The batch endpoint over real HTTP, storing tracks in memory. */
final class FakeCatalogApi implements AutoCloseable {

  final Map<String, JsonNode> stored = new LinkedHashMap<>();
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
          JsonNode tracks =
              CuratedTrack.MAPPER.readTree(exchange.getRequestBody().readAllBytes()).path("tracks");
          batchSizes.add(tracks.size());
          int status = httpStatus.apply(batchSizes.size());
          var answer = CuratedTrack.MAPPER.createObjectNode();
          var results = answer.putArray("results");
          if (status == 200) {
            for (JsonNode track : tracks) {
              String id = track.path("trackId").asText();
              String result = outcome.apply(id);
              if (result.equals("IMPORTED")) {
                stored.put(id, track);
              }
              results.addObject().put("trackId", id).put("status", result).put("detail", "why");
            }
          }
          byte[] body = CuratedTrack.MAPPER.writeValueAsBytes(answer);
          exchange.sendResponseHeaders(status, body.length);
          exchange.getResponseBody().write(body);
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
