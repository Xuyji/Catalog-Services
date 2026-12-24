import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Sends single requests from several clients, each waiting for its answer before the next. Needs the
 * tracks of a finished benchmark run. Usage: java RequestLoad.java URL records clients seconds
 */
public class RequestLoad {

  public static void main(String[] args) throws Exception {
    int records = Integer.parseInt(args[1]);
    int clients = Integer.parseInt(args[2]);
    long nanos = Long.parseLong(args[3]) * 1_000_000_000L;
    HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    for (String kind : new String[] {"GET track", "GET artist tracks", "PUT track"}) {
      run(http, args[0], kind, records, clients, nanos / 4); // warm-up
      System.out.println(run(http, args[0], kind, records, clients, nanos));
    }
  }

  private static String run(
      HttpClient http, String url, String kind, int records, int clients, long nanos)
      throws Exception {
    var threads = Executors.newFixedThreadPool(clients);
    long start = System.nanoTime();
    Callable<List<Long>> client =
        () -> {
          List<Long> times = new ArrayList<>();
          while (System.nanoTime() - start < nanos) {
            HttpRequest request = request(url, kind, ThreadLocalRandom.current().nextInt(records), records);
            long sent = System.nanoTime();
            int status = http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
            times.add(status == 200 ? (System.nanoTime() - sent) / 1000 : -1);
          }
          return times;
        };
    List<Long> all = new ArrayList<>();
    for (Future<List<Long>> f : threads.invokeAll(Collections.nCopies(clients, client))) {
      all.addAll(f.get());
    }
    double seconds = (System.nanoTime() - start) / 1e9;
    threads.shutdown();
    long failed = all.stream().filter(t -> t < 0).count();
    all.removeIf(t -> t < 0);
    if (all.isEmpty()) {
      throw new IllegalStateException("every " + kind + " failed");
    }
    Collections.sort(all);
    return String.format(
        "{\"kind\":\"%s\",\"clients\":%d,\"requests\":%d,\"failed\":%d,\"requests_per_s\":%.1f,"
            + "\"p50_ms\":%.3f,\"p95_ms\":%.3f,\"p99_ms\":%.3f}",
        kind, clients, all.size(), failed, all.size() / seconds, at(all, 50), at(all, 95), at(all, 99));
  }

  private static double at(List<Long> sorted, int percent) {
    return sorted.get((sorted.size() * percent - 1) / 100) / 1000.0;
  }

  /** Track and artist names as run.py generates them. */
  private static HttpRequest request(String url, String kind, int n, int records) {
    String track = String.format("QZ000%07d", n);
    String artist = "a-" + UUID.nameUUIDFromBytes(("artist " + n % (records / 10)).getBytes());
    var to = HttpRequest.newBuilder();
    return switch (kind) {
      case "GET track" -> to.uri(URI.create(url + "/v1/tracks/t-" + track.toLowerCase())).build();
      case "GET artist tracks" -> to.uri(URI.create(url + "/v1/artists/" + artist + "/tracks")).build();
      default -> to.uri(URI.create(url + "/v1/tracks/put-" + n))
          .header("Content-Type", "application/json")
          .PUT(HttpRequest.BodyPublishers.ofString(
              "{\"isrc\":\"" + track.replace("QZ", "QY") + "\",\"title\":\"Song\",\"artistId\":\"" + artist
                  + "\",\"durationMs\":1000,\"releaseDate\":\"2026-01-01\"}"))
          .build();
    };
  }
}
