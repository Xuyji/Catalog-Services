package com.musicdata.catalog;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.musicdata.catalog.service.CatalogService;
import com.musicdata.catalog.service.ImportResult;
import com.musicdata.catalog.service.ImportResult.Status;
import com.musicdata.catalog.web.TrackImportController;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;

/** The log lines as they are printed. */
@WebMvcTest(TrackImportController.class)
@ExtendWith(OutputCaptureExtension.class)
class LogTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  @Autowired MockMvc mvc;
  @MockitoBean CatalogService catalog;

  @Test
  void aBatchIsLoggedWithTheIdsOfItsImport(CapturedOutput output) throws Exception {
    when(catalog.importTrack(any(), any(), any()))
        .thenReturn(new ImportResult(Status.IMPORTED, null));
    MockHttpServletResponse response = send("file-1", "import-1");
    assertEquals("file-1", response.getHeader("X-Correlation-Id"));
    assertTrue(response.getHeader("Server-Timing").matches("store;dur=[0-9.]+"));

    JsonNode line = lineWith(output, "batch_stored");
    assertEquals("catalog-api", line.get("service").asText());
    assertEquals("INFO", line.get("level").asText());
    assertEquals("file-1", line.get("correlationId").asText());
    assertEquals("import-1", line.get("importId").asText());
    assertEquals(1, line.get("tracks").asInt());
    assertEquals(1, line.get("imported").asInt());
    assertEquals(0, line.get("failed").asInt());
    assertTrue(line.get("durationMs").isNumber());
  }

  @Test
  void aDatabaseErrorIsOneLineWithItsCause(CapturedOutput output) throws Exception {
    when(catalog.importTrack(any(), any(), any()))
        .thenThrow(new DataAccessResourceFailureException("Cassandra is \"down\"\nreally"));
    send("file-2", "import-2");
    JsonNode line = lineWith(output, "import of track");
    assertEquals("file-2", line.get("correlationId").asText());
    assertTrue(line.get("exception").asText().contains("Cassandra is \"down\"\nreally"));
    assertEquals("WARN", lineWith(output, "batch_stored").get("level").asText());
  }

  @Test
  void anIdThatCouldForgeALogLineIsReplaced() throws Exception {
    when(catalog.importTrack(any(), any(), any()))
        .thenReturn(new ImportResult(Status.IMPORTED, null));
    for (String bad : new String[] {"a b", "x".repeat(65), "{\"level\":1}"}) {
      assertNotEquals(bad, send(bad, bad).getHeader("X-Correlation-Id"));
    }
  }

  private MockHttpServletResponse send(String correlationId, String importId) throws Exception {
    return mvc.perform(
            post("/v1/tracks/batch")
                .header("X-Correlation-Id", correlationId)
                .header("X-Import-Id", importId)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    """
                    {"deliveredAt":"2026-11-02T10:00:00Z","tracks":[{"trackId":"t-1","artistName":"A",
                     "track":{"isrc":"USRC17607839","title":"Song","artistId":"a1","durationMs":1,
                     "releaseDate":"2026-09-01"}}]}
                    """))
        .andReturn()
        .getResponse();
  }

  private static JsonNode lineWith(CapturedOutput output, String text) throws Exception {
    String line =
        output.toString().lines().filter(l -> l.contains(text)).reduce((a, b) -> b).orElseThrow();
    return MAPPER.readTree(line);
  }
}
