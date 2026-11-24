// WriteFixture.java - test helper for test-tools.sh (group 2). Owner: experiment-engineer.
// Converts synthetic JSON-lines tables into the Parquet layout of a Spark collaboration run
// (every table partitioned by window except integrity-violations), so GraphAudit.java is tested
// on Parquet exactly as it reads a real run. Writes only under the given output directories.
// USAGE: java -cp <spark classpath> WriteFixture.java <json dir> <out run dir> [<json dir> <out run dir>]...
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import org.apache.spark.sql.SparkSession;

public class WriteFixture {
  public static void main(String[] argv) throws Exception {
    SparkSession s = SparkSession.builder().appName("eval-graph-fixture").master("local[1]")
        .config("spark.ui.enabled", "false").config("spark.sql.shuffle.partitions", "1").getOrCreate();
    s.sparkContext().setLogLevel("WARN");
    try {
      for (int i = 0; i + 1 < argv.length; i += 2) {
        Path in = Paths.get(argv[i]), out = Paths.get(argv[i + 1]);
        for (String t : new String[] {"researchers", "works", "authored", "coauthor-edges", "coauthor-edge-support", "integrity-violations"}) {
          Path f = in.resolve(t + ".jsonl");
          if (!Files.exists(f)) continue;
          var w = s.read().json(f.toString()).coalesce(1).write();
          if (!t.equals("integrity-violations")) w = w.partitionBy("window"); // as in a real run
          w.parquet(out.resolve(t).toString());
        }
      }
    } finally {
      s.stop();
    }
  }
}
