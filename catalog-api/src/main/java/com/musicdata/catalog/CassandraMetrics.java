package com.musicdata.catalog;

import com.datastax.oss.driver.api.core.config.DriverExecutionProfile;
import com.datastax.oss.driver.api.core.cql.BatchStatement;
import com.datastax.oss.driver.api.core.cql.BoundStatement;
import com.datastax.oss.driver.api.core.metadata.Node;
import com.datastax.oss.driver.api.core.session.Request;
import com.datastax.oss.driver.api.core.tracker.RequestTracker;
import io.micrometer.core.instrument.Metrics;
import java.time.Duration;

/** Times every Cassandra request as {@code cassandra.requests}, by kind and outcome. */
class CassandraMetrics implements RequestTracker {

  @Override
  public void onSuccess(
      Request request, long nanos, DriverExecutionProfile profile, Node node, String prefix) {
    record(request, nanos, "success");
  }

  @Override
  public void onError(
      Request request,
      Throwable error,
      long nanos,
      DriverExecutionProfile profile,
      Node node,
      String prefix) {
    record(request, nanos, error.getClass().getSimpleName());
  }

  private static void record(Request request, long nanos, String outcome) {
    Metrics.timer("cassandra.requests", "kind", kind(request), "outcome", outcome)
        .record(Duration.ofNanos(nanos));
  }

  static String kind(Request request) {
    if (request instanceof BatchStatement) {
      return "batch";
    }
    if (request instanceof BoundStatement bound) {
      String query = bound.getPreparedStatement().getQuery();
      return query.startsWith("SELECT") ? "read" : query.contains(" IF ") ? "transaction" : "write";
    }
    return "other";
  }

  @Override
  public void close() {}
}
