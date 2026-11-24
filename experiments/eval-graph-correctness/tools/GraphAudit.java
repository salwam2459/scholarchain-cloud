// GraphAudit.java - read-only graph correctness audit of a Spark collaboration run (Phase 16, group 2).
// Owner: experiment-engineer. Single-file Java 17 source, launched with the local Spark 3.5.6
// classpath (java -cp <classpath> GraphAudit.java ...). It reads the run's Parquet tables and the
// upstream Hadoop J09 export (gzip JSON lines) and writes two new files; it writes nothing else, makes
// no AWS call, and never changes an input. Spark runs in local mode with the UI off.
//
// USAGE
//   java [--add-opens ...] -cp <spark classpath> GraphAudit.java --spark-output <run dir>
//        --j09-export <export dir> --out <existing empty dir> --seed <long> --sample <n>
//        --audit-window <label> [--master local[2]]
//
// MEASURED (all windows unless stated)
//   integrity   edge endpoints in researchers; support edgeId in edges; support workId in works;
//               support endpoints equal their edge's; authored researcherId in researchers and
//               workId in works; canonical order researcherA < researcherB (no self edge)
//   duplicates  researcherId, workId, edgeId, (window, researcherA, researcherB), (edgeId, workId)
//   orphans     edges without a support row; researchers without an authored row; works without an
//               authored row (isolated researchers, with no edge, are reported apart: not an error)
//   support     an edge is supported when its support rows name exactly jointPublicationCount
//               distinct works and their years span firstCollaborationYear..lastCollaborationYear
//   provenance  a seeded sample of edges of --audit-window (ordered by sha256("<seed>:<edgeId>"),
//               first n) traced to J09: every support row must match a J09 pair candidate with the
//               same workId and sourceRecordId and year whose two mentions map (authored) to the
//               edge's two researchers, and a J09 work with that workId and sourceRecordId; an edge
//               passes when every support row traces and the counts agree. Wilson 95% interval.
// EXIT CODES: 0 written; 1 a required table or column is missing or an output exists; 2 usage.

import static org.apache.spark.sql.functions.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.apache.spark.sql.Column;
import org.apache.spark.sql.Dataset;
import org.apache.spark.sql.Row;
import org.apache.spark.sql.SparkSession;

public class GraphAudit {

  static final class AuditError extends Exception {
    AuditError(String m) { super(m); }
  }

  // ------------------------------------------------------------------ minimal JSON writer
  static String q(String s) {
    if (s == null) return "null";
    StringBuilder b = new StringBuilder("\"");
    for (char c : s.toCharArray()) {
      switch (c) {
        case '"': b.append("\\\""); break;
        case '\\': b.append("\\\\"); break;
        case '\n': b.append("\\n"); break;
        case '\r': b.append("\\r"); break;
        case '\t': b.append("\\t"); break;
        default:
          if (c < 0x20 || c > 0x7e) b.append(String.format("\\u%04x", (int) c)); else b.append(c);
      }
    }
    return b.append('"').toString();
  }

  static String json(Object v, String indent) {
    if (v == null) return "null";
    if (v instanceof String) return q((String) v);
    if (v instanceof Boolean || v instanceof Integer || v instanceof Long) return v.toString();
    if (v instanceof Double) {
      double d = (Double) v;
      if (Double.isNaN(d) || Double.isInfinite(d)) return "null";
      return (d == Math.rint(d) && Math.abs(d) < 1e15) ? Long.toString((long) d) : Double.toString(d);
    }
    String in = indent + "  ";
    if (v instanceof Map) {
      Map<?, ?> m = (Map<?, ?>) v;
      if (m.isEmpty()) return "{}";
      List<String> parts = new ArrayList<>();
      for (Map.Entry<?, ?> e : m.entrySet()) parts.add(in + q(e.getKey().toString()) + ": " + json(e.getValue(), in));
      return "{\n" + String.join(",\n", parts) + "\n" + indent + "}";
    }
    if (v instanceof List) {
      List<?> l = (List<?>) v;
      if (l.isEmpty()) return "[]";
      List<String> parts = new ArrayList<>();
      for (Object x : l) parts.add(in + json(x, in));
      return "[\n" + String.join(",\n", parts) + "\n" + indent + "]";
    }
    return q(v.toString());
  }

