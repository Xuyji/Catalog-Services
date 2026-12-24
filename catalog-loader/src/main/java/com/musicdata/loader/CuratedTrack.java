package com.musicdata.loader;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Turns one line of a curated file into one item of catalog-api's {@code POST /v1/tracks/batch}.
 *
 * <p>The ingestion function has already checked these files, but a file can also be local or edited
 * by hand, so the main rules are checked again here. The API checks all of them.
 */
final class CuratedTrack {

  private static final Pattern ISRC = Pattern.compile("^[A-Z]{2}[A-Z0-9]{3}\\d{7}$");
  private static final long MAX_DURATION_MS = 7_200_000;

  static final ObjectMapper MAPPER =
      new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

  private CuratedTrack() {}

  /**
   * @throws InvalidRecordException if the line cannot be imported
   */
  static ObjectNode toImportItem(String line) {
    JsonNode in;
    try {
      in = MAPPER.readTree(line);
    } catch (JsonProcessingException e) {
      throw new InvalidRecordException("malformed JSON");
    }
    String isrc = text(in, "isrc");
    require(ISRC.matcher(isrc).matches(), "invalid isrc: " + isrc);
    String trackId = text(in, "trackId");
    // The id comes from the ISRC, which is what makes a second import an update and not a copy.
    require(trackId.equals("t-" + isrc.toLowerCase(Locale.ROOT)), "trackId does not match the isrc");
    String title = text(in, "title");
    require(title.length() <= 500, "title is longer than 500 characters");
    String artistName = text(in, "artistName");
    JsonNode duration = in.path("durationMs");
    require(
        duration.isIntegralNumber()
            && duration.canConvertToLong()
            && duration.asLong() > 0
            && duration.asLong() <= MAX_DURATION_MS,
        "durationMs must be a whole number from 1 to " + MAX_DURATION_MS);
    String releaseDate = text(in, "releaseDate");
    try {
      LocalDate.parse(releaseDate);
    } catch (DateTimeParseException e) {
      throw new InvalidRecordException("invalid releaseDate: " + releaseDate);
    }
    JsonNode genres = in.path("genres");
    require(genres.isArray() && genres.size() <= 20, "genres must be a list of up to 20");
    genres.forEach(g -> require(g.isTextual() && !g.asText().isBlank(), "genres must contain text"));
    require(in.path("explicit").isBoolean(), "explicit must be true or false");

    ObjectNode item = MAPPER.createObjectNode();
    item.put("trackId", trackId);
    item.put("artistName", artistName);
    ObjectNode track = item.putObject("track"); // the body of PUT /v1/tracks/{trackId}
    track.put("isrc", isrc);
    track.put("title", title);
    track.put("artistId", artistId(artistName));
    track.put("durationMs", duration.asLong());
    track.put("releaseDate", releaseDate);
    track.set("genres", genres);
    track.put("explicit", in.path("explicit").asBoolean());
    // Not sent: sourceFile has no place in the API, and curated files have no albumId.
    return item;
  }

  /**
   * Deliveries name an artist but give no id. The same name always gives the same id, ignoring case
   * and spacing.
   *
   * <p>shortcut: two artists who share a name share an id, and one artist spelled two ways gets two.
   * Use a label's own artist id, such as an ISNI, if deliveries ever carry one.
   */
  static String artistId(String name) {
    String key =
        Normalizer.normalize(name, Normalizer.Form.NFKC)
            .strip()
            .replaceAll("\\s+", " ")
            .toLowerCase(Locale.ROOT);
    return "a-" + UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8));
  }

  private static String text(JsonNode in, String field) {
    JsonNode value = in.path(field);
    require(value.isTextual() && !value.asText().isBlank(), field + " must be text");
    return value.asText();
  }

  private static void require(boolean ok, String reason) {
    if (!ok) {
      throw new InvalidRecordException(reason);
    }
  }

  static final class InvalidRecordException extends RuntimeException {
    InvalidRecordException(String message) {
      super(message);
    }
  }
}
