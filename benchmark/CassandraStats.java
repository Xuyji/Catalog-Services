import java.util.Arrays;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;
import javax.management.MBeanServerConnection;
import javax.management.ObjectName;
import javax.management.openmbean.CompositeData;
import javax.management.remote.JMXConnectorFactory;
import javax.management.remote.JMXServiceURL;

/**
 * Prints Cassandra's own counters as JSON. Counters only grow, so a run is the difference between two
 * calls. "recent" histograms hold what happened since the last call, in Cassandra's microsecond buckets.
 */
public class CassandraStats {

  public static void main(String[] args) throws Exception {
    var url = new JMXServiceURL("service:jmx:rmi:///jndi/rmi://127.0.0.1:7199/jmxrmi");
    Map<String, String> out = new TreeMap<>();
    try (var connector = JMXConnectorFactory.connect(url)) {
      MBeanServerConnection jmx = connector.getMBeanServerConnection();
      for (String scope : new String[] {"Read", "Write", "CASRead", "CASWrite"}) {
        String base = "org.apache.cassandra.metrics:type=ClientRequest,scope=" + scope + ",name=";
        ObjectName latency = new ObjectName(base + "Latency");
        out.put(scope + ".count", "" + jmx.getAttribute(latency, "Count"));
        out.put(scope + ".recent", Arrays.toString((long[]) jmx.getAttribute(latency, "RecentValues")));
        out.put(scope + ".totalMicros", "" + jmx.getAttribute(new ObjectName(base + "TotalLatency"), "Count"));
        out.put(scope + ".timeouts", "" + jmx.getAttribute(new ObjectName(base + "Timeouts"), "Count"));
      }
      for (String table : new String[] {
        "music_catalog.tracks", "music_catalog.tracks_by_artist", "music_catalog.tracks_by_isrc",
        "music_catalog.artist_rows_by_track", "music_catalog.artists", "system.batches", "system.paxos"}) {
        String[] name = table.split("\\.");
        String base = "org.apache.cassandra.metrics:type=Table,keyspace=" + name[0] + ",scope=" + name[1] + ",name=";
        out.put(table + ".writes", "" + jmx.getAttribute(new ObjectName(base + "WriteLatency"), "Count"));
        out.put(table + ".flushedBytes", "" + jmx.getAttribute(new ObjectName(base + "BytesFlushed"), "Count"));
        out.put(table + ".compactedBytes", "" + jmx.getAttribute(new ObjectName(base + "CompactionBytesWritten"), "Count"));
      }
      var heap = (CompositeData) jmx.getAttribute(new ObjectName("java.lang:type=Memory"), "HeapMemoryUsage");
      out.put("heapUsed", "" + heap.get("used"));
      long gc = 0;
      for (ObjectName collector : jmx.queryNames(new ObjectName("java.lang:type=GarbageCollector,*"), null)) {
        gc += (Long) jmx.getAttribute(collector, "CollectionTime");
      }
      out.put("gcMillis", "" + gc);
    }
    System.out.println(out.entrySet().stream()
        .map(e -> "\"" + e.getKey() + "\":" + e.getValue())
        .collect(Collectors.joining(",", "{", "}")));
  }
}
