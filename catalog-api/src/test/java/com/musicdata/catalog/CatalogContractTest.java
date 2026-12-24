package com.musicdata.catalog;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.musicdata.catalog.model.Artist;
import com.musicdata.catalog.model.Track;
import com.musicdata.catalog.model.TrackByArtist;
import com.musicdata.catalog.service.CatalogService;
import com.musicdata.catalog.service.ImportResult;
import com.musicdata.catalog.service.ImportResult.Status;
import com.musicdata.catalog.web.CatalogController;
import com.musicdata.catalog.web.TrackImportController;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

/** Sends the request of every file in contracts/catalog-api and compares the whole answer. */
@WebMvcTest({CatalogController.class, TrackImportController.class})
class CatalogContractTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  @Autowired MockMvc mvc;
  @MockitoBean CatalogService catalog;

  static File[] contracts() {
    return new File("../contracts/catalog-api").listFiles();
  }

  @BeforeEach
  void fillTheCatalog() {
    Track track =
        new Track("t000001", "USRC17607839", "Song", "a00001", null, 210_000,
            LocalDate.parse("2026-09-01"), Set.of("pop"), false);
    when(catalog.getTrack("t000001")).thenReturn(Optional.of(track));
    when(catalog.upsertTrack(any())).thenAnswer(call -> call.getArgument(0));
    when(catalog.getArtist("a00001"))
        .thenReturn(Optional.of(new Artist("a00001", "Artist", null, null)));
    when(catalog.tracksByArtist(eq("a00001"), anyInt()))
        .thenReturn(List.of(TrackByArtist.of(track)));
    when(catalog.importTrack(any(), any(), eq(Instant.parse("2026-11-02T10:00:00Z"))))
        .thenReturn(new ImportResult(Status.IMPORTED, null));
    when(catalog.importTrack(
            argThat(t -> t != null && t.isrc().equals("GBAYE0601498")), any(), any()))
        .thenReturn(new ImportResult(Status.DUPLICATE, "ISRC is already held by t000001"));
  }

  @ParameterizedTest
  @MethodSource("contracts")
  void theAnswerIsAsAgreed(File file) throws Exception {
    JsonNode contract = MAPPER.readTree(file);
    JsonNode asked = contract.get("request");
    JsonNode agreed = contract.get("response");
    var call = request(HttpMethod.valueOf(asked.get("method").asText()), asked.get("path").asText());
    if (asked.has("body")) {
      call.contentType(MediaType.APPLICATION_JSON).content(asked.get("body").toString());
    }
    var answer = mvc.perform(call).andReturn().getResponse();
    assertEquals(agreed.get("status").asInt(), answer.getStatus());
    if (agreed.has("body")) {
      assertEquals(
          agreed.get("body"), MAPPER.readTree(answer.getContentAsString(StandardCharsets.UTF_8)));
    }
    assertEquals(agreed.path("link").asText(null), answer.getHeader("Link"));
  }
}
