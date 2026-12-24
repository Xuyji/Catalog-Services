package com.musicdata.catalog;

import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.musicdata.catalog.model.Track;
import com.musicdata.catalog.service.CatalogService;
import com.musicdata.catalog.service.ImportResult;
import com.musicdata.catalog.service.ImportResult.Status;
import com.musicdata.catalog.web.TrackImportController;
import java.time.Instant;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

@WebMvcTest(TrackImportController.class)
class TrackImportControllerTest {

  private static final String DELIVERED = "2026-11-02T10:00:00.123Z";
  private static final ImportResult IMPORTED = new ImportResult(Status.IMPORTED, null);

  @Autowired MockMvc mvc;
  @MockitoBean CatalogService catalog;

  @Test
  void eachTrackGetsItsOwnResultInOrder() throws Exception {
    when(catalog.importTrack(any(), any(), any())).thenReturn(IMPORTED);
    when(catalog.importTrack(id("t-2"), any(), any()))
        .thenReturn(new ImportResult(Status.DUPLICATE, "held by t000001"));
    when(catalog.importTrack(id("t-3"), any(), any()))
        .thenReturn(new ImportResult(Status.STALE, "newer"));
    when(catalog.importTrack(id("t-4"), any(), any()))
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
        .andExpect(jsonPath("$.results[2].status").value("STALE"))
        .andExpect(jsonPath("$.results[3].status").value("FAILED"))
        .andExpect(jsonPath("$.results[3].trackId").value("t-4"))
        .andExpect(jsonPath("$.results[4].status").value("INVALID"))
        .andExpect(jsonPath("$.results[4].detail").value(containsString("track.isrc")))
        .andExpect(jsonPath("$.results[5].status").value("INVALID"))
        .andExpect(jsonPath("$.results[6].status").value("INVALID"))
        .andExpect(jsonPath("$.results[7].status").value("INVALID"));

    verify(catalog).importTrack(id("t-1"), eq("Artist t-1"), eq(Instant.parse(DELIVERED)));
  }

  @Test
  void aDeadDatabaseIsNotTriedForEveryTrack() throws Exception {
    when(catalog.importTrack(any(), any(), any()))
        .thenReturn(IMPORTED)
        .thenThrow(new DataAccessResourceFailureException("down"));
    send(Collections.nCopies(50, track("t-1", "USRC17607839", "2026-09-01")).toArray(String[]::new))
        .andExpect(jsonPath("$.results.length()").value(50))
        .andExpect(jsonPath("$.results[0].status").value("IMPORTED"))
        .andExpect(jsonPath("$.results[49].status").value("FAILED"));
    verify(catalog, times(4)).importTrack(any(), any(), any());
  }

  @Test
  void occasionalErrorsDoNotStopTheBatch() throws Exception {
    AtomicInteger call = new AtomicInteger();
    when(catalog.importTrack(any(), any(), any()))
        .thenAnswer(
            invocation -> {
              if (call.incrementAndGet() % 2 == 0) {
                throw new DataAccessResourceFailureException("down");
              }
              return IMPORTED;
            });
    send(Collections.nCopies(20, track("t-1", "USRC17607839", "2026-09-01")).toArray(String[]::new))
        .andExpect(jsonPath("$.results[18].status").value("IMPORTED"));
    verify(catalog, times(20)).importTrack(any(), any(), any());
  }

  @Test
  void aMissingOrFutureDeliveryTimeIsRefused() throws Exception {
    String track = track("t-1", "USRC17607839", "2026-09-01");
    sendBody("{\"tracks\":[" + track + "]}").andExpect(status().isBadRequest());
    String future = Instant.now().plusSeconds(600).toString();
    sendBody("{\"deliveredAt\":\"" + future + "\",\"tracks\":[" + track + "]}")
        .andExpect(status().isBadRequest());
    verify(catalog, never()).importTrack(any(), any(), any());
  }

  @Test
  void emptyAndOversizedBatchesAreRefused() throws Exception {
    send().andExpect(status().isBadRequest());
    send(Collections.nCopies(501, track("t-1", "USRC17607839", "2026-09-01")).toArray(String[]::new))
        .andExpect(status().isBadRequest());
    verify(catalog, never()).importTrack(any(), any(), any());
  }

  private ResultActions send(String... tracks) throws Exception {
    return sendBody(
        "{\"deliveredAt\":\"" + DELIVERED + "\",\"tracks\":[" + String.join(",", tracks) + "]}");
  }

  private static Track id(String trackId) {
    return argThat(t -> t != null && t.trackId().equals(trackId));
  }

  private ResultActions sendBody(String body) throws Exception {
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
