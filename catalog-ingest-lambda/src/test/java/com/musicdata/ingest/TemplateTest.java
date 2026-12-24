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
  void onlyTestFilesExpire() {
    JsonNode rules = resources.at("/CatalogBucket/Properties/LifecycleConfiguration/Rules");
    assertEquals(2, rules.size());
    assertEquals(1, rules.at("/0/AbortIncompleteMultipartUpload/DaysAfterInitiation").asInt());
    assertFalse(rules.get(0).has("ExpirationInDays"), "this rule is for prod too");
    JsonNode choice = rules.get(1); // !If [condition, for dev, otherwise]
    assertEquals("IsDev", choice.get(0).asText());
    assertEquals(7, choice.at("/1/ExpirationInDays").asInt());
    assertEquals("AWS::NoValue", choice.get(2).asText());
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
    int alarmMetrics = 0;
    for (JsonNode resource : resources) {
      // An alarm that calculates is charged for each metric that it reads.
      alarmMetrics += resource.findValues("MetricName").size();
      assertFalse(resource.get("Type").asText().startsWith("AWS::KMS"));
    }
    assertEquals(8, alarmMetrics, "ten are free");
    // New accounts can have a concurrency limit too low to reserve any of it.
    assertFalse(function.has("ReservedConcurrentExecutions"));
    assertFalse(function.has("ProvisionedConcurrencyConfig"));
  }

  /** A misspelled name would give an empty chart, or an alarm that never goes off. */
  @Test
  void dashboardAndAlarmsUseOnlyMetricsThatExist() throws IOException {
    Set<String> existing = new TreeSet<>();
    for (String name :
        List.of("Errors", "Throttles", "Duration", "AsyncEventsReceived", "AsyncEventAge")) {
      existing.add("AWS/Lambda " + name + " FunctionName");
    }
    existing.add("AWS/SQS ApproximateNumberOfMessagesVisible QueueName");
    IngestLog.METRICS.forEach(m -> existing.add("CatalogIngest " + m.get("Name") + " FunctionName"));
    // EventLogTest in catalog-loader checks these names.
    for (String name :
        List.of("RecordsImported", "RecordsRefused", "ImportFailures", "BatchRetries", "ImportDuration")) {
      existing.add("CatalogImport " + name + " LogGroup");
    }

    Set<String> shown = new TreeSet<>();
    Set<String> listedAlarms = new TreeSet<>();
    for (JsonNode widget : dashboard().get("widgets")) {
      for (JsonNode m : widget.at("/properties/metrics")) {
        shown.add(m.get(0).asText() + " " + m.get(1).asText() + " " + m.get(2).asText());
      }
      widget.at("/properties/alarms").forEach(a -> listedAlarms.add(a.asText()));
    }
    assertEquals(Set.of(), minus(shown, existing));
    assertEquals(Set.of(), minus(custom(existing), shown), "every metric we pay for is on the dashboard");

    Set<String> alarms = new TreeSet<>();
    resources
        .fields()
        .forEachRemaining(
            r -> {
              JsonNode alarm = r.getValue().get("Properties");
              if (!r.getValue().get("Type").asText().equals("AWS::CloudWatch::Alarm")) {
                return;
              }
              alarms.add("${" + r.getKey() + ".Arn}");
              assertTrue(alarm.has("AlarmActions"), r.getKey());
              for (JsonNode m : alarm.findParents("MetricName")) {
                String name =
                    m.get("Namespace").asText()
                        + " " + m.get("MetricName").asText()
                        + " " + m.at("/Dimensions/0/Name").asText();
                assertTrue(existing.contains(name), name);
              }
            });
    assertEquals(alarms, listedAlarms);
  }

  /** The queries read fields of the log lines, so a renamed field must fail here. */
  @Test
  void savedQueriesNameTheTwoLogGroups() throws IOException {
    for (JsonNode widget : dashboard().get("widgets")) {
      if (widget.get("type").asText().equals("log")) {
        assertTrue(
            widget
                .at("/properties/query")
                .asText()
                .matches("(?s)SOURCE '\\$\\{(IngestLogs|LoaderLogs)}' \\| filter event = .*"));
      }
    }
    JsonNode query = resources.at("/TraceQuery/Properties");
    assertEquals(List.of("IngestLogs", "LoaderLogs"), strings(query.get("LogGroupNames")));
    assertTrue(query.get("QueryString").asText().contains("correlationId"));
  }

  private static JsonNode dashboard() throws IOException {
    return new ObjectMapper().readTree(resources.at("/Dashboard/Properties/DashboardBody").asText());
  }

  private static Set<String> custom(Set<String> metrics) {
    Set<String> custom = new TreeSet<>(metrics);
    custom.removeIf(m -> m.startsWith("AWS/"));
    return custom;
  }

  private static Set<String> minus(Set<String> all, Set<String> removed) {
    Set<String> left = new TreeSet<>(all);
    left.removeAll(removed);
    return left;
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
