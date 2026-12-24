package com.musicdata.catalog.service;

import com.datastax.oss.driver.api.core.CqlSession;
import com.datastax.oss.driver.api.core.DriverException;
import com.datastax.oss.driver.api.core.config.DefaultDriverOption;
import com.datastax.oss.driver.api.core.config.DriverConfigLoader;
import com.datastax.oss.driver.api.core.cql.BatchStatement;
import com.datastax.oss.driver.api.core.cql.BatchStatementBuilder;
import com.datastax.oss.driver.api.core.cql.BatchType;
import com.datastax.oss.driver.api.core.cql.BatchableStatement;
import com.datastax.oss.driver.api.core.cql.DefaultBatchType;
import com.datastax.oss.driver.api.core.cql.PreparedStatement;
import com.datastax.oss.driver.api.core.cql.Row;
import com.datastax.oss.driver.api.core.cql.SimpleStatement;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.LongStream;

/**
 * Compares ways to use Cassandra, one question at a time. <b>Empties the catalog tables.</b>
 *
 * <pre>./gradlew :catalog-api:databaseBenchmark --args="results.jsonl"</pre>
 */
public class DatabaseBenchmark {

  private static final int REPEATS = 3;
  private static final int SECONDS = 5;
  private static final LocalDate DAY = LocalDate.parse("2026-09-01");

  /** What one new track writes, as in {@link CatalogService}. */
  private static final List<String> INSERTS =
      List.of(
          "INSERT INTO tracks (track_id, isrc, title, artist_id, album_id, duration_ms,"
              + " release_date, genres, explicit) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
          "INSERT INTO tracks_by_artist (artist_id, release_date, track_id, title, isrc,"
              + " duration_ms) VALUES (?, ?, ?, ?, ?, ?)",
          "INSERT INTO artist_rows_by_track (track_id, artist_id, release_date) VALUES (?, ?, ?)",
          "INSERT INTO artists (artist_id, name) VALUES (?, ?)");

  private static final AtomicLong NEXT = new AtomicLong();

  private final CqlSession session;
  private final List<PreparedStatement> inserts;
  private final PrintStream out;

  private DatabaseBenchmark(CqlSession session, PrintStream out) {
    this.session = session;
    this.inserts = INSERTS.stream().map(session::prepare).toList();
    this.out = out;
  }

  public static void main(String[] args) throws Exception {
    try (CqlSession session = connect(1);
        PrintStream out = new PrintStream(Files.newOutputStream(Path.of(args[0])), true)) {
      DatabaseBenchmark benchmark = new DatabaseBenchmark(session, out);
      benchmark.environment();
      for (int repeat = 0; repeat <= REPEATS; repeat++) { // 0 is the warm-up, and is not reported
        benchmark.waysToWriteOneTrack(repeat);
        benchmark.tracksInOneBatch(repeat);
        benchmark.hotArtist(repeat);
        benchmark.contestedIsrc(repeat);
        benchmark.connections(repeat);
      }
      benchmark.partitionSpread();
      benchmark.artistPartitionSize();
    }
  }

  private static CqlSession connect(int connections) {
    return CqlSession.builder()
        .withKeyspace("music_catalog")
        .withLocalDatacenter("datacenter1")
        .withConfigLoader(
            DriverConfigLoader.programmaticBuilder()
                .withDuration(DefaultDriverOption.REQUEST_TIMEOUT, Duration.ofSeconds(20))
                .withString(DefaultDriverOption.REQUEST_CONSISTENCY, "LOCAL_QUORUM")
                .withString(DefaultDriverOption.REQUEST_SERIAL_CONSISTENCY, "LOCAL_SERIAL")
                .withInt(DefaultDriverOption.CONNECTION_POOL_LOCAL_SIZE, connections)
                // Cassandra warns about every batch over 5 KB. Writing that down would be timed too.
                .withBoolean(DefaultDriverOption.REQUEST_LOG_WARNINGS, false)
                .build())
        .build();
  }

  // --- Experiments ------------------------------------------------------------------------------

  /** Is a logged batch worth it, and what does preparing it save? */
  private void waysToWriteOneTrack(int repeat) throws Exception {
    List<String> ways =
        shuffled(
            repeat, "logged batch, not prepared", "logged batch", "unlogged batch", "no batch");
    for (String way : ways) {
      empty();
      measure(repeat, "write one track", way, 16, 1, () -> {
        long n = NEXT.getAndIncrement();
        String artist = "a" + n % 1000;
        switch (way) {
          case "logged batch, not prepared" -> {
            BatchStatementBuilder batch = BatchStatement.builder(DefaultBatchType.LOGGED);
            for (int i = 0; i < INSERTS.size(); i++) {
              batch.addStatement(SimpleStatement.newInstance(INSERTS.get(i), values(i, n, artist)));
            }
            session.execute(batch.build());
          }
          case "logged batch" -> session.execute(batch(DefaultBatchType.LOGGED, n, 1, artist));
          case "unlogged batch" -> session.execute(batch(DefaultBatchType.UNLOGGED, n, 1, artist));
          default ->
              CompletableFuture.allOf(
                      statements(n, artist).stream()
                          .map(s -> session.executeAsync(s).toCompletableFuture())
                          .toArray(CompletableFuture[]::new))
                  .join();
        }
      });
    }
  }