  static Map<String, Object> obj(Object... kv) {
    Map<String, Object> m = new LinkedHashMap<>();
    for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
    return m;
  }

  static Double rate(long n, long d) { return d > 0 ? (double) n / d : null; }

  static List<Double> wilson(long k, long n) {
    if (n <= 0) return null;
    double z = 1.96, p = (double) k / n, d = 1.0 + z * z / n;
    double centre = (p + z * z / (2.0 * n)) / d;
    double half = z * Math.sqrt(p * (1.0 - p) / n + z * z / (4.0 * n * n)) / d;
    return Arrays.asList(Math.max(0.0, centre - half), Math.min(1.0, centre + half));
  }

  // ------------------------------------------------------------------ reading
  static Dataset<Row> parquet(SparkSession s, Path run, String table, String... cols) throws AuditError {
    Path p = run.resolve(table);
    if (!Files.isDirectory(p)) throw new AuditError("table " + table + " not found under the Spark output");
    Dataset<Row> d = s.read().parquet(p.toString());
    require(table, d, cols);
    return d;
  }

  static Dataset<Row> jsonTable(SparkSession s, Path export, String table, String... cols) throws AuditError {
    Path p = export.resolve("export").resolve(table);
    if (!Files.isDirectory(p)) throw new AuditError("J09 table export/" + table + " not found");
    // recursiveFileLookup turns off partition discovery: the year= and source= folders repeat
    // fields that each JSON record already holds.
    Dataset<Row> d = s.read().option("recursiveFileLookup", "true").option("pathGlobFilter", "part-*").json(p.toString());
    require("J09 " + table, d, cols);
    return d;
  }

  static void require(String table, Dataset<Row> d, String... cols) throws AuditError {
    List<String> have = Arrays.asList(d.columns());
    List<String> missing = new ArrayList<>();
    for (String c : cols) {
      String top = c.contains(".") ? c.substring(0, c.indexOf('.')) : c;
      if (!have.contains(top)) missing.add(c);
    }
    if (!missing.isEmpty()) throw new AuditError(table + ": missing column(s) " + missing + "; columns are " + have);
  }

  static Map<String, Object> check(String name, long bad, long total, String what) {
    return obj("check", name, "violations", bad, "of", total, "rate", rate(bad, total), "unit", what);
  }

  static long dup(Dataset<Row> d, String... cols) {
    Column[] c = Arrays.stream(cols).map(x -> col(x)).toArray(Column[]::new);
    return d.count() - d.select(c).distinct().count();
  }

