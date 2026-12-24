package com.musicdata.loader;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Progress of one file into one API, kept as a small JSON file that a person can also read. */
final class ImportState {

  enum Status { RUNNING, COMPLETED, FAILED }

  record Rejection(int line, String trackId, String reason) {}

  /** Every rejection is counted. Only the first ones are listed, since the file is rewritten often. */
  static final int MAX_LISTED_REJECTIONS = 1000;

  public String source;
  public String api;
  public String version;
  /** In the logs of every service. The first is for this version of the file, wherever it goes. */
  public String correlationId;
  /** The second is for this import of it, however often it is continued. */
  public String importId = UUID.randomUUID().toString();
  public Status status = Status.RUNNING;
  /** Lines finished. A restarted import continues after this one. */
  public int linesDone;
  public int imported;
  public int duplicates;
  /** Not sent or not stored because the catalog, or a later line, has a newer version. */
  public int outdated;
  public int rejected;
  public List<Rejection> rejections = new ArrayList<>();
  public String error;
  public String updatedAt;

  void reject(Rejection rejection) {
    rejected++;
    if (rejections.size() < MAX_LISTED_REJECTIONS) {
      rejections.add(rejection);
    }
  }

  /**
   * The saved progress, or a new start if there is none or the file has changed since. Progress that
   * cannot be read, such as after a power cut, also means a new start: importing again is safe.
   */
  static ImportState load(Path dir, CuratedSource.Item item, String api) throws IOException {
    Path file = file(dir, item.name(), api);
    if (Files.exists(file)) {
      try {
        ImportState saved = CuratedTrack.MAPPER.readValue(file.toFile(), ImportState.class);
        if (saved != null && item.version().equals(saved.version)) {
          return saved;
        }
      } catch (JsonProcessingException e) {
        System.err.println(item.name() + ": the saved progress is damaged, starting again");
      }
    }
    ImportState fresh = new ImportState();
    fresh.source = item.name();
    fresh.api = api;
    fresh.version = item.version();
    return fresh;
  }

  /** Replaces the file in one step, so a crash leaves either the old progress or the new. */
  void save(Path dir) throws IOException {
    updatedAt = Instant.now().toString();
    Path file = file(dir, source, api);
    Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
    Files.write(
        temporary,
        CuratedTrack.MAPPER
            .writer()
            .with(SerializationFeature.INDENT_OUTPUT)
            .writeValueAsBytes(this));
    Files.move(
        temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
  }

  /** The API is part of the name: a file imported into one catalog is still new to another. */
  static Path file(Path dir, String source, String api) {
    byte[] key = (api + "\n" + source).getBytes(StandardCharsets.UTF_8);
    return dir.resolve(UUID.nameUUIDFromBytes(key) + ".json");
  }
}
