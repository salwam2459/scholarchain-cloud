package scholarchain.spark.jobs

import org.apache.spark.sql.{functions => F, DataFrame}
import scholarchain.core.SchemaVersions
import scholarchain.core.normalization.TextNormalization
import scholarchain.spark.{IdentityExportSettings, Windows}
import scholarchain.spark.FreshJoins._

/**
 * A bounded list property: the encoded kept entries, the full list length, and whether it was cut.
 */
final case class EncodedList(encoded: String, total: Int, truncated: Boolean)

/**
 * The bounded affiliation-institution list: [[EncodedList]] fields plus `unnamed`, the number of
 * distinct institution IDs (before the bound) that have no row in the `institutions` input.
 */
final case class EncodedInstitutions(
    encoded: String,
    total: Int,
    truncated: Boolean,
    unnamed: Int
)

/**
 * The `researcher-identity` table: the canonical identity of every researcher of a window, as flat
 * scalar columns, so a loader can attach it to the RESEARCHER node as typed properties (Neptune
 * openCypher CSV knows only String, Int, Long, Double, and Bool). It is part of job 1 (producer
 * [[scholarchain.spark.Producers.Identity]]) and is derived from the `researchers` table (which job
 * 1 derives from the entity-resolution decisions and the Hadoop author mentions), the mention to
 * researcher mapping of identity resolution, the Hadoop J09 `author-affiliations` table (core
 * `AuthorAffiliation`, decoded and validated with `Wire.decode`), and the J09 `institutions` table
 * (for institution names). No value is computed anew except `nameKey` (core
 * `TextNormalization.normalizeName` of `displayName`), the affiliation aggregation, and the list
 * encodings.
 *
 * Inclusion rule: one row per row of `researchers` (researchers with at least one valid AUTHORED
 * edge whose year is in the window). Identity is window-independent, so a researcher's identity
 * values are equal in every window that contains it. The affiliation columns follow the same rule:
 * they aggregate the affiliation records of every mention of the researcher, whatever the work's
 * year, so they are not a statement about where the researcher was during the window.
 *
 * Affiliations are disambiguation context only, never identity evidence: identity resolution does
 * not read them, no researcher ID or merge depends on them, and two researchers with equal
 * affiliations stay two researchers.
 *
 * Columns (schema [[SchemaVersion]], also written in column `identitySchemaVersion`), in order:
 *
 *   - `window` (string): the partition column, `YYYY-YYYY`.
 *   - `researcherId` (string): the core researcher ID (the node ID).
 *   - `nameKey` (string): `TextNormalization.normalizeName(displayName)`. A dblp homonym suffix is
 *     removed, so `Jie Liu 0001` and `Jie Liu 0002` share the key `jie liu` while staying two
 *     researchers (two IDs, two rows).
 *   - `displayName` (string): the most frequent raw name of the researcher's mentions (ties: the
 *     smallest name), unchanged source text.
 *   - `externalIds` (string): JSON array (encoding [[ListEncoding]]) of objects
 *     `{"scheme":<core ExternalIdScheme wire>,"value":<normalized value>}`, distinct, sorted by
 *     scheme then value (Java `String.compareTo`), at most `identity-export.max-external-ids`
 *     entries (the first ones in that order). `[]` when the researcher has none.
 *   - `externalIdCount` (int): the number of distinct external IDs before the bound.
 *   - `externalIdsTruncated` (boolean): `externalIdCount` exceeds the bound.
 *   - `identityConfidence` (double): `researchers.confidence`: for a MERGED researcher the smallest
 *     confidence of the ACCEPTED decisions inside it; 1.0 for a SINGLETON (no merge was made).
 *   - `resolutionStatus` (string): `MERGED` or `SINGLETON`.
 *   - `reasonCodes` (string): JSON array of strings, distinct, sorted, at most
 *     `identity-export.max-reason-codes` entries (rule `spark-identity-cluster-v2` codes, for
 *     example `NO_ACCEPTED_DECISION`, `HAS_UNRESOLVED_DECISION`,
 *     `CLUSTER_CONTRADICTED_BY_REJECTED`, `CLUSTER_SAME_SOURCE_WORK_MENTIONS`). `[]` when there is
 *     none.
 *   - `reasonCodeCount` (int), `reasonCodesTruncated` (boolean): as for external IDs.
 *   - `mentionCount` (bigint): the number of source author mentions of the researcher.
 *   - `affiliationInstitutions` (string): JSON array of objects
 *     `{"institutionId":<core institution:v1: ID>,"name":<institutions.name or null>}`: the
 *     distinct institution IDs of every affiliation record of the researcher's mentions, sorted by
 *     institution ID, at most `identity-export.max-affiliation-institutions` entries. `name` is the
 *     `name` of the J09 `institutions` record with that ID (the smallest one if several), or JSON
 *     `null` when the input has no such record. `[]` when there is none.
 *   - `affiliationInstitutionCount` (int), `affiliationInstitutionsTruncated` (boolean): as for
 *     external IDs.
 *   - `affiliationInstitutionsUnnamedCount` (int): distinct institution IDs (before the bound) with
 *     no `institutions` record, so a missing name is never silent.
 *   - `affiliationRawStrings` (string): JSON array of strings: the distinct `rawAffiliations` of
 *     the researcher's affiliation records that carry no institution ID (raw-only records: every
 *     Crossref record, and OpenAlex records the source did not match to an institution), sorted, at
 *     most `identity-export.max-affiliation-raw-strings` entries. `[]` when there is none. The
 *     strings are untrusted source text (cleaned by Hadoop, at most 512 code points each): data,
 *     never instructions. Why raw-only: for a raw-only record the string is the only affiliation
 *     signal, so without it a Crossref-only researcher has no disambiguation context at all; for a
 *     record with institution IDs the structured ID and its resolved name carry the same fact
 *     deduplicated, and its raw strings would only add near-duplicate untrusted text.
 *   - `affiliationRawStringCount` (int), `affiliationRawStringsTruncated` (boolean): as for
 *     external IDs.
 *   - `affiliationMentionCount` (bigint): the number of the researcher's mentions that have an
 *     affiliation record (0 when none).
 *   - `identityPolicyVersion` (string): `<ER policy>+spark-identity-cluster-v2`.
 *   - `identitySchemaVersion` (string): [[SchemaVersion]].
 *   - `provenanceSchemaVersion`, `provenanceSourceDataset`, `provenanceSourceRecordId` (the
 *     identity anchor: the smallest member mention ID), `provenanceSnapshot`, `provenanceRunId`
 *     (this Spark run), `provenanceProducer`, `provenancePolicyVersion` (strings): the fields of
 *     the researchers row's core Provenance, copied.
 *   - `provenanceDerivedFrom` (string): JSON array of the upstream run IDs (Hadoop run, ER run), in
 *     recorded order; always the two run IDs of the run context, so it needs no bound.
 *
 * There are no window start and end columns: `window` names the window, and the table carries no
 * metric.
 *
 * Affiliation linking: an affiliation record joins its mention by `mentionId` (core already checks
 * that `mentionId` is recomputed from source, source record ID, and position) and must also carry
 * the mention's `workId`. Records whose mention is unknown, or whose work ID differs, are not used;
 * [[affiliationInputStats]] counts them for the run summary.
 *
 * Partitioning and shuffles: the affiliation records join the mention identity by `mentionId`
 * (shuffle); the institution IDs are exploded, made distinct per (researcherId, institutionId)
 * (shuffle), joined to the institution names by `institutionId` (shuffle; the names are first
 * reduced to one per ID), and grouped by `researcherId` (shuffle); the raw strings are made
 * distinct per (researcherId, string) and grouped by `researcherId` (shuffle); the per-researcher
 * results join the windowed `researchers` table by `researcherId` (shuffle, left join). The
 * encodings are UDFs over one row. Nothing is cached; the decoded input RDDs are persisted by
 * `Inputs.decode` and the mention identity is checkpointed by identity resolution. The write
 * repartitions by (window, researcherId) like every table.
 */
