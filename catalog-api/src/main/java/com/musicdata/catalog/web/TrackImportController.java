package com.musicdata.catalog.web;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.musicdata.catalog.service.CatalogService;
import com.musicdata.catalog.service.ImportResult;
import com.musicdata.catalog.service.ImportResult.Status;
import jakarta.validation.Valid;
import jakarta.validation.Validator;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * Batch import. Each track succeeds or fails alone, and the response has one result per track in
 * request order. Sending a batch again is safe, and an older delivery never replaces a newer one.
 */
@RestController
@RequestMapping("/v1/tracks/batch")
public class TrackImportController {

  private static final Logger LOG = LoggerFactory.getLogger(TrackImportController.class);

  /** Computers' clocks differ a little. More than this is a mistake, and would block later updates. */
  private static final Duration CLOCK_DIFFERENCE = Duration.ofMinutes(5);

  /** After this many database errors in a row, the rest of the batch is not tried. */
  private static final int MAX_ERRORS_IN_A_ROW = 3;

  /**
   * @param deliveredAt when the label delivered these tracks
   * @param tracks kept as JSON, so that one with a wrong type does not fail the whole batch
   */
  public record Request(
      @NotNull Instant deliveredAt, @NotEmpty @Size(max = 500) List<JsonNode> tracks) {}

  public record Result(String trackId, Status status, String detail) {}

  public record Response(List<Result> results) {}

  private final CatalogService catalog;
  private final ObjectMapper mapper;
  private final Validator validator;

  public TrackImportController(CatalogService catalog, ObjectMapper mapper, Validator validator) {
    this.catalog = catalog;
    this.mapper = mapper;
    this.validator = validator;
  }

  @PostMapping
  public Response importTracks(@Valid @RequestBody Request request) {
    if (request.deliveredAt().isAfter(Instant.now().plus(CLOCK_DIFFERENCE))) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "deliveredAt is in the future");
    }
    List<Result> results = new ArrayList<>();
    int errors = 0;
    for (JsonNode track : request.tracks()) {
      // Each error can take as long as the database timeout. Answer before the client gives up.
      Result result =
          errors < MAX_ERRORS_IN_A_ROW
              ? importOne(track, request.deliveredAt())
              : new Result(
                  track.path("trackId").asText(null), Status.FAILED, "not tried: database errors");
      errors = result.status() == Status.FAILED ? errors + 1 : 0;
      results.add(result);
    }
    return new Response(results);
  }

  private Result importOne(JsonNode json, Instant deliveredAt) {
    String trackId = json.path("trackId").asText(null);
    TrackImport item;
    try {
      item = mapper.treeToValue(json, TrackImport.class);
    } catch (JsonProcessingException e) {
      return new Result(trackId, Status.INVALID, e.getOriginalMessage());
    }
    if (item == null) {
      return new Result(null, Status.INVALID, "not a track");
    }
    String problems =
        validator.validate(item).stream()
            .map(v -> v.getPropertyPath() + " " + v.getMessage())
            .sorted()
            .collect(Collectors.joining("; "));
    if (!problems.isEmpty()) {
      return new Result(trackId, Status.INVALID, problems);
    }
    try {
      ImportResult result =
          catalog.importTrack(
              item.track().toTrack(item.trackId()), item.artistName().trim(), deliveredAt);
      return new Result(trackId, result.status(), result.detail());
    } catch (DataAccessException e) {
      LOG.warn("import of track {} failed", trackId, e);
      return new Result(trackId, Status.FAILED, "database error");
    }
  }
}
