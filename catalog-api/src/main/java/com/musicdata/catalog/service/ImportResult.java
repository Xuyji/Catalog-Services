package com.musicdata.catalog.service;

/** What happened to one imported track. */
public record ImportResult(Status status, String detail) {

  public enum Status {
    IMPORTED,
    /** The catalog already has a newer version of this track. Nothing was changed. */
    STALE,
    /** Another track already holds this ISRC. Nothing was changed. */
    DUPLICATE,
    /** The record is wrong. Sending it again cannot help. */
    INVALID,
    /** The database did not accept it. Send it again. */
    FAILED
  }
}