object ResearcherIdentityExport {

  val Table = "researcher-identity"
  val SchemaVersion = "spark-researcher-identity-v2"

  /** Every list property is a compact JSON array (UTF-8, no whitespace) written by ujson. */
  val ListEncoding = "json-array-v1"

  /** The Hadoop J09 export table that holds core `AuthorAffiliation` records. */
  val AffiliationInputTable = "author-affiliations"

  val KeyColumns: Seq[String] = Seq("researcherId")

  /** Column names and Spark SQL types (`DataType.simpleString`), in table order. */
  val Columns: Vector[(String, String)] = Vector(
    Windows.Label -> "string",
    "researcherId" -> "string",
    "nameKey" -> "string",
    "displayName" -> "string",
    "externalIds" -> "string",
    "externalIdCount" -> "int",
    "externalIdsTruncated" -> "boolean",
    "identityConfidence" -> "double",
    "resolutionStatus" -> "string",
    "reasonCodes" -> "string",
    "reasonCodeCount" -> "int",
    "reasonCodesTruncated" -> "boolean",
    "mentionCount" -> "bigint",
    "affiliationInstitutions" -> "string",
    "affiliationInstitutionCount" -> "int",
    "affiliationInstitutionsTruncated" -> "boolean",
    "affiliationInstitutionsUnnamedCount" -> "int",
    "affiliationRawStrings" -> "string",
    "affiliationRawStringCount" -> "int",
    "affiliationRawStringsTruncated" -> "boolean",
    "affiliationMentionCount" -> "bigint",
    "identityPolicyVersion" -> "string",
    "identitySchemaVersion" -> "string",
    "provenanceSchemaVersion" -> "string",
    "provenanceSourceDataset" -> "string",
    "provenanceSourceRecordId" -> "string",
    "provenanceSnapshot" -> "string",
    "provenanceRunId" -> "string",
    "provenanceProducer" -> "string",
    "provenancePolicyVersion" -> "string",
    "provenanceDerivedFrom" -> "string"
  )