  /** What happens if one batch holds many tracks? */
  private void tracksInOneBatch(int repeat) throws Exception {
    for (String size : shuffled(repeat, "1", "5", "20", "50", "100", "500")) {
      empty();
      int tracks = Integer.parseInt(size);
      measure(repeat, "tracks per logged batch", size, 8, tracks, () -> {
        long first = NEXT.getAndAdd(tracks);
        session.execute(batch(DefaultBatchType.LOGGED, first, tracks, null));
      });
    }
  }

  /** Do many simultaneous imports for one artist get in each other's way? */
  private void hotArtist(int repeat) throws Exception {
    for (String artists : shuffled(repeat, "1", "1000")) {
      empty();
      int count = Integer.parseInt(artists);
      measure(repeat, "artists written at once", artists, 32, 1, () -> {
        long n = NEXT.getAndIncrement();
        session.execute(batch(DefaultBatchType.LOGGED, n, 1, "a" + n % count));
      });
    }
  }

  /** What do many claims of the same ISRC cost, compared with different ones? */
  private void contestedIsrc(int repeat) throws Exception {
    PreparedStatement claim =
        session.prepare("INSERT INTO tracks_by_isrc (isrc, track_id) VALUES (?, ?) IF NOT EXISTS");
    PreparedStatement plain =
        session.prepare("INSERT INTO tracks_by_isrc (isrc, track_id) VALUES (?, ?)");
    for (String kind :
        shuffled(repeat, "plain insert", "claim, different ISRCs", "claim, one ISRC")) {
      empty();
      measure(repeat, "claim an ISRC", kind, 16, 1, () -> {
        long n = NEXT.getAndIncrement();
        String isrc = kind.equals("claim, one ISRC") ? "QZABC0000000" : isrc(n);
        session.execute((kind.equals("plain insert") ? plain : claim).bind(isrc, "t" + n));
      });
    }
  }

  /** Does the driver need more than its one connection for each node? */
  private void connections(int repeat) throws Exception {
    empty();
    int rows = 10_000;
    insertAll(rows, n -> statements(n, "a" + n % 1000).get(0));
    for (int threads : new int[] {8, 32, 128}) {
      for (String size : shuffled(repeat, "1", "2", "4", "8")) {
        try (CqlSession own = connect(Integer.parseInt(size))) {
          PreparedStatement read = own.prepare("SELECT * FROM tracks WHERE track_id = ?");
          Random random = new Random(repeat);
          long[] ids = random.longs(4096, NEXT.get() - rows, NEXT.get()).toArray();
          AtomicLong i = new AtomicLong();
          measure(repeat, "connections", size, threads, 1, () -> {
            long id = ids[(int) (i.getAndIncrement() % ids.length)];
            if (own.execute(read.bind("t" + id)).one() == null) {
              throw new IllegalStateException("t" + id + " is missing");
            }
          });
        }
      }
    }
  }

  /** Do the partition keys spread rows evenly? Counted over 12 equal parts of the token range. */
  private void partitionSpread() throws Exception {
    empty();
    int tracks = 100_000;
    int artists = 10_000;
    long first = NEXT.get();
    insertAll(tracks, n -> SimpleStatement.newInstance(
        "INSERT INTO tracks (track_id, title) VALUES (?, 'x')", "t-" + isrc(n).toLowerCase()));
    long[] byTrack = new long[12];
    for (Row row : session.execute("SELECT token(track_id) FROM tracks")) {
      byTrack[part(row.getLong(0))]++;
    }
    insertAll(artists, n -> SimpleStatement.newInstance(
        "INSERT INTO artists (artist_id, name) VALUES (?, 'x')", "a" + (n - first - tracks)));
    long[] equal = new long[12];
    long[] skewed = new long[12];
    double harmonic = IntStream.rangeClosed(1, artists).mapToDouble(r -> 1.0 / r).sum();
    for (Row row : session.execute("SELECT artist_id, token(artist_id) FROM artists")) {
      int rank = Integer.parseInt(row.getString(0).substring(1)) + 1;
      int part = part(row.getLong(1));
      equal[part] += tracks / artists;
      skewed[part] += Math.round(tracks / harmonic / rank); // Zipf: rank 1 has the most tracks
    }
    spread("tracks by track_id", byTrack);
    spread("tracks_by_artist, artists of equal size", equal);
    spread("tracks_by_artist, artist sizes follow Zipf's law", skewed);
    print("{\"question\":\"largest artist under Zipf's law\",\"option\":\"100000 tracks, 10000 artists\","
        + "\"rows\":%d}".formatted(Math.round(tracks / harmonic)));
  }

