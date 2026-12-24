package com.musicdata.loader;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import software.amazon.awssdk.services.s3.S3Client;

/** Where curated files come from: S3, or a local file or folder during development. */
interface CuratedSource {

  interface Reader {
    Content read() throws IOException;
  }

  /**
   * @param deliveredAt decides which of two files with the same track is newer
   * @param correlationId the ingestion function's id for this version of the file
   */
  record Content(byte[] bytes, Instant deliveredAt, String correlationId) {}

  /** {@code version} changes whenever the file is written again. */
  record Item(String name, String version, Instant modified, Reader content) {}

  /** Oldest first. The API orders tracks itself, so this only avoids sending outdated ones. */
  List<Item> list() throws IOException;

  Comparator<Item> OLDEST_FIRST = Comparator.comparing(Item::modified).thenComparing(Item::name);

  /**
   * @param uri {@code s3://bucket/key} for one file, or ending in {@code /} for everything under it
   */
  static CuratedSource s3(S3Client s3, String uri) {
    String path = uri.substring("s3://".length());
    int slash = path.indexOf('/');
    if (slash < 1) {
      throw new IllegalArgumentException("expected s3://bucket/key or s3://bucket/folder/: " + uri);
    }
    String bucket = path.substring(0, slash);
    String prefix = path.substring(slash + 1);
    boolean folder = prefix.isEmpty() || prefix.endsWith("/");
    return () ->
        s3.listObjectsV2Paginator(b -> b.bucket(bucket).prefix(prefix)).contents().stream()
            .filter(o -> folder ? !o.key().endsWith("/") : o.key().equals(prefix))
            .map(
                o ->
                    new Item(
                        "s3://" + bucket + "/" + o.key(),
                        // The same content delivered again has the same ETag, but a new time.
                        o.eTag() + " " + o.lastModified(),
                        o.lastModified(),
                        () -> {
                          // ifMatch: fail if the file was replaced after it was listed.
                          var response =
                              s3.getObjectAsBytes(
                                  g -> g.bucket(bucket).key(o.key()).ifMatch(o.eTag()));
                          var metadata = response.response().metadata();
                          String time = metadata.get("delivered-at");
                          return new Content(
                              response.asByteArray(),
                              time == null ? o.lastModified() : Instant.parse(time),
                              metadata.getOrDefault(
                                  "correlation-id", ownId(o.key() + o.eTag() + o.lastModified())));
                        }))
            .sorted(OLDEST_FIRST)
            .toList();
  }

  static CuratedSource local(Path path) {
    return () -> {
      List<Item> items = new ArrayList<>();
      try (Stream<Path> files = Files.walk(path)) {
        for (Path file : (Iterable<Path>) files.filter(Files::isRegularFile)::iterator) {
          Instant modified = Files.getLastModifiedTime(file).toInstant();
          String name = file.toRealPath().toString();
          String version = sha256(file) + " " + modified;
          items.add(
              new Item(
                  name,
                  version,
                  modified,
                  () -> new Content(Files.readAllBytes(file), modified, ownId(name + version))));
        }
      }
      items.sort(OLDEST_FIRST);
      return items;
    };
  }

  /** For files that did not come from the ingestion function. */
  private static String ownId(String version) {
    return UUID.nameUUIDFromBytes(version.getBytes(StandardCharsets.UTF_8)).toString();
  }

  private static String sha256(Path file) throws IOException {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      try (InputStream in = new DigestInputStream(Files.newInputStream(file), digest)) {
        in.transferTo(OutputStream.nullOutputStream());
      }
      return HexFormat.of().formatHex(digest.digest());
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e); // every JDK has SHA-256
    }
  }
}