  /** The name key of a display name (null for null). */
  def nameKey(displayName: String): String =
    if (displayName == null) null else TextNormalization.normalizeName(displayName)

  /** External IDs as (scheme, value): distinct, sorted, bounded by `max` (>= 1). */
  def encodeExternalIds(ids: Seq[(String, String)], max: Int): EncodedList = {
    require(max >= 1, s"max must be >= 1, got $max")
    val all = ids.filter { case (s, v) => s != null && v != null }.distinct.sorted
    val kept = all.take(max)
    EncodedList(
      ujson.write(ujson.Arr.from(kept.map { case (s, v) =>
        ujson.Obj("scheme" -> s, "value" -> v)
      })),
      all.size,
      all.size > max
    )
  }

  /**
   * Affiliation institutions as (institution ID, name or null): one entry per distinct non-null ID
   * (its smallest non-null name, or null when it has none), sorted by ID, bounded by `max` (>= 1).
   */
  def encodeInstitutions(institutions: Seq[(String, String)], max: Int): EncodedInstitutions = {
    require(max >= 1, s"max must be >= 1, got $max")
    val all: Vector[(String, Option[String])] = institutions
      .filter(_._1 != null)
      .groupBy(_._1)
      .toVector
      .map { case (id, xs) =>
        val names = xs.flatMap(x => Option(x._2))
        id -> (if (names.isEmpty) None else Some(names.min))
      }
      .sortBy(_._1)
    val kept = all.take(max)
    EncodedInstitutions(
      ujson.write(ujson.Arr.from(kept.map { case (id, name) =>
        ujson.Obj(
          "institutionId" -> ujson.Str(id),
          "name" -> name.fold[ujson.Value](ujson.Null)(ujson.Str(_))
        )
      })),
      all.size,
      all.size > max,
      all.count(_._2.isEmpty)
    )
  }