  /** How large may one artist get before reading a page of 50 slows down? */
  private void artistPartitionSize() throws Exception {
    empty();
    String columns = "SELECT * FROM tracks_by_artist WHERE artist_id = ?";
    PreparedStatement firstPage = session.prepare(columns + " LIMIT 50");
    PreparedStatement laterPage = session.prepare(columns + " AND release_date < ? LIMIT 50");
    PreparedStatement skipping = session.prepare(columns + " LIMIT ?");
    PreparedStatement insert = inserts.get(1);
    int[] sizes = {100, 1_000, 10_000, 100_000, 500_000};
    for (int size : sizes) {
      long first = NEXT.get();
      insertAll(size, n -> insert.bind(
          "size" + size, DAY.minusDays((n - first) / 10), "t" + n, "A title of normal length",
          isrc(n), 200_000L));
    }
    // From files, as it would be after a while, and not from memory
    Process flush =
        new ProcessBuilder(
                "docker", "exec", "benchmark-cassandra", "sh", "-c",
                "nodetool flush && nodetool compact music_catalog tracks_by_artist"
                    + " && nodetool tablestats music_catalog.tracks_by_artist")
            .inheritIO()
            .start();
    if (flush.waitFor() != 0) {
      throw new IllegalStateException("could not write the table to disk");
    }
    for (int repeat = 0; repeat <= REPEATS; repeat++) {
      for (int size : sizes) {
        String artist = "size" + size;
        LocalDate middle = DAY.minusDays(size / 20 - 1);
        measure(repeat, "first page, by tracks of the artist", "" + size, 8, 1,
            () -> page(session.execute(firstPage.bind(artist)).all()));
        measure(repeat, "middle page, by tracks of the artist", "" + size, 8, 1,
            () -> page(session.execute(laterPage.bind(artist, middle)).all()));
        if (size <= 10_000) { // what a page number would need: read everything before it
          measure(repeat, "middle page by skipping, by tracks of the artist", "" + size, 8, 1,
              () -> page(session.execute(skipping.bind(artist, size / 2 + 50)).all()));
        }
      }
    }
  }

  private static void page(List<Row> rows) {
    if (rows.size() < 40) { // the smallest artist has 100 tracks, and its middle page 40 or more
      throw new IllegalStateException("short page: " + rows.size());
    }
  }

  // --- Data -------------------------------------------------------------------------------------

  private static String isrc(long n) {
    return "QZ%03d%07d".formatted(n / 10_000_000 % 1000, n % 10_000_000);
  }

  private static Object[] values(int insert, long n, String artist) {
    String track = "t" + n;
    String title = "A title of normal length";
    return switch (insert) {
      case 0 -> new Object[] {
        track, isrc(n), title, artist, null, 200_000L, DAY, Set.of("pop", "rock"), false};
      case 1 -> new Object[] {artist, DAY, track, title, isrc(n), 200_000L};
      case 2 -> new Object[] {track, artist, DAY};
      default -> new Object[] {artist, "The Name of an Artist"};
    };
  }

  private List<BatchableStatement<?>> statements(long n, String artist) {
    List<BatchableStatement<?>> all = new ArrayList<>();
    for (int i = 0; i < inserts.size(); i++) {
      all.add(inserts.get(i).bind(values(i, n, artist)));
    }
    return all;
  }

  private BatchStatement batch(BatchType type, long first, int tracks, String artist) {
    BatchStatementBuilder batch = BatchStatement.builder(type);
    for (long n = first; n < first + tracks; n++) {
      statements(n, artist == null ? "a" + n % 1000 : artist).forEach(batch::addStatement);
    }
    return batch.build();
  }

  private interface Insert {
    com.datastax.oss.driver.api.core.cql.Statement<?> of(long n);
  }

  private void insertAll(int count, Insert insert) throws InterruptedException {
    Semaphore free = new Semaphore(128);
    LongAdder failed = new LongAdder();
    for (int i = 0; i < count; i++) {
      free.acquire();
      session
          .executeAsync(insert.of(NEXT.getAndIncrement()))
          .whenComplete(
              (r, e) -> {
                if (e != null) {
                  failed.increment();
                }
                free.release();
              });
    }
    free.acquire(128);
    if (failed.sum() > 0) {
      throw new IllegalStateException(failed.sum() + " inserts failed");
    }
  }

