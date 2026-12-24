package com.musicdata.ingest;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Validates and normalizes a label's catalog delivery (JSON Lines, one track per line).
 *
 * <ul>
 *   <li>ISRCs are upper-cased with hyphens removed, then format-checked.
 *   <li>The track id is <b>derived from the ISRC</b>, so re-delivering a file is idempotent.
 *   <li>Duplicate ISRCs within a delivery: the last occurrence wins.
 *   <li>Invalid lines are kept with a reason so they can be quarantined, not silently dropped.
 *   <li>Limits match catalog-api's TrackRequest, so an accepted track is one the API would accept.
 * </ul>
 *
 * <p>Pure logic, no AWS calls: unit-tested without mocks.
 */
public final class CatalogFeedProcessor {

  private static final Pattern ISRC = Pattern.compile("^[A-Z]{2}[A-Z0-9]{3}\\d{7}$");
  private static final long MAX_DURATION_MS = 2 * 60 * 60 * 1000L;
  private static final int MAX_TITLE_LENGTH = 500;
  private static final int MAX_GENRES = 20;

  /** Millions of short bad lines would run the function out of memory on every retry. */
  static final int MAX_REJECTED = 10_000;

  static final ObjectMapper MAPPER =
      new ObjectMapper()
          .setSerializationInclusion(JsonInclude.Include.NON_NULL)
          // Without this, a second object on the same line would be dropped silently.
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

  public record NormalizedTrack(
      String trackId,
      String isrc,
      String title,
      String artistName,
      long durationMs,
      String releaseDate,
      List<String> genres,
      boolean explicit,
      String sourceFile) {}

  public record Rejected(int lineNumber, String reason, String rawLine) {}

  public record Result(List<NormalizedTrack> valid, List<Rejected> rejected) {}

  public Result process(Reader input, String sourceFile) {
    Map<String, NormalizedTrack> byIsrc = new LinkedHashMap<>();
    List<Rejected> rejected = new ArrayList<>();
    try (BufferedReader reader = new BufferedReader(input)) {
      String line;
      int lineNumber = 0;
      while ((line = reader.readLine()) != null) {
        lineNumber++;
        if (lineNumber == 1 && line.startsWith("\uFEFF")) {
          line = line.substring(1); // byte-order mark, added by some Windows tools
        }
        if (line.isBlank()) {
          continue;
        }
        try {
          NormalizedTrack track = normalize(MAPPER.readTree(line), sourceFile);
          byIsrc.remove(track.isrc()); // re-insert so "last wins" also keeps file order
          byIsrc.put(track.isrc(), track);
        } catch (InvalidRecordException e) {
          rejected.add(new Rejected(lineNumber, e.getMessage(), line));
        } catch (IOException e) {
          rejected.add(new Rejected(lineNumber, "malformed JSON, or more than one object on the line", line));
        }
        if (rejected.size() > MAX_REJECTED) {
          throw new RejectedFileException(
              "more than " + MAX_REJECTED + " lines were rejected; line " + lineNumber + ": "
                  + rejected.get(MAX_REJECTED).reason());
        }
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return new Result(List.copyOf(byIsrc.values()), List.copyOf(rejected));
  }

  static NormalizedTrack normalize(JsonNode node, String sourceFile) {
    if (!node.isObject()) {
      throw new InvalidRecordException("not a JSON object");
    }
    String isrc = text(node, "isrc").replace("-", "").toUpperCase(Locale.ROOT);
    if (!ISRC.matcher(isrc).matches()) {
      throw new InvalidRecordException("invalid ISRC: " + isrc);
    }
    String title = text(node, "title").strip();
    if (title.isEmpty()) {
      throw new InvalidRecordException("missing title");
    }
    if (title.length() > MAX_TITLE_LENGTH) {
      throw new InvalidRecordException("title is longer than " + MAX_TITLE_LENGTH + " characters");
    }
    String artist = text(node, "artist_name").strip();
    if (artist.isEmpty()) {
      throw new InvalidRecordException("missing artist_name");
    }
    JsonNode durationNode = node.path("duration_ms");
    if (!durationNode.isIntegralNumber() || !durationNode.canConvertToLong()) {
      throw new InvalidRecordException("duration_ms must be a whole number");
    }
    long duration = durationNode.asLong();
    if (duration <= 0 || duration > MAX_DURATION_MS) {
      throw new InvalidRecordException("duration_ms out of range: " + duration);
    }
    String releaseDate = text(node, "release_date");
    try {
      LocalDate.parse(releaseDate);
    } catch (DateTimeParseException e) {
      throw new InvalidRecordException("invalid release_date: " + releaseDate);
    }
    JsonNode explicit = node.path("explicit");
    if (!isAbsent(explicit) && !explicit.isBoolean()) {
      throw new InvalidRecordException("explicit must be true or false");
    }
    JsonNode genreList = node.path("genres");
    if (!isAbsent(genreList) && !genreList.isArray()) {
      throw new InvalidRecordException("genres must be a list");
    }
    TreeSet<String> genres = new TreeSet<>();
    genreList.forEach(g -> {
      if (!g.isTextual()) {
        throw new InvalidRecordException("genres must contain only text");
      }
      String genre = g.asText().strip().toLowerCase(Locale.ROOT);
      if (!genre.isEmpty()) {
        genres.add(genre);
      }
    });
    if (genres.size() > MAX_GENRES) {
      throw new InvalidRecordException("more than " + MAX_GENRES + " genres");
    }
    return new NormalizedTrack(
        "t-" + isrc.toLowerCase(Locale.ROOT),
        isrc,
        title,
        artist,
        duration,
        releaseDate,
        List.copyOf(genres),
        explicit.asBoolean(false),
        sourceFile);
  }

  private static String text(JsonNode node, String field) {
    JsonNode value = node.path(field);
    if (isAbsent(value)) {
      return "";
    }
    if (!value.isTextual()) {
      throw new InvalidRecordException(field + " must be text");
    }
    return value.asText();
  }

  private static boolean isAbsent(JsonNode value) {
    return value.isMissingNode() || value.isNull();
  }

  /** The delivery as a whole is unusable. Retrying cannot help. */
  static final class RejectedFileException extends RuntimeException {
    RejectedFileException(String message) {
      super(message);
    }
  }

  static final class InvalidRecordException extends RuntimeException {
    InvalidRecordException(String message) {
      super(message);
    }
  }
}