  /** Strings: distinct, sorted, bounded by `max` (>= 1). */
  def encodeStrings(xs: Seq[String], max: Int): EncodedList = {
    require(max >= 1, s"max must be >= 1, got $max")
    val all = xs.filter(_ != null).distinct.sorted
    EncodedList(
      ujson.write(ujson.Arr.from(all.take(max).map(ujson.Str(_)))),
      all.size,
      all.size > max
    )
  }

  /** Strings in their given order, unbounded (only for the fixed-size provenance lists). */
  def encodeOrdered(xs: Seq[String]): String =
    ujson.write(ujson.Arr.from(Option(xs).getOrElse(Seq.empty).map(x => ujson.Str(x))))

  /**
   * The `author-affiliations` entry of the Hadoop export manifest: its record count, or why the
   * export cannot be used. The entry must exist (an export made before Phase 9 has none, and
   * reading it would silently give every researcher empty affiliations) and must name the current
   * core `AuthorAffiliation` schema with contract `core`.
   */
  def affiliationManifestRecords(manifest: ujson.Value): Either[String, Long] = {
    val tables = manifest.objOpt.flatMap(_.get("tables")).flatMap(_.arrOpt)
    val entries = tables.toVector.flatten.filter(t =>
      t.objOpt.flatMap(_.get("table")).flatMap(_.strOpt).contains(AffiliationInputTable)
    )
    def field(o: ujson.Value, k: String) = o.obj.get(k)
    val expected = SchemaVersions.AuthorAffiliation.current
    entries match {
      case Vector(e) =>
        val schema = field(e, "schemaVersion").flatMap(_.strOpt)
        val contract = field(e, "contract").flatMap(_.strOpt)
        val records = field(e, "records").flatMap(_.numOpt)
        if (!schema.contains(expected))
          Left(s"export manifest $AffiliationInputTable schema ${schema.orNull} != $expected")
        else if (!contract.contains("core"))
          Left(s"export manifest $AffiliationInputTable contract ${contract.orNull} != core")
        else
          records match {
            case Some(n) if n >= 0 && n == math.floor(n) => Right(n.toLong)
            case _ => Left(s"export manifest $AffiliationInputTable has no valid record count")
          }
      case Vector() =>
        Left(
          s"export manifest lists no $AffiliationInputTable table (a Hadoop export made before " +
            "Phase 9); re-run Hadoop J09"
        )
      case _ => Left(s"export manifest lists $AffiliationInputTable more than once")
    }
  }

  /**
   * Affiliation records joined to their mention: (researcherId, mentionId, institutionIds,
   * rawAffiliations), only records whose mention is known and whose work ID matches it.
   */
  def linkedAffiliations(mentionIdentity: DataFrame, affiliations: DataFrame): DataFrame =
    affiliations
      .select(
        F.col("mentionId"),
        F.col("workId").as("_affWorkId"),
        F.col("institutionIds"),
        F.col("rawAffiliations")
      )
      .joinFresh(mentionIdentity.select("mentionId", "workId", "researcherId"), Seq("mentionId"))
      .where(F.col("_affWorkId") === F.col("workId"))
      .select("researcherId", "mentionId", "institutionIds", "rawAffiliations")

