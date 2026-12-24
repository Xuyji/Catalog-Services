package com.musicdata.loader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.musicdata.ingest.IngestOutput;
import com.musicdata.loader.CuratedTrack.InvalidRecordException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class CuratedTrackTest {

  static final String VALID =
      """
      {"trackId":"t-usrc17607839","isrc":"USRC17607839","title":"Song","artistName":"Sample Band",\
      "durationMs":1000,"releaseDate":"2026-09-01","genres":["pop"],"explicit":false}""";

  @Test
  void mapsWhatTheIngestionFunctionWritesToWhatTheApiTakes() throws Exception {
    String curated =
        IngestOutput.curated(
            """
            {"isrc":"us-rc1-76-07839","title":" Söng ","artist_name":"Sample Band",\
            "duration_ms":215000,"release_date":"2026-09-01","genres":["Pop","indie"],"explicit":true}""");

    assertEquals(
        CuratedTrack.MAPPER.readTree(
            """
            {"trackId":"t-usrc17607839","artistName":"Sample Band","track":{"isrc":"USRC17607839",
             "title":"Söng","artistId":"a-68ed608e-8ed0-3b2a-b981-ef667c731c05","durationMs":215000,
             "releaseDate":"2026-09-01","genres":["indie","pop"],"explicit":true}}"""),
        CuratedTrack.MAPPER.readTree(CuratedTrack.toImportItem(curated).toString()));
  }

  @Test
  void artistIdIgnoresCaseAndSpacingOnly() {
    String id = CuratedTrack.artistId("Sample Band");
    assertEquals(id, CuratedTrack.artistId("  SAMPLE   band "));
    assertNotEquals(id, CuratedTrack.artistId("Sample Bands"));
    assertNotEquals(CuratedTrack.artistId("東京"), CuratedTrack.artistId("大阪"));
    // Stored in the catalog, so it must never change between versions.
    assertEquals("a-68ed608e-8ed0-3b2a-b981-ef667c731c05", id);
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "\"USRC17607839\"     | \"usrc17607839\"  | invalid isrc",
        "\"t-usrc17607839\"   | \"t-other\"       | trackId does not match",
        "\"Song\"             | \" \"             | title must be text",
        "\"Sample Band\"      | null              | artistName must be text",
        "1000                 | 0                 | durationMs",
        "1000                 | \"1000\"          | durationMs",
        "1000                 | 7200001           | durationMs",
        "2026-09-01           | 2026-02-30        | invalid releaseDate",
        "[\"pop\"]            | \"pop\"           | genres",
        "[\"pop\"]            | [1]               | genres",
        "false                | \"no\"            | explicit",
        "}                    | }{}               | malformed JSON"
      })
  void rejectsWhatTheApiWouldNotStore(String from, String to, String reason) {
    String line = VALID.replace(from, to);
    assertNotEquals(VALID, line);
    var e = assertThrows(InvalidRecordException.class, () -> CuratedTrack.toImportItem(line));
    assertTrue(e.getMessage().contains(reason), e.getMessage());
  }

  @Test
  void rejectsAnOverlongTitle() {
    String line = VALID.replace("Song", "x".repeat(501));
    assertThrows(InvalidRecordException.class, () -> CuratedTrack.toImportItem(line));
  }
}
