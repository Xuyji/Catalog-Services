package com.musicdata.ingest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Safety properties of template.yaml. CI also runs {@code sam validate --lint}. */
class TemplateTest {

  private static JsonNode template;
  private static JsonNode resources;
  private static JsonNode function;

  @BeforeAll
  static void load() throws IOException {
    // The YAML reader ignores CloudFormation tags, so "!Sub x" reads as "x".
    template = new ObjectMapper(new YAMLFactory()).readTree(new File("template.yaml"));
    resources = template.get("Resources");
    function = resources.at("/CatalogIngestFunction/Properties");
  }

  @Test
  void bucketIsPrivateAndEncrypted() {
    JsonNode bucket = resources.at("/CatalogBucket/Properties");
    JsonNode block = bucket.get("PublicAccessBlockConfiguration");
    assertEquals(4, block.size());
    block.forEach(setting -> assertTrue(setting.asBoolean()));
    assertEquals(
        "AES256",
        bucket
            .at("/BucketEncryption/ServerSideEncryptionConfiguration/0")
            .at("/ServerSideEncryptionByDefault/SSEAlgorithm")
            .asText());
    JsonNode statement = resources.at("/CatalogBucketPolicy/Properties/PolicyDocument/Statement/0");
    assertEquals("Deny", statement.get("Effect").asText());
    assertEquals("false", statement.at("/Condition/Bool/aws:SecureTransport").asText());
  }

  @Test
  void functionCannotTriggerItself() {
    JsonNode rule = function.at("/Events/Delivery/Properties/Filter/S3Key/Rules/0");
    assertEquals("prefix", rule.get("Name").asText());
    assertEquals("incoming/", rule.get("Value").asText());
    assertFalse(CatalogFeedHandler.curatedKey("incoming/a").startsWith("incoming/"));
    assertFalse(CatalogFeedHandler.quarantineKey("incoming/a").startsWith("incoming/"));
    for (JsonNode statement : statements()) {
      if (strings(statement.get("Action")).contains("s3:PutObject")) {
        for (String resource : strings(statement.get("Resource"))) {
          assertTrue(resource.endsWith("/curated/*") || resource.endsWith("/quarantine/*"), resource);
        }
      }
    }
  }

  /** The complete list: any added action or wider resource fails here. */
  @Test
  void roleAllowsExactlyTheseActions() {
    String bucket = "arn:${AWS::Partition}:s3:::${BucketName}";
    Set<String> granted = new TreeSet<>();
    for (JsonNode statement : statements()) {
      for (String action : strings(statement.get("Action"))) {
        for (String resource : strings(statement.get("Resource"))) {
          granted.add(action + " " + resource);
        }
      }
    }
    assertEquals(
        new TreeSet<>(
            Set.of(
                "s3:GetObject " + bucket + "/incoming/*",
                "s3:GetObject " + bucket + "/curated/*",
                "s3:PutObject " + bucket + "/curated/*",
                "s3:GetObject " + bucket + "/quarantine/*",
                "s3:PutObject " + bucket + "/quarantine/*",
                "s3:ListBucket " + bucket,
                "logs:CreateLogStream IngestLogs.Arn",
                "logs:PutLogEvents IngestLogs.Arn",
                "sqs:SendMessage FailedDeliveries.Arn")),
        granted);
    assertEquals("IngestRole.Arn", function.get("Role").asText());
    assertFalse(resources.at("/IngestRole/Properties").has("ManagedPolicyArns"));
  }

  @Test
  void eachEnvironmentHasItsOwnStackAndTags() throws IOException {
    String config = Files.readString(Path.of("samconfig.toml"));
    JsonNode allowed = template.at("/Parameters/Environment/AllowedValues");
    assertEquals(2, allowed.size());
    for (JsonNode environment : allowed) {
      String name = environment.asText();
      int days = template.at("/Mappings/Settings/" + name + "/LogDays").asInt();
      assertTrue(days > 0 && days <= 30, name);
      assertTrue(config.contains("[" + name + ".deploy.parameters]"));
      assertTrue(config.contains("stack_name = \"catalog-ingest-" + name + "\""));
      assertTrue(config.contains("Project=catalog-services Environment=" + name + " "));
    }
  }

  @Test
  void failuresAreRetriedThenKept() {
    assertEquals(2, function.at("/EventInvokeConfig/MaximumRetryAttempts").asInt());
    assertEquals(
        "FailedDeliveries.Arn",
        function.at("/EventInvokeConfig/DestinationConfig/OnFailure/Destination").asText());
    assertNotNull(resources.get("FailedDeliveries"));
  }

  @Test
  void handlerNameMatchesTheCode() throws ReflectiveOperationException {
    String[] handler = function.get("Handler").asText().split("::");
    assertTrue(
        List.of(Class.forName(handler[0]).getMethods()).stream()
            .anyMatch(m -> m.getName().equals(handler[1])));
  }

  @Test
  void staysWithinTheFreeTier() {
    int alarms = 0;
    for (JsonNode resource : resources) {
      if (resource.get("Type").asText().equals("AWS::CloudWatch::Alarm")) {
        alarms++;
      }
      assertFalse(resource.get("Type").asText().startsWith("AWS::KMS"));
    }
    assertTrue(alarms <= 10);
    // New accounts can have a concurrency limit too low to reserve any of it.
    assertFalse(function.has("ReservedConcurrentExecutions"));
    assertFalse(function.has("ProvisionedConcurrencyConfig"));
  }

  private static JsonNode statements() {
    return resources.at("/IngestRole/Properties/Policies/0/PolicyDocument/Statement");
  }

  private static List<String> strings(JsonNode oneOrMany) {
    List<String> out = new ArrayList<>();
    if (oneOrMany.isArray()) {
      oneOrMany.forEach(n -> out.add(n.asText()));
    } else {
      out.add(oneOrMany.asText());
    }
    return out;
  }
}