  /**
   * One row per researcher with at least one linked affiliation record: `_inst` (array of
   * (institutionId, name) arrays, distinct IDs, name null when unknown), `_raw` (distinct raw
   * strings of raw-only records, null when none), and `affiliationMentionCount`.
   */
  def perResearcherAffiliations(
      mentionIdentity: DataFrame,
      affiliations: DataFrame,
      institutions: DataFrame
  ): DataFrame = {
    val linked = linkedAffiliations(mentionIdentity, affiliations)
    val names = institutions
      .groupBy(F.col("entityId").as("institutionId"))
      .agg(F.min("name").as("institutionName"))
    val inst = linked
      .select(F.col("researcherId"), F.explode(F.col("institutionIds")).as("institutionId"))
      .distinct()
      .joinFresh(names, Seq("institutionId"), "left")
      .groupBy("researcherId")
      .agg(F.collect_list(F.array(F.col("institutionId"), F.col("institutionName"))).as("_inst"))
    val raw = linked
      .where(F.size(F.col("institutionIds")) === 0)
      .select(F.col("researcherId"), F.explode(F.col("rawAffiliations")).as("raw"))
      .distinct()
      .groupBy("researcherId")
      .agg(F.collect_list(F.col("raw")).as("_raw"))
    linked
      .groupBy("researcherId")
      .agg(F.countDistinct("mentionId").cast("long").as("affiliationMentionCount"))
      .joinFresh(inst, Seq("researcherId"), "left")
      .joinFresh(raw, Seq("researcherId"), "left")
  }

  /**
   * Input-side affiliation counts for the run summary (aggregates only): records read, linked, with
   * an unknown mention, with a work ID that differs from the mention's, with institution IDs,
   * raw-only, distinct institution IDs, and distinct institution IDs with no institutions record.
   */
  def affiliationInputStats(
      mentionIdentity: DataFrame,
      affiliations: DataFrame,
      institutions: DataFrame
  ): Map[String, Long] = {
    def n(c: org.apache.spark.sql.Column) = F.sum(F.when(c, 1L).otherwise(0L))
    val joined = affiliations
      .select(
        F.col("mentionId"),
        F.col("workId").as("_affWorkId"),
        F.col("institutionIds")
      )
      .joinFresh(
        mentionIdentity.select(F.col("mentionId"), F.col("workId").as("_mentionWorkId")),
        Seq("mentionId"),
        "left"
      )
    val r = joined
      .agg(
        F.count(F.lit(1)).as("records"),
        n(F.col("_mentionWorkId") === F.col("_affWorkId")).as("recordsLinked"),
        n(F.col("_mentionWorkId").isNull).as("recordsMentionUnknown"),
        n(F.col("_mentionWorkId") =!= F.col("_affWorkId")).as("recordsWorkMismatch"),
        n(F.size(F.col("institutionIds")) > 0).as("recordsWithInstitutionIds"),
        n(F.size(F.col("institutionIds")) === 0).as("recordsRawOnly")
      )
      .head()
    def get(k: String): Long = Option(r.getAs[Any](k)).fold(0L)(_.asInstanceOf[Long])
    val ids = affiliations
      .select(F.explode(F.col("institutionIds")).as("institutionId"))
      .distinct()
    val unnamed = ids
      .joinFresh(
        institutions.select(F.col("entityId").as("institutionId")),
        Seq("institutionId"),
        "left_anti"
      )
      .count()
    Map(
      "records" -> get("records"),
      "recordsLinked" -> get("recordsLinked"),
      "recordsMentionUnknown" -> get("recordsMentionUnknown"),
      "recordsWorkMismatch" -> get("recordsWorkMismatch"),
      "recordsWithInstitutionIds" -> get("recordsWithInstitutionIds"),
      "recordsRawOnly" -> get("recordsRawOnly"),
      "distinctInstitutionIds" -> ids.count(),
      "institutionIdsWithoutInstitutionRecord" -> unnamed
    )
  }

