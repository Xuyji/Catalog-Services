package com.musicdata.catalog.web;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

/** One track in a batch import: what {@code PUT /v1/tracks/{trackId}} takes, plus the artist's name. */
public record TrackImport(
    @NotBlank String trackId, @NotBlank String artistName, @NotNull @Valid TrackRequest track) {}
