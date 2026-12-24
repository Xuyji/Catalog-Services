package com.musicdata.loader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.adobe.testing.s3mock.junit5.S3MockExtension;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.S3Exception;

/** The real AWS SDK client against S3Mock on this computer. Not AWS. */
class S3SourceTest {

  @RegisterExtension
  static final S3MockExtension SERVER = S3MockExtension.builder().silent().build();

  private final S3Client s3 =
      S3Client.builder()
          .httpClientBuilder(UrlConnectionHttpClient.builder())
          .endpointOverride(URI.create("http://localhost:" + SERVER.getHttpPort()))
          .region(Region.US_EAST_1)
          .forcePathStyle(true)
          .credentialsProvider(
              StaticCredentialsProvider.create(AwsBasicCredentials.create("local", "local")))
          .build();

  @Test
  void listsReadsAndNoticesReplacedFiles() throws Exception {
    s3.createBucket(b -> b.bucket("catalog"));
    put("curated/catalog/label A/tücks+1.jsonl", "one");
    put("curated/catalog/b.jsonl", "two");
    put("curated/catalog/folder/", "");
    put("curated/catalog/b.jsonl.bak", "other");
    put("quarantine/b.jsonl.errors.jsonl", "bad");

    assertEquals(3, CuratedSource.s3(s3, "s3://catalog/curated/catalog/").list().size());
    List<CuratedSource.Item> one = CuratedSource.s3(s3, "s3://catalog/curated/catalog/b.jsonl").list();
    assertEquals(1, one.size());
    assertEquals("two", read(one.get(0)));
    assertEquals(
        "one",
        read(CuratedSource.s3(s3, "s3://catalog/curated/catalog/label A/").list().get(0)));

    // The time that the ingestion function wrote, or else the time of the file
    assertEquals(one.get(0).modified(), one.get(0).content().read().deliveredAt());
    s3.putObject(
        b ->
            b.bucket("catalog")
                .key("curated/catalog/c.jsonl")
                .metadata(Map.of("delivered-at", "2026-11-02T10:00:00.123Z")),
        RequestBody.fromString("three"));
    assertEquals(
        Instant.parse("2026-11-02T10:00:00.123Z"),
        CuratedSource.s3(s3, "s3://catalog/curated/catalog/c.jsonl")
            .list()
            .get(0)
            .content()
            .read()
            .deliveredAt());

    // The same content delivered again is a new version. S3 keeps whole seconds.
    Thread.sleep(1100);
    put("curated/catalog/b.jsonl", "two");
    assertNotEquals(
        one.get(0).version(),
        CuratedSource.s3(s3, "s3://catalog/curated/catalog/b.jsonl").list().get(0).version());

    put("curated/catalog/b.jsonl", "replaced");
    assertThrows(S3Exception.class, () -> read(one.get(0)));
  }

  private void put(String key, String body) {
    s3.putObject(b -> b.bucket("catalog").key(key), RequestBody.fromString(body));
  }

  private static String read(CuratedSource.Item item) throws Exception {
    return new String(item.content().read().bytes(), StandardCharsets.UTF_8);
  }
}