  /**
   * The table from the windowed `researchers` table of job 1, the mention identity of identity
   * resolution (mentionId, workId, researcherId), the decoded affiliation records
   * ([[scholarchain.spark.io.AffiliationRow]] columns), and the decoded institution records
   * ([[scholarchain.spark.io.EntityRow]] columns).
   */
  def build(
      researchers: DataFrame,
      mentionIdentity: DataFrame,
      affiliations: DataFrame,
      institutions: DataFrame,
      s: IdentityExportSettings
  ): DataFrame = {
    val maxIds = s.maxExternalIds
    val maxCodes = s.maxReasonCodes
    val maxInst = s.maxAffiliationInstitutions
    val maxRaw = s.maxAffiliationRawStrings
    require(
      maxIds >= 1 && maxCodes >= 1 && maxInst >= 1 && maxRaw >= 1,
      s"identity export bounds must be >= 1: $s"
    )
    def pairs(xs: Seq[Seq[String]]): Seq[(String, String)] =
      Option(xs).getOrElse(Seq.empty).map(p => (p.headOption.orNull, p.lift(1).orNull))
    val idsUdf = F.udf((ids: Seq[Seq[String]]) => encodeExternalIds(pairs(ids), maxIds))
    val codesUdf =
      F.udf((xs: Seq[String]) => encodeStrings(Option(xs).getOrElse(Seq.empty), maxCodes))
    val instUdf = F.udf((xs: Seq[Seq[String]]) => encodeInstitutions(pairs(xs), maxInst))
    val rawUdf =
      F.udf((xs: Seq[String]) => encodeStrings(Option(xs).getOrElse(Seq.empty), maxRaw))
    val nameKeyUdf = F.udf((n: String) => nameKey(n))
    val orderedUdf = F.udf((xs: Seq[String]) => encodeOrdered(xs))
    val p = "provenance"
    researchers
      .joinFresh(
        perResearcherAffiliations(mentionIdentity, affiliations, institutions),
        Seq("researcherId"),
        "left"
      )
      .withColumn(
        "_ids",
        idsUdf(F.transform(F.col("externalIds"), x => F.array(x("scheme"), x("value"))))
      )
      .withColumn("_codes", codesUdf(F.col("reasonCodes")))
      .withColumn("_instEnc", instUdf(F.col("_inst")))
      .withColumn("_rawEnc", rawUdf(F.col("_raw")))
      .select(
        F.col(Windows.Label),
        F.col("researcherId"),
        nameKeyUdf(F.col("displayName")).as("nameKey"),
        F.col("displayName"),
        F.col("_ids.encoded").as("externalIds"),
        F.col("_ids.total").as("externalIdCount"),
        F.col("_ids.truncated").as("externalIdsTruncated"),
        F.col("confidence").cast("double").as("identityConfidence"),
        F.col("resolutionStatus"),
        F.col("_codes.encoded").as("reasonCodes"),
        F.col("_codes.total").as("reasonCodeCount"),
        F.col("_codes.truncated").as("reasonCodesTruncated"),
        F.col("mentionCount").cast("long").as("mentionCount"),
        F.col("_instEnc.encoded").as("affiliationInstitutions"),
        F.col("_instEnc.total").as("affiliationInstitutionCount"),
        F.col("_instEnc.truncated").as("affiliationInstitutionsTruncated"),
        F.col("_instEnc.unnamed").as("affiliationInstitutionsUnnamedCount"),
        F.col("_rawEnc.encoded").as("affiliationRawStrings"),
        F.col("_rawEnc.total").as("affiliationRawStringCount"),
        F.col("_rawEnc.truncated").as("affiliationRawStringsTruncated"),
        F.coalesce(F.col("affiliationMentionCount"), F.lit(0L)).as("affiliationMentionCount"),
        F.col("identityPolicyVersion"),
        F.lit(SchemaVersion).as("identitySchemaVersion"),
        F.col(s"$p.schemaVersion").as("provenanceSchemaVersion"),
        F.col(s"$p.sourceDataset").as("provenanceSourceDataset"),
        F.col(s"$p.sourceRecordId").as("provenanceSourceRecordId"),
        F.col(s"$p.snapshot").as("provenanceSnapshot"),
        F.col(s"$p.runId").as("provenanceRunId"),
        F.col(s"$p.producer").as("provenanceProducer"),
        F.col(s"$p.policyVersion").as("provenancePolicyVersion"),
        orderedUdf(F.col(s"$p.derivedFrom")).as("provenanceDerivedFrom")
      )
  }
}