  // ------------------------------------------------------------------ the audit
  static Map<String, Object> audit(SparkSession s, Path run, Path export, long seed, int sample, String window,
                                   List<String[]> rows) throws AuditError {
    // Every table of a collaboration run is partitioned by window: researchers, works and authored
    // rows repeat per window, so every key and every reference is taken within one window.
    Dataset<Row> researchers = parquet(s, run, "researchers", "window", "researcherId").select("window", "researcherId").cache();
    Dataset<Row> works = parquet(s, run, "works", "window", "workId").select("window", "workId").cache();
    Dataset<Row> authored = parquet(s, run, "authored", "window", "researcherId", "workId", "mentionId")
        .select("window", "researcherId", "workId", "mentionId").cache();
    Dataset<Row> edges = parquet(s, run, "coauthor-edges", "window", "edgeId", "researcherA", "researcherB",
        "jointPublicationCount", "firstCollaborationYear", "lastCollaborationYear")
        .select("window", "edgeId", "researcherA", "researcherB", "jointPublicationCount", "firstCollaborationYear", "lastCollaborationYear").cache();
    Dataset<Row> support = parquet(s, run, "coauthor-edge-support", "window", "edgeId", "researcherA", "researcherB",
        "workId", "year", "provenance.sourceRecordId")
        .select(col("window"), col("edgeId"), col("researcherA"), col("researcherB"), col("workId"), col("year"),
            col("provenance.sourceRecordId").as("sourceRecordId"), col("provenance.sourceDataset").as("sourceDataset")).cache();
    Dataset<Row> pairs = jsonTable(s, export, "pair-candidates", "mentionA", "mentionB", "workId", "sourceRecordId", "year")
        .select("mentionA", "mentionB", "workId", "sourceRecordId", "year");
    Dataset<Row> j09works = jsonTable(s, export, "works", "workId", "sourceRecordId").select("workId", "sourceRecordId").distinct();

    long nR = researchers.count(), nW = works.count(), nA = authored.count(), nE = edges.count(), nS = support.count();
    Map<String, Object> tables = obj("researchers", nR, "works", nW, "authored", nA, "coauthor-edges", nE,
        "coauthor-edge-support", nS, "j09PairCandidates", pairs.count(), "j09Works", j09works.count());
    Map<String, Object> perWindow = new LinkedHashMap<>();
    for (Row r : edges.groupBy("window").count().orderBy("window").collectAsList()) perWindow.put(r.getString(0), r.getLong(1));
    tables.put("edgesPerWindow", perWindow);

    Dataset<Row> rid = researchers.select(col("window").as("rw"), col("researcherId").as("rid")).distinct();
    Dataset<Row> wid = works.select(col("window").as("ww"), col("workId").as("wid")).distinct();
    Dataset<Row> eid = edges.select(col("edgeId").as("eid"), col("window").as("ew"), col("researcherA").as("ea"), col("researcherB").as("eb")).dropDuplicates("eid");
    List<Object> integrity = new ArrayList<>();
    long badEnd = edges.join(rid, edges.col("window").equalTo(col("rw")).and(edges.col("researcherA").equalTo(col("rid"))), "left_anti").count()
        + edges.join(rid, edges.col("window").equalTo(col("rw")).and(edges.col("researcherB").equalTo(col("rid"))), "left_anti").count();
    integrity.add(check("edge endpoint not a researcher of the edge's window", badEnd, 2 * nE, "edge endpoints"));
    integrity.add(check("support edgeId not an edge", support.join(eid, support.col("edgeId").equalTo(col("eid")), "left_anti").count(), nS, "support rows"));
    integrity.add(check("support workId not a work of the support row's window",
        support.join(wid, support.col("window").equalTo(col("ww")).and(support.col("workId").equalTo(col("wid"))), "left_anti").count(), nS, "support rows"));
    integrity.add(check("support endpoints or window differ from the edge's",
        support.join(eid, support.col("edgeId").equalTo(col("eid")))
            .where(not(col("researcherA").equalTo(col("ea")).and(col("researcherB").equalTo(col("eb"))).and(col("window").equalTo(col("ew"))))).count(), nS, "support rows"));
    integrity.add(check("authored researcherId not a researcher of the window",
        authored.join(rid, authored.col("window").equalTo(col("rw")).and(authored.col("researcherId").equalTo(col("rid"))), "left_anti").count(), nA, "authored rows"));
    integrity.add(check("authored workId not a work of the window",
        authored.join(wid, authored.col("window").equalTo(col("ww")).and(authored.col("workId").equalTo(col("wid"))), "left_anti").count(), nA, "authored rows"));
    integrity.add(check("edge not in canonical order or a self edge", edges.where(col("researcherA").geq(col("researcherB"))).count(), nE, "edges"));
    long nullKeys = edges.where(col("edgeId").isNull().or(col("researcherA").isNull()).or(col("researcherB").isNull())).count();
    integrity.add(check("edge with a null key", nullKeys, nE, "edges"));

    List<Object> duplicates = new ArrayList<>();
    duplicates.add(check("duplicate (window, researcherId)", dup(researchers, "window", "researcherId"), nR, "researcher rows"));
    duplicates.add(check("duplicate (window, workId)", dup(works, "window", "workId"), nW, "work rows"));
    duplicates.add(check("duplicate (window, researcherId, workId, mentionId) authored row", dup(authored, "window", "researcherId", "workId", "mentionId"), nA, "authored rows"));
    duplicates.add(check("duplicate edgeId", dup(edges, "edgeId"), nE, "edges"));
    duplicates.add(check("duplicate (window, researcherA, researcherB)", dup(edges, "window", "researcherA", "researcherB"), nE, "edges"));
    duplicates.add(check("duplicate (edgeId, workId) support row", dup(support, "edgeId", "workId"), nS, "support rows"));

    Dataset<Row> agg = support.groupBy("edgeId").agg(countDistinct("workId").as("sw"), min("year").as("sy0"), max("year").as("sy1"));
    Dataset<Row> joined = edges.join(agg, edges.col("edgeId").equalTo(agg.col("edgeId")), "left").drop(agg.col("edgeId"));
    long noSupport = joined.where(col("sw").isNull()).count();
    long supported = joined.where(col("sw").isNotNull().and(col("sw").equalTo(col("jointPublicationCount")))
        .and(col("sy0").equalTo(col("firstCollaborationYear"))).and(col("sy1").equalTo(col("lastCollaborationYear")))).count();
    long countMismatch = joined.where(col("sw").isNotNull().and(not(col("sw").equalTo(col("jointPublicationCount"))))).count();

    Dataset<Row> authoredR = authored.select(col("window").as("aw1"), col("researcherId").as("ar")).distinct();
    Dataset<Row> authoredW = authored.select(col("window").as("aw2"), col("workId").as("aw")).distinct();
    Dataset<Row> endpoints = edges.select(col("window").as("xw"), col("researcherA").as("x"))
        .union(edges.select(col("window").as("xw"), col("researcherB").as("x"))).distinct();
    List<Object> orphans = new ArrayList<>();
    orphans.add(check("edge without a support row", noSupport, nE, "edges"));
    orphans.add(check("researcher without an authored row in its window",
        researchers.join(authoredR, researchers.col("window").equalTo(col("aw1")).and(researchers.col("researcherId").equalTo(col("ar"))), "left_anti").count(), nR, "researcher rows"));
    orphans.add(check("work without an authored row in its window",
        works.join(authoredW, works.col("window").equalTo(col("aw2")).and(works.col("workId").equalTo(col("aw"))), "left_anti").count(), nW, "work rows"));
    long isolated = researchers.join(endpoints, researchers.col("window").equalTo(col("xw")).and(researchers.col("researcherId").equalTo(col("x"))), "left_anti").count();

    // provenance audit of a seeded sample
    Dataset<Row> sampled = edges.where(col("window").equalTo(window))
        .withColumn("h", sha2(concat(lit(seed + ":"), col("edgeId")), 256)).orderBy("h", "edgeId").limit(sample).cache();
    long nSampled = sampled.count();
    Dataset<Row> sup = support.join(sampled.select(col("edgeId").as("se")), support.col("edgeId").equalTo(col("se"))).drop("se");
    // A mention resolves to one researcher in every window; distinct keeps one row per mapping.
    Dataset<Row> mentionOf = authored.select(col("mentionId").as("m"), col("researcherId").as("r")).distinct();
    Dataset<Row> pm = pairs
        .join(mentionOf.toDF("ma", "ra"), pairs.col("mentionA").equalTo(col("ma")))
        .join(mentionOf.toDF("mb", "rb"), pairs.col("mentionB").equalTo(col("mb")))
        .select(col("workId").as("pw"), col("sourceRecordId").as("ps"), col("year").as("py"),
            least(col("ra"), col("rb")).as("pa"), greatest(col("ra"), col("rb")).as("pb")).distinct();
    Dataset<Row> traced = sup.join(pm, sup.col("workId").equalTo(col("pw")).and(sup.col("sourceRecordId").equalTo(col("ps")))
            .and(sup.col("researcherA").equalTo(col("pa"))).and(sup.col("researcherB").equalTo(col("pb"))), "left")
        .join(j09works.toDF("jw", "js"), sup.col("workId").equalTo(col("jw")).and(sup.col("sourceRecordId").equalTo(col("js"))), "left")
        .groupBy(sup.col("edgeId"), sup.col("workId"), sup.col("year"))
        .agg(max(col("pw").isNotNull().cast("int")).as("pairFound"),
            max(col("pw").isNotNull().and(col("py").equalTo(sup.col("year"))).cast("int")).as("yearOk"),
            max(col("jw").isNotNull().cast("int")).as("workFound"));
    Dataset<Row> perEdge = traced.groupBy("edgeId").agg(count(lit(1)).as("rowsN"), countDistinct("workId").as("worksN"),
        sum("pairFound").as("pairsOk"), sum("yearOk").as("yearsOk"), sum("workFound").as("worksOk"));
    long passed = 0;
    List<Row> sampleRows = sampled.join(perEdge, sampled.col("edgeId").equalTo(perEdge.col("edgeId")), "left").drop(perEdge.col("edgeId"))
        .orderBy("h", "edgeId").collectAsList();
    for (Row r : sampleRows) {
      long rowsN = r.isNullAt(r.fieldIndex("rowsN")) ? 0 : r.getLong(r.fieldIndex("rowsN"));
      long worksN = r.isNullAt(r.fieldIndex("worksN")) ? 0 : r.getLong(r.fieldIndex("worksN"));
      long pairsOk = r.isNullAt(r.fieldIndex("pairsOk")) ? 0 : r.getLong(r.fieldIndex("pairsOk"));
      long yearsOk = r.isNullAt(r.fieldIndex("yearsOk")) ? 0 : r.getLong(r.fieldIndex("yearsOk"));
      long worksOk = r.isNullAt(r.fieldIndex("worksOk")) ? 0 : r.getLong(r.fieldIndex("worksOk"));
      long jpc = ((Number) r.get(r.fieldIndex("jointPublicationCount"))).longValue();
      List<String> why = new ArrayList<>();
      if (rowsN == 0) why.add("no support row");
      if (worksN != jpc) why.add("support works " + worksN + " != jointPublicationCount " + jpc);
      if (pairsOk < rowsN) why.add((rowsN - pairsOk) + " support row(s) without a matching J09 pair candidate");
      if (yearsOk < pairsOk) why.add((pairsOk - yearsOk) + " support row(s) whose year differs from J09");
      if (worksOk < rowsN) why.add((rowsN - worksOk) + " support row(s) without the J09 work record");
      boolean ok = why.isEmpty();
      if (ok) passed++;
      rows.add(new String[] {r.getString(r.fieldIndex("edgeId")), r.getString(r.fieldIndex("window")),
          r.getString(r.fieldIndex("researcherA")), r.getString(r.fieldIndex("researcherB")), Long.toString(jpc),
          Long.toString(rowsN), Long.toString(worksN), Long.toString(pairsOk), Long.toString(worksOk),
          ok ? "pass" : "FAIL", ok ? "" : String.join("; ", why)});
    }
    Map<String, Object> provenance = obj("window", window, "seed", seed, "requested", (long) sample, "sampled", nSampled,
        "passed", passed, "failed", nSampled - passed, "passRate", rate(passed, nSampled), "wilson95", wilson(passed, nSampled),
        "sampling", "edges of the window ordered by sha256(\"<seed>:<edgeId>\") then edgeId; the first n",
        "rule", "every support row matches a J09 pair candidate (workId, sourceRecordId, year; mentions mapped through authored to the two researchers) and a J09 work (workId, sourceRecordId); support works equal jointPublicationCount");

    Map<String, Object> violations = new LinkedHashMap<>();
    Path iv = run.resolve("integrity-violations");
    // A run with no recorded violation writes only _SUCCESS (and .crc files): zero violations. Any visible
    // data file is read as Parquet, so an unreadable one still fails. Hidden names follow Spark (_ or . prefix).
    boolean hasData;
    try (java.util.stream.Stream<Path> files = Files.isDirectory(iv) ? Files.walk(iv) : java.util.stream.Stream.empty()) {
      hasData = files.anyMatch(f -> Files.isRegularFile(f) && !f.getFileName().toString().startsWith("_")
          && !f.getFileName().toString().startsWith("."));
    } catch (IOException e) {
      throw new AuditError("integrity-violations cannot be listed: " + e.getMessage());
    }
    if (hasData) {
      for (Row r : s.read().parquet(iv.toString()).groupBy("job", "code").count().orderBy("job", "code").collectAsList())
        violations.put(r.getString(0) + "/" + r.getString(1), r.getLong(2));
    }
    return obj("schemaVersion", "eval-graph-audit-v1", "sparkVersion", s.version(), "tables", tables,
        "integrity", integrity, "duplicates", duplicates, "orphans", orphans,
        "isolatedResearchers", obj("count", isolated, "of", nR, "note", "researchers with no coauthor edge in any window (single-author or self-pair-only work); not an integrity error"),
        "edgeSupport", obj("supported", supported, "of", nE, "rate", rate(supported, nE), "withoutSupport", noSupport,
            "countMismatch", countMismatch,
            "rule", "support rows name exactly jointPublicationCount distinct works and span firstCollaborationYear..lastCollaborationYear"),
        "provenanceAudit", provenance, "recordedIntegrityViolations", violations);
  }

