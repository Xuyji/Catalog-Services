package com.musicdata.ingest;

import java.io.IOException;
import java.io.StringReader;

/** Runs the real ingestion code. It is in this package to reach the function's own JSON writer. */
public final class IngestOutput {

  private IngestOutput() {}

  /** The curated line for one delivered line. */
  public static String curated(String delivery) throws IOException {
    return CatalogFeedProcessor.MAPPER.writeValueAsString(
        new CatalogFeedProcessor()
            .process(new StringReader(delivery), "incoming/x.jsonl")
            .valid()
            .get(0));
  }
}
