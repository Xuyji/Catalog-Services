package com.musicdata.catalog.web;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.musicdata.catalog.service.CatalogService;
import jakarta.validation.Valid;
import jakarta.validation.Validator;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Batch import. Each track succeeds or fails alone, and the response has one result per track in
 * request order. Sending a batch again is safe: tracks are upserts keyed by track id.
 */
@RestController
@RequestMapping("/v1/tracks/batch")
public class TrackImportController {

  private static final Logger LOG = LoggerFactory.getLogger(TrackImportController.class);

  public enum Status {
    IMPORTED,
    /** Another track already holds this ISRC. Nothing was changed. */
    DUPLICATE,
    /** The record is wrong. Sending it again cannot help. */
    INVALID,
    /** The database did not accept it. Send it again. */
    FAILED
  }

  /** Tracks stay as JSON here, so that one with a wrong type does not fail the whole batch. */
  public record Request(@NotEmpty @Size(max = 500) List<JsonNode> tracks) {}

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
    return new Response(request.tracks().stream().map(this::importOne).toList());
  }

  private Result importOne(JsonNode json) {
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
      Optional<String> holder = catalog.trackIdByIsrc(item.track().isrc());
      if (holder.isPresent() && !holder.get().equals(item.trackId())) {
        return new Result(trackId, Status.DUPLICATE, "ISRC is already held by " + holder.get());
      }
      catalog.saveArtistName(item.track().artistId(), item.artistName().trim());
      catalog.upsertTrack(item.track().toTrack(item.trackId()));
      return new Result(trackId, Status.IMPORTED, null);
    } catch (DataAccessException e) {
      LOG.warn("import of track {} failed", trackId, e);
      return new Result(trackId, Status.FAILED, "database error");
    }
  }
}
