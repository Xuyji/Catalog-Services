package com.musicdata.catalog.web;

import com.musicdata.catalog.model.Artist;
import com.musicdata.catalog.model.Track;
import com.musicdata.catalog.model.TrackByArtist;
import com.musicdata.catalog.service.CatalogService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.UriComponentsBuilder;

@RestController
@RequestMapping("/v1")
public class CatalogController {

  private final CatalogService catalog;

  public CatalogController(CatalogService catalog) {
    this.catalog = catalog;
  }

  @GetMapping("/tracks/{trackId}")
  public Track track(@PathVariable String trackId) {
    return catalog.getTrack(trackId).orElseThrow(() -> new NotFoundException("track", trackId));
  }

  @PutMapping("/tracks/{trackId}")
  public Track upsertTrack(
      @PathVariable @Size(max = 255) String trackId, @Valid @RequestBody TrackRequest request) {
    return catalog.upsertTrack(request.toTrack(trackId));
  }

  @GetMapping("/artists/{artistId}")
  public Artist artist(@PathVariable String artistId) {
    return catalog.getArtist(artistId).orElseThrow(() -> new NotFoundException("artist", artistId));
  }

  /**
   * Newest first. A full page has a {@code Link} header with the address of the next one.
   *
   * @param after where the last page ended: the release date and id of its last track
   */
  @GetMapping("/artists/{artistId}/tracks")
  public ResponseEntity<List<TrackByArtist>> artistTracks(
      @PathVariable String artistId,
      @RequestParam(defaultValue = "50") @Min(1) @Max(500) int limit,
      @RequestParam(required = false) @Pattern(regexp = "\\d{4}-\\d{2}-\\d{2},.+") String after) {
    List<TrackByArtist> page =
        after == null
            ? catalog.tracksByArtist(artistId, limit)
            : catalog.tracksByArtistAfter(artistId, date(after), after.substring(11), limit);
    ResponseEntity.BodyBuilder response = ResponseEntity.ok();
    if (page.size() == limit) {
      TrackByArtist last = page.get(limit - 1);
      String next =
          UriComponentsBuilder.fromPath("/v1/artists/{artistId}/tracks")
              .queryParam("limit", limit)
              .queryParam("after", "{after}")
              .encode()
              .buildAndExpand(artistId, last.releaseDate() + "," + last.trackId())
              .toUriString();
      response.header(HttpHeaders.LINK, "<" + next + ">; rel=\"next\"");
    }
    return response.body(page);
  }

  private static LocalDate date(String after) {
    try {
      return LocalDate.parse(after.substring(0, 10));
    } catch (DateTimeParseException e) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "after does not start with a date");
    }
  }

  @ExceptionHandler(NotFoundException.class)
  ProblemDetail notFound(NotFoundException e) {
    return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, e.getMessage());
  }

  static class NotFoundException extends RuntimeException {
    NotFoundException(String kind, String id) {
      super(kind + " " + id + " not found");
    }
  }
}
