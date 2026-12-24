package com.musicdata.ingest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.musicdata.ingest.CatalogFeedProcessor.NormalizedTrack;
import com.musicdata.ingest.CatalogFeedProcessor.Rejected;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class CatalogFeedProcessorTest {

  private static CatalogFeedProcessor.Result result;

  @BeforeAll
  static void processSampleDelivery() {
    var in = CatalogFeedProcessorTest.class.getResourceAsStream("/label-delivery.jsonl");
    result =
        new CatalogFeedProcessor()
            .process(new InputStreamReader(in, StandardCharsets.UTF_8), "incoming/label-delivery.jsonl");
  }

  @Test
  void keepsValidRecordsAndDedupesByIsrcLastWins() {
    assertEquals(2, result.valid().size());
    NormalizedTrack remaster = result.valid().get(1);
    assertEquals("GBAYE0601498", remaster.isrc());
    assertEquals("Second Song (Remastered)", remaster.title());
    assertTrue(remaster.explicit());
  }

  @Test
  void normalizesIsrcTitleAndGenres() {
    NormalizedTrack first = result.valid().get(0);
    assertEquals("USRC17607839", first.isrc());
    assertEquals("t-usrc17607839", first.trackId());
    assertEquals("First Song", first.title());
    assertEquals(List.of("indie", "pop"), first.genres());
  }

  @Test
  void rejectsInvalidLinesWithReasonsAndLineNumbers() {
    List<Rejected> rejected = result.rejected();
    assertEquals(5, rejected.size());
    assertEquals(3, rejected.get(0).lineNumber());
    assertTrue(rejected.get(0).reason().startsWith("invalid ISRC"));
    assertEquals("missing title", rejected.get(1).reason());
    assertTrue(rejected.get(2).reason().startsWith("duration_ms out of range"));
    assertTrue(rejected.get(3).reason().startsWith("invalid release_date"));
    assertTrue(rejected.get(4).reason().startsWith("malformed JSON"));
  }

  /** The loader is tested with the same file. */
  @Test
  void curatedLinesAreAsAgreedWithTheLoader() throws IOException {
    String agreed = Files.readString(Path.of("../contracts/curated-tracks.jsonl"));
    String source = "incoming/labelA/tracks.jsonl";
    try (var in = getClass().getResourceAsStream("/label-delivery.jsonl")) {
      var delivery =
          new CatalogFeedProcessor().process(new InputStreamReader(in, StandardCharsets.UTF_8), source);
      assertEquals(agreed.strip(), CatalogFeedHandler.toJsonLines(delivery.valid()));
    }
  }

  @Test
  void writesJsonLines() {
    String out = CatalogFeedHandler.toJsonLines(result.valid());
    assertEquals(2, out.split("\n").length);
    assertTrue(out.contains("\"trackId\":\"t-usrc17607839\""));
  }

  /** Each case changes one part of a valid line. */
  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      quoteCharacter = '`',
      textBlock =
          """
          "title":"Song"         | "title":7               | title must be text
          "artist_name":"Artist" | "artist_name":null      | missing artist_name
          "duration_ms":210000   | "duration_ms":"210000"  | duration_ms must be a whole number
          "duration_ms":210000   | "duration_ms":210000.9  | duration_ms must be a whole number
          "duration_ms":210000   | "duration_ms":7200001   | duration_ms out of range: 7200001
          "duration_ms":210000   | "x":1                   | duration_ms must be a whole number
          "duration_ms"          | "genres":"pop","duration_ms"   | genres must be a list
          "duration_ms"          | "genres":[1],"duration_ms"     | genres must contain only text
          "duration_ms"          | "explicit":"no","duration_ms"  | explicit must be true or false
          """)
  void rejectsWrongTypes(String valid, String broken, String reason) {
    String line = LambdaTestSupport.track("USRC17607839", "Song");
    assertTrue(line.contains(valid));
    assertRejected(line.replace(valid, broken), reason);
  }

  @Test
  void rejectsLinesThatAreNotOneObject() {
    String track = LambdaTestSupport.track("USRC17607839", "Song");
    assertRejected(track + track, "malformed JSON, or more than one object on the line");
    assertRejected("null", "not a JSON object");
    assertRejected("[1]", "not a JSON object");
  }

  @Test
  void enforcesTheSameLimitsAsCatalogApi() {
    assertEquals(1, process(LambdaTestSupport.track("USRC17607839", "x".repeat(500))).valid().size());
    assertRejected(
        LambdaTestSupport.track("USRC17607839", "x".repeat(501)),
        "title is longer than 500 characters");
    String genres =
        java.util.stream.IntStream.range(0, 21)
            .mapToObj(n -> "\"g" + n + "\"")
            .collect(java.util.stream.Collectors.joining(",", "\"genres\":[", "],\"isrc\""));
    assertRejected(
        LambdaTestSupport.track("USRC17607839", "Song").replace("\"isrc\"", genres),
        "more than 20 genres");
  }

  @Test
  void acceptsAByteOrderMark() {
    assertEquals(
        1, process("\uFEFF" + LambdaTestSupport.track("USRC17607839", "Song")).valid().size());
  }

  private static CatalogFeedProcessor.Result process(String text) {
    return new CatalogFeedProcessor().process(new StringReader(text), "incoming/a.jsonl");
  }

  private static void assertRejected(String line, String reason) {
    var r = process(line);
    assertEquals(0, r.valid().size());
    assertEquals(List.of(new Rejected(1, reason, line)), r.rejected());
  }
}
