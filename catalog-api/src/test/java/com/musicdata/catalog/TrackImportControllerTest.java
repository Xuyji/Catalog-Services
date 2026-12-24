package com.musicdata.catalog;

import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.musicdata.catalog.service.CatalogService;
import com.musicdata.catalog.web.TrackImportController;
import java.util.Collections;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

@WebMvcTest(TrackImportController.class)
class TrackImportControllerTest {

  @Autowired MockMvc mvc;
  @MockBean CatalogService catalog;

  @Test
  void eachTrackGetsItsOwnResultInOrder() throws Exception {
    when(catalog.trackIdByIsrc("GBAYE0601498")).thenReturn(Optional.of("t000001"));
    when(catalog.trackIdByIsrc("FRAB01234567")).thenReturn(Optional.of("t-3"));
    when(catalog.upsertTrack(argThat(t -> t != null && t.trackId().equals("t-4"))))
        .thenThrow(new DataAccessResourceFailureException("down"));

    send(
            track("t-1", "USRC17607839", "2026-09-01"),
            track("t-2", "GBAYE0601498", "2026-09-01"),
            track("t-3", "FRAB01234567", "2026-09-01"),
            track("t-4", "KRAB01234567", "2026-09-01"),
            track("t-5", "bad", "2026-09-01"),
            track("t-6", "JPAB01234567", "not a date"),
            "null",
            "7")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.results.length()").value(8))
        .andExpect(jsonPath("$.results[0].status").value("IMPORTED"))
        .andExpect(jsonPath("$.results[1].status").value("DUPLICATE"))
        .andExpect(jsonPath("$.results[1].detail").value(containsString("t000001")))
        .andExpect(jsonPath("$.results[2].status").value("IMPORTED"))
        .andExpect(jsonPath("$.results[3].status").value("FAILED"))
        .andExpect(jsonPath("$.results[3].trackId").value("t-4"))
        .andExpect(jsonPath("$.results[4].status").value("INVALID"))
        .andExpect(jsonPath("$.results[4].detail").value(containsString("track.isrc")))
        .andExpect(jsonPath("$.results[5].status").value("INVALID"))
        .andExpect(jsonPath("$.results[6].status").value("INVALID"))
        .andExpect(jsonPath("$.results[7].status").value("INVALID"));

    verify(catalog).saveArtistName("a-1", "Artist t-1");
    verify(catalog, never()).saveArtistName("a-1", "Artist t-2");
  }

  @Test
  void emptyAndOversizedBatchesAreRefused() throws Exception {
    send().andExpect(status().isBadRequest());
    send(Collections.nCopies(501, track("t-1", "USRC17607839", "2026-09-01")).toArray(String[]::new))
        .andExpect(status().isBadRequest());
    verify(catalog, never()).upsertTrack(any());
  }

  private ResultActions send(String... tracks) throws Exception {
    String body = "{\"tracks\":[" + String.join(",", tracks) + "]}";
    return mvc.perform(
        post("/v1/tracks/batch").contentType(MediaType.APPLICATION_JSON).content(body));
  }

  private static String track(String id, String isrc, String date) {
    return """
        {"trackId":"%s","artistName":" Artist %s ","track":{"isrc":"%s","title":"Song",
         "artistId":"a-1","durationMs":210000,"releaseDate":"%s","genres":["pop"]}}"""
        .formatted(id, id, isrc, date);
  }
}