  private void empty() {
    for (String table :
        List.of("tracks", "tracks_by_artist", "tracks_by_isrc", "artist_rows_by_track", "artists")) {
      session.execute("TRUNCATE " + table);
    }
  }

  // --- Measuring --------------------------------------------------------------------------------

  private interface Operation {
    void run();
  }

  /** Each thread waits for its answer before the next request. The first second is not counted. */
  private void measure(
      int repeat, String question, String option, int threads, int tracks, Operation operation)
      throws Exception {
    int seconds = repeat == 0 ? 1 : SECONDS;
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    LongAdder failed = new LongAdder();
    List<String> errors = Collections.synchronizedList(new ArrayList<>());
    long start = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
    long end = start + TimeUnit.SECONDS.toNanos(seconds);
    List<Future<long[]>> running = new ArrayList<>();
    for (int t = 0; t < threads; t++) {
      running.add(pool.submit(() -> {
        LongStream.Builder micros = LongStream.builder();
        for (long sent = System.nanoTime(); sent < end; sent = System.nanoTime()) {
          try {
            operation.run();
          } catch (DriverException e) {
            failed.increment();
            if (errors.isEmpty()) {
              errors.add(e.getClass().getSimpleName() + ": " + e.getMessage());
            }
            continue;
          }
          if (sent >= start) {
            micros.add((System.nanoTime() - sent) / 1000);
          }
        }
        return micros.build().toArray();
      }));
    }
    List<long[]> results = new ArrayList<>();
    for (Future<long[]> f : running) {
      results.add(f.get());
    }
    pool.shutdown();
    if (repeat == 0) {
      return;
    }
    long[] all = results.stream().flatMapToLong(Arrays::stream).sorted().toArray();
    print(
        "{\"question\":\"%s\",\"option\":\"%s\",\"repeat\":%d,\"threads\":%d,\"requests\":%d,\"failed\":%d,"
                .formatted(question, option, repeat, threads, all.length, failed.sum())
            + "\"requests_per_s\":%.0f,\"tracks_per_s\":%.0f,"
                .formatted(all.length / (double) seconds, all.length * (double) tracks / seconds)
            + (all.length < 100
                ? "\"p50_us\":null,\"p95_us\":null,\"p99_us\":null"
                : "\"p50_us\":%d,\"p95_us\":%d,\"p99_us\":%d"
                    .formatted(at(all, 50), at(all, 95), at(all, 99)))
            + ",\"error\":%s}"
                .formatted(errors.isEmpty() ? "null" : "\"" + errors.get(0).replace('"', '\'') + "\""));
  }

  private static long at(long[] sorted, int percent) {
    return sorted[(int) (((long) sorted.length * percent - 1) / 100)];
  }

  private static int part(long token) {
    return (int) Math.min(11, (token / 2.0 + Math.pow(2, 62)) / (Math.pow(2, 63) / 12));
  }

  private void spread(String what, long[] parts) {
    double mean = Arrays.stream(parts).average().orElseThrow();
    print(
        "{\"question\":\"partition spread\",\"option\":\"%s\",\"rows_in_each_part\":%s,\"fullest_to_mean\":%.3f}"
            .formatted(what, Arrays.toString(parts), Arrays.stream(parts).max().orElseThrow() / mean));
  }

  private static List<String> shuffled(int repeat, String... options) {
    List<String> list = new ArrayList<>(List.of(options));
    Collections.shuffle(list, new Random(repeat));
    return list;
  }

  private void environment() throws Exception {
    String cpu =
        Files.readAllLines(Path.of("/proc/cpuinfo")).stream()
            .filter(l -> l.startsWith("model name"))
            .map(l -> l.replaceFirst(".*: ", ""))
            .findFirst()
            .orElse("?");
    String memory = Files.readAllLines(Path.of("/proc/meminfo")).get(0).replaceAll("\\s+", " ");
    Row node = session.execute("SELECT release_version FROM system.local").one();
    print(
        List.of(
                "\"question\":\"environment\"",
                "\"date\":\"" + Instant.now() + "\"",
                "\"cpu\":\"" + cpu + "\"",
                "\"logical_cpus\":" + Runtime.getRuntime().availableProcessors(),
                "\"memory\":\"" + memory + "\"",
                "\"os\":\"" + System.getProperty("os.version") + "\"",
                "\"java\":\"" + System.getProperty("java.vm.version") + "\"",
                "\"cassandra\":\"" + node.getString(0) + "\"",
                "\"driver\":\"" + CqlSession.class.getPackage().getImplementationVersion() + "\"",
                "\"commit\":\"" + System.getenv("GITHUB_SHA") + "\"",
                "\"github_run\":\"" + System.getenv("GITHUB_RUN_ID") + "\"")
            .stream()
            .collect(Collectors.joining(",", "{", "}")));
  }

  private void print(String json) {
    out.println(json);
    System.out.println(json);
  }
}
