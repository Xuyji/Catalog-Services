package com.musicdata.ingest;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.LambdaLogger;
import com.amazonaws.services.lambda.runtime.events.S3Event;
import com.amazonaws.services.lambda.runtime.serialization.events.LambdaEventSerializers;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Proxy;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** What the Lambda runtime does around the handler: parse the event JSON and supply a context. */
final class LambdaTestSupport {

  private LambdaTestSupport() {}

  /** An S3 notification in the documented JSON format. S3 URL-encodes keys in notifications. */
  static S3Event created(String bucket, String key, String sequencer) {
    try (var in = LambdaTestSupport.class.getResourceAsStream("/s3-object-created.json")) {
      return parse(
          new String(in.readAllBytes(), StandardCharsets.UTF_8)
              .replace("%BUCKET%", bucket)
              .replace("%KEY%", URLEncoder.encode(key, StandardCharsets.UTF_8))
              .replace("%SEQUENCER%", sequencer));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  static S3Event parse(String json) {
    return LambdaEventSerializers.serializerFor(S3Event.class, ClassLoader.getSystemClassLoader())
        .fromJson(json);
  }

  static String track(String isrc, String title) {
    return """
        {"isrc":"%s","title":"%s","artist_name":"Artist","duration_ms":210000,"release_date":"2026-09-01"}"""
        .formatted(isrc, title);
  }

  /** Collects the handler's log lines as parsed JSON. */
  static Context context(List<JsonNode> logs) {
    LambdaLogger logger =
        new LambdaLogger() {
          @Override
          public void log(String message) {
            try {
              logs.add(new ObjectMapper().readTree(message));
            } catch (IOException e) {
              throw new UncheckedIOException("log line is not JSON: " + message, e);
            }
          }

          @Override
          public void log(byte[] message) {
            log(new String(message, StandardCharsets.UTF_8));
          }
        };
    return (Context)
        Proxy.newProxyInstance(
            Context.class.getClassLoader(),
            new Class<?>[] {Context.class},
            (proxy, method, args) ->
                switch (method.getName()) {
                  case "getLogger" -> logger;
                  case "getFunctionName" -> "catalog-ingest-test";
                  case "getAwsRequestId" -> "request-1";
                  default -> throw new UnsupportedOperationException(method.getName());
                });
  }
}
