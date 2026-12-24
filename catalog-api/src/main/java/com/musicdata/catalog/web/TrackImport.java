package com.musicdata.catalog.web;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/** One track in a batch import: what {@code PUT /v1/tracks/{trackId}} takes, plus the artist's name. */
public record TrackImport(
    @NotBlank @Size(max = 255) String trackId,
    @NotBlank @Size(max = 500) String artistName,
    @NotNull @Valid TrackRequest track) {}
