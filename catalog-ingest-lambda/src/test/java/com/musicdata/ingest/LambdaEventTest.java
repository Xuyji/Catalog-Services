package com.musicdata.ingest;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.amazonaws.services.lambda.runtime.serialization.factories.JacksonFactory;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/** Uses the Lambda runtime's own serialization library, but not Lambda itself. */
class LambdaEventTest {

  @Test
  void runtimeCanReadTheS3Notification() {
    var record =
        LambdaTestSupport.created("my-bucket", "incoming/label A/ü+1.jsonl", "0055AED6DCD90281E5")
            .getRecords()
            .get(0);

    assertEquals("ObjectCreated:Put", record.getEventName());
    assertEquals("my-bucket", record.getS3().getBucket().getName());
    assertEquals(
        "incoming%2Flabel+A%2F%C3%BC%2B1.jsonl", record.getS3().getObject().getKey());
    assertEquals("0055AED6DCD90281E5", record.getS3().getObject().getSequencer());
  }

  @Test
  void runtimeCanWriteTheReturnValue() {
    var out = new ByteArrayOutputStream();
    JacksonFactory.getInstance()
        .getSerializer(CatalogFeedHandler.Summary.class)
        .toJson(new CatalogFeedHandler.Summary(1, 2, 3), out);

    assertEquals(
        "{\"files\":1,\"validRecords\":2,\"rejectedRecords\":3}",
        out.toString(StandardCharsets.UTF_8));
  }
}
