package com.musicdata.catalog;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.musicdata.catalog.model.Track;
import com.musicdata.catalog.model.TrackByArtist;
import com.musicdata.catalog.service.CatalogService;
import com.musicdata.catalog.web.CatalogController;
import java.net.URI;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(CatalogController.class)
class CatalogControllerTest {

  @Autowired MockMvc mvc;
  @MockitoBean CatalogService catalog;

  private static final Track TRACK =
      new Track("t000001", "USRC17607839", "Song", "a00001", null, 210_000,
          LocalDate.parse("2026-09-01"), Set.of("pop"), false);

  @Test
  void returnsTrack() throws Exception {
    when(catalog.getTrack("t000001")).thenReturn(Optional.of(TRACK));
    mvc.perform(get("/v1/tracks/t000001"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.isrc").value("USRC17607839"));
  }

  @Test
  void missingTrackIs404ProblemDetail() throws Exception {
    when(catalog.getTrack("nope")).thenReturn(Optional.empty());
    mvc.perform(get("/v1/tracks/nope"))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.detail").value("track nope not found"));
  }

  @Test
  void upsertNormalizesGenres() throws Exception {
    when(catalog.upsertTrack(any())).thenAnswer(inv -> inv.getArgument(0));
    String body =
        """
        {"isrc":"USRC17607839","title":"  Song  ","artistId":"a00001","durationMs":210000,
         "releaseDate":"2026-09-01","genres":["Pop"," INDIE "]}
        """;
    mvc.perform(put("/v1/tracks/t000001").contentType(MediaType.APPLICATION_JSON).content(body))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.title").value("Song"))
        .andExpect(jsonPath("$.genres.length()").value(2));
  }

  @Test
  void invalidIsrcIsRejectedBeforeReachingTheService() throws Exception {
    String body =
        """
        {"isrc":"not-an-isrc","title":"Song","artistId":"a00001","durationMs":210000,
         "releaseDate":"2026-09-01"}
        """;
    mvc.perform(put("/v1/tracks/t000001").contentType(MediaType.APPLICATION_JSON).content(body))
        .andExpect(status().isBadRequest());
    verify(catalog, never()).upsertTrack(any());
  }

  @Test
  void aFullPageOfArtistTracksLinksToTheNext() throws Exception {
    LocalDate day = LocalDate.parse("2026-09-01");
    TrackByArtist first = new TrackByArtist("a 1", day, "t1", "Song", "USRC17607839", 1000);
    TrackByArtist second = new TrackByArtist("a 1", day, "t,&2", "Song", "USRC17607840", 1000);
    when(catalog.tracksByArtist("a 1", 2)).thenReturn(List.of(first, second));
    when(catalog.tracksByArtistAfter("a 1", day, "t,&2", 2)).thenReturn(List.of(first));
    String link =
        mvc.perform(get("/v1/artists/{id}/tracks", "a 1").param("limit", "2"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.length()").value(2))
            .andReturn()
            .getResponse()
            .getHeader("Link");
    String next = link.substring(1, link.indexOf('>'));
    mvc.perform(get(URI.create(next)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.length()").value(1))
        .andExpect(header().doesNotExist("Link"));
  }

  @Test
  void aBrokenPagePositionIsRejected() throws Exception {
    for (String after : List.of("t1", "2026-13-01,t1", "2026-09-01,")) {
      mvc.perform(get("/v1/artists/a1/tracks").param("after", after))
          .andExpect(status().isBadRequest());
    }
  }

  @Test
  void idsThatCassandraCannotStoreAsAKeyAreRejected() throws Exception {
    String body =
        """
        {"isrc":"USRC17607839","title":"Song","artistId":"%s","durationMs":1,"releaseDate":"2026-09-01"}
        """;
    mvc.perform(
            put("/v1/tracks/t1")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body.formatted("a".repeat(256))))
        .andExpect(status().isBadRequest());
    mvc.perform(
            put("/v1/tracks/" + "t".repeat(256))
                .contentType(MediaType.APPLICATION_JSON)
                .content(body.formatted("a1")))
        .andExpect(status().isBadRequest());
    verify(catalog, never()).upsertTrack(any());
  }

  @Test
  void artistTracksLimitIsBounded() throws Exception {
    mvc.perform(get("/v1/artists/a00001/tracks").param("limit", "10000"))
        .andExpect(status().isBadRequest());
  }
}