  // ------------------------------------------------------------------ main
  public static void main(String[] argv) throws Exception {
    Map<String, String> a = new LinkedHashMap<>();
    a.put("--master", "local[2]");
    for (int i = 0; i < argv.length; i += 2) {
      if (i + 1 >= argv.length || !Arrays.asList("--spark-output", "--j09-export", "--out", "--seed", "--sample", "--audit-window", "--master").contains(argv[i])) {
        System.err.println("usage: GraphAudit.java --spark-output <dir> --j09-export <dir> --out <dir> --seed <long> --sample <n> --audit-window <label> [--master local[2]]");
        System.exit(2);
      }
      a.put(argv[i], argv[i + 1]);
    }
    for (String k : new String[] {"--spark-output", "--j09-export", "--out", "--seed", "--sample", "--audit-window"}) {
      if (!a.containsKey(k)) { System.err.println("missing " + k); System.exit(2); }
    }
    Path out = Paths.get(a.get("--out"));
    Path js = out.resolve("graph-audit.json"), ts = out.resolve("provenance-audit.tsv");
    if (!Files.isDirectory(out) || Files.exists(js) || Files.exists(ts)) {
      System.err.println("ERROR --out must be an existing directory without graph-audit.json or provenance-audit.tsv (write-once)");
      System.exit(1);
    }
    SparkSession s = SparkSession.builder().appName("eval-graph-audit").master(a.get("--master"))
        .config("spark.ui.enabled", "false").config("spark.sql.shuffle.partitions", "8")
        .config("spark.sql.session.timeZone", "UTC").getOrCreate();
    s.sparkContext().setLogLevel("WARN");
    int code = 0;
    try {
      List<String[]> rows = new ArrayList<>();
      Map<String, Object> result = audit(s, Paths.get(a.get("--spark-output")), Paths.get(a.get("--j09-export")),
          Long.parseLong(a.get("--seed")), Integer.parseInt(a.get("--sample")), a.get("--audit-window"), rows);
      StringBuilder t = new StringBuilder("edgeId\twindow\tresearcherA\tresearcherB\tjointPublicationCount\tsupportRows\tsupportWorks\tpairsTraced\tworksTraced\tresult\treason\n");
      for (String[] r : rows) t.append(String.join("\t", r)).append('\n');
      Files.write(ts, t.toString().getBytes(StandardCharsets.UTF_8), StandardOpenOption.CREATE_NEW);
      Files.write(js, (json(result, "") + "\n").getBytes(StandardCharsets.UTF_8), StandardOpenOption.CREATE_NEW);
      Map<?, ?> p = (Map<?, ?>) result.get("provenanceAudit");
      System.out.println(String.format(Locale.ROOT, "OK edges=%s sampled=%s passed=%s", ((Map<?, ?>) result.get("tables")).get("coauthor-edges"), p.get("sampled"), p.get("passed")));
    } catch (AuditError | IOException e) {
      System.err.println("ERROR " + e.getMessage());
      code = 1;
    } finally {
      s.stop();
    }
    System.exit(code);
  }
}
