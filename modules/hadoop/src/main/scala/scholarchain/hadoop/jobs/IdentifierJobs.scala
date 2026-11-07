package scholarchain.hadoop.jobs

import org.apache.hadoop.conf.{Configuration, Configured}
import org.apache.hadoop.util.{Tool, ToolRunner}
import scholarchain.core.*
import scholarchain.hadoop.common.*
import scholarchain.hadoop.matching.*
import scholarchain.core.normalization.Identifiers
import scholarchain.core.resolution.OrcidProfile
import scholarchain.hadoop.sources.DoiRequest

/** Shared helpers of J03 to J09. */
object ChainRecords {

  def derived(
      stage: StageSettings,
      producer: String,
      sourceRecordId: String,
      policy: String,
      from: Vector[String]
  ): Provenance =
    Provenance(
      SchemaVersions.Provenance.current,
      SourceType.ScholarChain,
      sourceRecordId,
      stage.snapshot,
      stage.runId,
      producer,
      Some(policy),
      from
    )

  /** Decodes a WorkRecord line and checks its snapshot; Left is (reject code, reasons). */
  def work(line: String, snapshots: SnapshotSet): Either[(String, Vector[String]), WorkRecord] =
    Wire.decode[WorkRecord](line) match {
      case Left(errs) =>
        Left((StageRejects.decodeReason(errs, "$.workId"), StageRejects.describe(errs)))
      case Right(w) if !snapshots.all.contains(w.provenance.snapshot) =>
        Left(
          (
            StageRejectReason.SnapshotMismatch,
            Vector(s"snapshot '${w.provenance.snapshot}' is not a run snapshot")
          )
        )
      case Right(w) => Right(w)
    }

  /** Decodes and validates a core record line; Left is (reject code, reasons). */
  def decode[A: upickle.default.ReadWriter: Validator](
      line: String,
      keyPath: String
  ): Either[(String, Vector[String]), A] =
    Wire
      .decode[A](line)
      .left
      .map(errs => (StageRejects.decodeReason(errs, keyPath), StageRejects.describe(errs)))

  def read[A: upickle.default.Reader](line: String): Either[(String, Vector[String]), A] =
    scala.util
      .Try(upickle.default.read[A](line))
      .toEither
      .left
      .map(e =>
        (
          StageRejectReason.SchemaFailure,
          Vector(s"${e.getClass.getSimpleName}: ${Option(e.getMessage).getOrElse("")}".take(500))
        )
      )
}

// ============================================================================================ J03

/**
 * J03 ExactIdentifierIndexJob: works (DBLP, OpenAlex, Crossref), ORCID profiles, and DOI requests
 * -> one index entry per normalized identifier, plus conflicts, oversize identifiers, and rejects.
 * Contract: `modules/hadoop/docs/J03-J04-exact-identifiers.md`.
 */
object ExactIdentifierIndexJob {
  val Name = "j03-exact-identifier-index"
  val Producer = "hadoop.j03-exact-identifier-index"
  val ctr = new Ctr("scholarchain.j03")

  val IndexDir = "index"
  val ConflictsDir = "conflicts"
  val OversizeDir = "oversize-identifiers"

  val mapSide: Vector[String] =
    Vector("MAP_ACCEPTED", "BLANK_LINES", "POSTINGS_EMITTED") ++
      ChainSettings.J03Kinds.map(k => s"INPUT_${Ctr.token(k._1)}") ++
      StageRejectReason.all.map(c => s"REJECT_$c") ++
      Identifiers.all.flatMap(s =>
        Vector(s"POSTINGS_${Ctr.token(s)}", s"INVALID_IDENTIFIER_${Ctr.token(s)}")
      )

  val RequestRates: Vector[String] = Vector(
    "REQUESTED_DOIS",
    "REQUESTED_WITH_OPENALEX",
    "REQUESTED_WITH_CROSSREF",
    "REQUESTED_WITH_DBLP_WORK",
    "REQUESTED_MISSING_OPENALEX",
    "REQUESTED_MISSING_CROSSREF",
    "REQUESTED_MISSING_BOTH",
    "REQUESTED_BY_SEVERAL_DBLP_KEYS"
  )

  val reduceSide: Vector[String] =
    Vector(
      "IDENTIFIERS",
      "INDEX_ENTRIES",
      "DUPLICATE_POSTINGS",
      "CONFLICT_IDENTIFIERS",
      "OVERSIZE_IDENTIFIER_GROUP",
      "CROSS_SOURCE_IDENTIFIERS",
      "PROFILES_WITH_MENTIONS"
    ) ++ Identifiers.all.map(s => s"INDEX_ENTRIES_${Ctr.token(s)}") ++ RequestRates

  def main(args: Array[String]): Unit =
    sys.exit(ToolRunner.run(new Configuration(), new ExactIdentifierIndexJob, args))

  def settings(conf: Configuration): J03Settings = ChainSettings.orThrow(ChainSettings.j03(conf))

  def run(conf: Configuration): Either[Vector[String], JobResult] =
    ChainSettings.j03(conf).flatMap { s =>
      JobDriver.run(
        conf,
        s.stage,
        Name,
        () => ChainJob.requireInputs(conf, s.inputs),
        job =>
          ChainJob.configure(
            job,
            classOf[ExactIdentifierIndexJob],
            s.inputs,
            classOf[ExactIdentifierIndexMapper],
            classOf[ExactIdentifierIndexReducer]
          ),
        (job, fs, root) => {
          val c = job.getCounters.getGroup(ctr.group)
          def v(n: String): Long = c.findCounter(n).getValue
          val req = v("REQUESTED_DOIS").toDouble
          def rate(n: String): ujson.Value =
            if (req == 0) ujson.Null else ujson.Num(math.rint(v(n) / req * 1e4) / 1e4)
          val stats = OutputFiles
            .readDir(fs, new org.apache.hadoop.fs.Path(root, StageKeys.StatsDir), conf)
            .map(l => upickle.default.read[BlockStat](l))
          val largest = stats.reduceOption(BlockStat.max)
          Vector(
            "inputs" -> ChainJob.inputsJson(conf, s.inputs),
            "maxPostings" -> ujson.Num(s.maxPostings),
            "outputs" -> ujson.Arr(IndexDir, ConflictsDir, OversizeDir, StageKeys.RejectsDir),
            "requestedDoiMatchRates" -> ujson.Obj(
              "requested" -> req,
              "openalex" -> rate("REQUESTED_WITH_OPENALEX"),
              "crossref" -> rate("REQUESTED_WITH_CROSSREF"),
              "dblpWork" -> rate("REQUESTED_WITH_DBLP_WORK"),
              "missingBoth" -> v("REQUESTED_MISSING_BOTH").toDouble
            ),
            "largestIdentifierGroup" -> largest
              .map(b =>
                ujson.Obj(
                  "identifier" -> b.blockKey,
                  "postings" -> b.size.toDouble,
                  "oversize" -> b.oversize
                )
              )
              .getOrElse(ujson.Null)
          )
        }
      )
    }
}

final class ExactIdentifierIndexJob extends Configured with Tool {
  override def run(args: Array[String]): Int =
    StageTool.report(ExactIdentifierIndexJob.Name, ExactIdentifierIndexJob.run(getConf))
}

/** J03 mapper: one record -> `K|<scheme>|<value>` postings, or a reject. */
final class ExactIdentifierIndexMapper extends RoutedLineMapper {
  import ExactIdentifierIndexJob.*

  protected def jobName: String = Name
  protected def producer: String = Producer
  protected def ctr: Ctr = ExactIdentifierIndexJob.ctr
  protected def mapSideCounters: Vector[String] = mapSide
  protected def init(conf: Configuration) = {
    val s = settings(conf)
    (s.stage, s.snapshots, s.inputs, 0)
  }

  private def post(
      ctx: Ctx,
      scheme: String,
      raw: Option[String],
      kind: String,
      entityId: String,
      source: String,
      recordId: String,
      workId: Option[String]
  ): Unit =
    raw.foreach { r =>
      Identifiers.normalize(scheme, r) match {
        case Left(_) => ctr.inc(ctx, s"INVALID_IDENTIFIER_${Ctr.token(scheme)}")
        case Right(v) =>
          ctr.inc(ctx, "POSTINGS_EMITTED")
          ctr.inc(ctx, s"POSTINGS_${Ctr.token(scheme)}")
          emit(
            ctx,
            s"K|${Identifiers.key(scheme, v)}",
            upickle.default.write(
              IdentifierPosting(scheme, v, kind, entityId, source, recordId, workId)
            )
          )
      }
    }

  protected def mapLine(kind: String, offset: Long, line: String, ctx: Ctx): Unit = kind match {
    case "works" =>
      ChainRecords.work(line, snapshots) match {
        case Left((code, reasons)) =>
          reject(ctx, kind, code, reasons, None, None, None, offset, line)
        case Right(w) =>
          ctr.inc(ctx, "MAP_ACCEPTED")
          val src = w.source.wire
          post(
            ctx,
            Identifiers.Doi_,
            w.doi,
            IdentifierPosting.Work,
            w.workId,
            src,
            w.sourceRecordId,
            Some(w.workId)
          )
          post(
            ctx,
            Identifiers.Arxiv,
            w.arxivId,
            IdentifierPosting.Work,
            w.workId,
            src,
            w.sourceRecordId,
            Some(w.workId)
          )
          w.workIdNamespace match {
            case WorkIdNamespace.DblpKey =>
              post(
                ctx,
                Identifiers.DblpKey,
                Some(w.workIdSource),
                IdentifierPosting.Work,
                w.workId,
                src,
                w.sourceRecordId,
                Some(w.workId)
              )
            case WorkIdNamespace.OpenAlexWork =>
              post(
                ctx,
                Identifiers.OpenAlexWork,
                Some(w.workIdSource),
                IdentifierPosting.Work,
                w.workId,
                src,
                w.sourceRecordId,
                Some(w.workId)
              )
            case _ => ()
          }
          w.authors.foreach { m =>
            post(
              ctx,
              Identifiers.OrcidScheme,
              m.orcid,
              IdentifierPosting.Mention,
              m.mentionId,
              src,
              m.sourceRecordId,
              Some(w.workId)
            )
            if (w.source == SourceType.OpenAlex)
              post(
                ctx,
                Identifiers.OpenAlexAuthor,
                m.sourcePersonKey,
                IdentifierPosting.Mention,
                m.mentionId,
                src,
                m.sourceRecordId,
                Some(w.workId)
              )
          }
      }
    case "orcid-profiles" =>
      ChainRecords
        .decode[OrcidProfile](line, "$.orcid")
        .filterOrElse(
          p => snapshots.all.contains(p.provenance.snapshot),
          (StageRejectReason.SnapshotMismatch, Vector("snapshot is not a run snapshot"))
        ) match {
        case Left((code, reasons)) =>
          reject(ctx, kind, code, reasons, Some(SourceType.Orcid), None, None, offset, line)
        case Right(p) =>
          ctr.inc(ctx, "MAP_ACCEPTED")
          post(
            ctx,
            Identifiers.OrcidScheme,
            Some(p.orcid),
            IdentifierPosting.Profile,
            p.researcherId,
            SourceType.Orcid.wire,
            p.orcid,
            None
          )
      }
    case _ =>
      ChainRecords
        .read[DoiRequest](line)
        .filterOrElse(
          r => snapshots.all.contains(r.provenance.snapshot),
          (StageRejectReason.SnapshotMismatch, Vector("snapshot is not a run snapshot"))
        ) match {
        case Left((code, reasons)) =>
          reject(ctx, kind, code, reasons, Some(SourceType.Dblp), None, None, offset, line)
        case Right(r) =>
          ctr.inc(ctx, "MAP_ACCEPTED")
          post(
            ctx,
            Identifiers.Doi_,
            Some(r.doi),
            IdentifierPosting.Request,
            r.dblpWorkId,
            "DOI_REQUEST",
            r.dblpKey,
            Some(r.dblpWorkId)
          )
      }
  }
}

/**
 * J03 reducer: one identifier. Postings are sorted and deduplicated; a work-level identifier that
 * one source gives to several works is a conflict; more postings than the bound is an oversize
 * group (not indexed). DOI groups also feed the requested-DOI match counters.
 */
final class ExactIdentifierIndexReducer extends ChainReducer {
  import ExactIdentifierIndexJob.*

  private var maxPostings = 0
  private var largest: Option[BlockStat] = None

  protected def ctr: Ctr = ExactIdentifierIndexJob.ctr
  protected def reduceSideCounters: Vector[String] = reduceSide
  protected def init(conf: Configuration): StageSettings = {
    val s = settings(conf)
    maxPostings = s.maxPostings
    s.stage
  }
  override protected def statsLine: Option[String] = largest.map(b => upickle.default.write(b))

  protected def reduceKey(key: String, values: Vector[String], ctx: Ctx): Unit = {
    val all = values.map(upickle.default.read[IdentifierPosting](_))
    val postings = all.distinct.sortBy(p => (p.kind, p.source, p.entityId))
    inc(ctx, "IDENTIFIERS")
    if (all.size > postings.size) inc(ctx, "DUPLICATE_POSTINGS", (all.size - postings.size).toLong)
    val scheme = postings.head.scheme
    val value = postings.head.value
    val ident = Identifiers.key(scheme, value)
    val oversize = postings.size > maxPostings
    val stat = BlockStat(ident, postings.size.toLong, oversize)
    largest = Some(largest.fold(stat)(BlockStat.max(_, stat)))
    val prov = ChainRecords.derived(
      stage,
      Producer,
      ident,
      Identifiers.Version,
      postings.map(_.entityId).distinct.take(maxPostings)
    )
    if (scheme == Identifiers.Doi_) requestRates(postings, ctx)
    if (
      scheme == Identifiers.OrcidScheme && postings.exists(
        _.kind == IdentifierPosting.Profile
      ) && postings.exists(_.kind == IdentifierPosting.Mention)
    )
      inc(ctx, "PROFILES_WITH_MENTIONS")
    if (oversize) {
      inc(ctx, "OVERSIZE_IDENTIFIER_GROUP")
      write(
        OversizeDir,
        upickle.default.write(
          OversizeIdentifier(
            OversizeIdentifier.SchemaVersion,
            scheme,
            value,
            postings.size.toLong,
            maxPostings,
            postings.map(_.entityId).take(maxPostings),
            prov
          )
        )
      )
    } else {
      val conflicts =
        if (!Identifiers.WorkSchemes.contains(scheme)) Vector.empty
        else
          postings
            .filter(_.kind == IdentifierPosting.Work)
            .groupBy(_.source)
            .toVector
            .sortBy(_._1)
            .collect {
              case (src, ps) if ps.map(_.entityId).distinct.size > 1 =>
                (src, ps.map(_.entityId).distinct.sorted)
            }
      conflicts.foreach { case (src, ids) =>
        write(
          ConflictsDir,
          upickle.default.write(
            IdentifierConflict(IdentifierConflict.SchemaVersion, scheme, value, src, ids, prov)
          )
        )
      }
      if (conflicts.nonEmpty) inc(ctx, "CONFLICT_IDENTIFIERS")
      val sources =
        postings.filter(_.kind != IdentifierPosting.Request).map(_.source).distinct.sorted
      if (sources.size > 1) inc(ctx, "CROSS_SOURCE_IDENTIFIERS")
      inc(ctx, "INDEX_ENTRIES")
      inc(ctx, s"INDEX_ENTRIES_${Ctr.token(scheme)}")
      write(
        s"$IndexDir/scheme=$scheme",
        upickle.default.write(
          IdentifierIndexEntry(
            IdentifierIndexEntry.SchemaVersion,
            scheme,
            value,
            postings,
            sources,
            conflicts.nonEmpty,
            prov
          )
        )
      )
    }
  }

  private def requestRates(ps: Vector[IdentifierPosting], ctx: Ctx): Unit = {
    val requests = ps.filter(_.kind == IdentifierPosting.Request)
    if (requests.nonEmpty) {
      def has(src: SourceType) =
        ps.exists(p => p.kind == IdentifierPosting.Work && p.source == src.wire)
      inc(ctx, "REQUESTED_DOIS")
      if (requests.map(_.entityId).distinct.size > 1) inc(ctx, "REQUESTED_BY_SEVERAL_DBLP_KEYS")
      if (has(SourceType.OpenAlex)) inc(ctx, "REQUESTED_WITH_OPENALEX")
      else inc(ctx, "REQUESTED_MISSING_OPENALEX")
      if (has(SourceType.Crossref)) inc(ctx, "REQUESTED_WITH_CROSSREF")
      else inc(ctx, "REQUESTED_MISSING_CROSSREF")
      if (has(SourceType.Dblp)) inc(ctx, "REQUESTED_WITH_DBLP_WORK")
      if (!has(SourceType.OpenAlex) && !has(SourceType.Crossref)) inc(ctx, "REQUESTED_MISSING_BOTH")
    }
  }
}

// ============================================================================================ J04

/**
 * J04 ExactIdentifierJoinJob: the J03 index and every WorkRecord -> exact matches (works and
 * mentions that share an identifier), exact conflicts, and the unmatched works and mention contexts
 * that J05 blocks. A reduce-side join keyed by entity ID. Contract:
 * `modules/hadoop/docs/J03-J04-exact-identifiers.md`.
 */
object ExactIdentifierJoinJob {
  val Name = "j04-exact-identifier-join"
  val Producer = "hadoop.j04-exact-identifier-join"
  val ctr = new Ctr("scholarchain.j04")

  val MatchesDir = "exact-matches"
  val ConflictsDir = "exact-conflicts"
  val UnmatchedWorksDir = "unmatched/works"
  val UnmatchedMentionsDir = "unmatched/mentions"
  val Sources: Vector[String] = Vector("DBLP", "OPENALEX", "CROSSREF")

  val mapSide: Vector[String] =
    Vector(
      "MAP_ACCEPTED",
      "BLANK_LINES",
      "LINK_HALVES",
      "LINKS_SKIPPED_CONFLICT",
      "ENTITY_STUBS"
    ) ++
      ChainSettings.J04Kinds.map(k => s"INPUT_${Ctr.token(k._1)}") ++
      StageRejectReason.all.map(c => s"REJECT_$c")

  val reduceSide: Vector[String] =
    Vector("EXACT_MATCHES", "EXACT_CONFLICT", "ENTITIES") ++
      Vector(ExactMatch.WorkWork, ExactMatch.MentionMention, ExactMatch.MentionProfile).map(k =>
        s"EXACT_MATCHES_$k"
      ) ++
      Sources.flatMap(s =>
        Vector(
          s"MATCHED_WORKS_$s",
          s"UNMATCHED_WORKS_$s",
          s"MATCHED_MENTIONS_$s",
          s"UNMATCHED_MENTIONS_$s"
        )
      )

  def main(args: Array[String]): Unit =
    sys.exit(ToolRunner.run(new Configuration(), new ExactIdentifierJoinJob, args))

  def settings(conf: Configuration): J04Settings = ChainSettings.orThrow(ChainSettings.j04(conf))

  def run(conf: Configuration): Either[Vector[String], JobResult] =
    ChainSettings.j04(conf).flatMap { s =>
      JobDriver.run(
        conf,
        s.stage,
        Name,
        () => ChainJob.requireInputs(conf, s.inputs),
        job =>
          ChainJob.configure(
            job,
            classOf[ExactIdentifierJoinJob],
            s.inputs,
            classOf[ExactIdentifierJoinMapper],
            classOf[ExactIdentifierJoinReducer]
          ),
        (job, _, _) => {
          val c = job.getCounters.getGroup(ctr.group)
          def v(n: String): Long = c.findCounter(n).getValue
          def rate(m: String, u: String): ujson.Value = {
            val t = v(m) + v(u)
            if (t == 0) ujson.Null else ujson.Num(math.rint(v(m).toDouble / t * 1e4) / 1e4)
          }
          Vector(
            "inputs" -> ChainJob.inputsJson(conf, s.inputs),
            "outputs" -> ujson.Arr(
              MatchesDir,
              ConflictsDir,
              UnmatchedWorksDir,
              UnmatchedMentionsDir,
              StageKeys.RejectsDir
            ),
            "exactMatchRates" -> ujson.Obj.from(Sources.map { src =>
              src -> (ujson.Obj(
                "works" -> rate(s"MATCHED_WORKS_$src", s"UNMATCHED_WORKS_$src"),
                "mentions" -> rate(s"MATCHED_MENTIONS_$src", s"UNMATCHED_MENTIONS_$src")
              ): ujson.Value)
            })
          )
        }
      )
    }

  /** The match kind of two posting kinds, or None when they are not linked. */
  def kindOf(a: IdentifierPosting, b: IdentifierPosting): Option[String] =
    (a.kind, b.kind) match {
      case (IdentifierPosting.Work, IdentifierPosting.Work) if a.source != b.source =>
        Some(ExactMatch.WorkWork)
      case (IdentifierPosting.Mention, IdentifierPosting.Mention) => Some(ExactMatch.MentionMention)
      case (IdentifierPosting.Mention, IdentifierPosting.Profile) |
          (IdentifierPosting.Profile, IdentifierPosting.Mention) =>
        Some(ExactMatch.MentionProfile)
      case _ => None
    }

  def mentionContexts(w: WorkRecord, prov: Provenance): Vector[MentionContext] =
    w.authors.map { m =>
      MentionContext(
        MentionContext.SchemaVersion,
        m.mentionId,
        w.workId,
        w.source.wire,
        w.sourceRecordId,
        m.position,
        m.rawName,
        m.normalizedName,
        m.orcid,
        m.sourcePersonKey,
        w.normalizedTitle,
        w.year,
        w.venueId,
        w.authors
          .filter(_.position != m.position)
          .map(_.normalizedName)
          .filter(_.nonEmpty)
          .distinct
          .sorted,
        w.authors.size,
        prov.copy(
          sourceDataset = w.source,
          sourceRecordId = w.sourceRecordId,
          derivedFrom = Vector(w.workId, m.mentionId)
        )
      )
    }
}

final class ExactIdentifierJoinJob extends Configured with Tool {
  override def run(args: Array[String]): Int =
    StageTool.report(ExactIdentifierJoinJob.Name, ExactIdentifierJoinJob.run(getConf))
}

/** J04 mapper: index entries -> link halves keyed by each endpoint; works -> entity stubs. */
final class ExactIdentifierJoinMapper extends RoutedLineMapper {
  import ExactIdentifierJoinJob.*

  protected def jobName: String = Name
  protected def producer: String = Producer
  protected def ctr: Ctr = ExactIdentifierJoinJob.ctr
  protected def mapSideCounters: Vector[String] = mapSide
  protected def init(conf: Configuration) = {
    val s = settings(conf)
    (s.stage, s.snapshots, s.inputs, 0)
  }

  protected def mapLine(kind: String, offset: Long, line: String, ctx: Ctx): Unit = kind match {
    case "index" =>
      ChainRecords.read[IdentifierIndexEntry](line) match {
        case Left((code, reasons)) =>
          reject(ctx, kind, code, reasons, None, None, None, offset, line)
        case Right(e) =>
          ctr.inc(ctx, "MAP_ACCEPTED")
          val ps = e.postings.filter(_.kind != IdentifierPosting.Request)
          val ident = Identifiers.key(e.scheme, e.value)
          for {
            i <- ps.indices
            j <- (i + 1) until ps.size
            a = ps(i)
            b = ps(j)
            if a.entityId != b.entityId
            k <- kindOf(a, b)
          } {
            if (e.conflict && k == ExactMatch.WorkWork) ctr.inc(ctx, "LINKS_SKIPPED_CONFLICT")
            else {
              ctr.inc(ctx, "LINK_HALVES", 2)
              emit(
                ctx,
                s"E|${a.entityId}",
                upickle.default.write(
                  LinkHalf(a.entityId, a.kind, a.source, b.entityId, b.kind, b.source, ident)
                )
              )
              emit(
                ctx,
                s"E|${b.entityId}",
                upickle.default.write(
                  LinkHalf(b.entityId, b.kind, b.source, a.entityId, a.kind, a.source, ident)
                )
              )
            }
          }
      }
    case _ =>
      ChainRecords.work(line, snapshots) match {
        case Left((code, reasons)) =>
          reject(ctx, kind, code, reasons, None, None, None, offset, line)
        case Right(w) =>
          ctr.inc(ctx, "MAP_ACCEPTED")
          ctr.inc(ctx, "ENTITY_STUBS", 1L + w.authors.size)
          emit(ctx, s"E|${w.workId}", "W" + Wire.encode(w))
          val prov =
            ChainRecords.derived(stage, Producer, w.workId, Identifiers.Version, Vector(w.workId))
          mentionContexts(w, prov).foreach(m =>
            emit(ctx, s"E|${m.mentionId}", "M" + upickle.default.write(m))
          )
      }
  }
}

/**
 * J04 reducer: one entity with its stub (if any) and link halves. Emits each match once (from the
 * smaller entity ID), work conflicts, and the stub to `unmatched/` when it has no link.
 */
final class ExactIdentifierJoinReducer extends ChainReducer {
  import ExactIdentifierJoinJob.*

  protected def ctr: Ctr = ExactIdentifierJoinJob.ctr
  protected def reduceSideCounters: Vector[String] = reduceSide
  protected def init(conf: Configuration): StageSettings = settings(conf).stage

  protected def reduceKey(key: String, values: Vector[String], ctx: Ctx): Unit = {
    val self = key.drop(2)
    val stubs = values.filter(v => v.startsWith("W") || v.startsWith("M"))
    val links = values.filter(_.startsWith("{")).map(upickle.default.read[LinkHalf](_))
    inc(ctx, "ENTITIES")
    val byOther = links.groupBy(_.other).toVector.sortBy(_._1)
    byOther.foreach { case (other, ls) =>
      if (self.compareTo(other) < 0) {
        val l = ls.head
        val kind = (l.selfKind, l.otherKind) match {
          case (IdentifierPosting.Work, _)                            => ExactMatch.WorkWork
          case (IdentifierPosting.Mention, IdentifierPosting.Mention) => ExactMatch.MentionMention
          case _                                                      => ExactMatch.MentionProfile
        }
        val (a, sa, b, sb) = (self, l.selfSource, other, l.otherSource)
        val ids = ls.map(_.identifier).distinct.sorted
        inc(ctx, "EXACT_MATCHES")
        inc(ctx, s"EXACT_MATCHES_$kind")
        write(
          s"$MatchesDir/kind=${kind.toLowerCase(java.util.Locale.ROOT)}",
          upickle.default.write(
            ExactMatch(
              ExactMatch.SchemaVersion,
              kind,
              a,
              b,
              sa,
              sb,
              ids,
              ChainRecords.derived(stage, Producer, s"$a|$b", Identifiers.Version, Vector(a, b))
            )
          )
        )
      }
    }
    // Work-level conflict: linked to several works of one other source.
    links
      .filter(l => l.selfKind == IdentifierPosting.Work && l.otherKind == IdentifierPosting.Work)
      .groupBy(_.otherSource)
      .toVector
      .sortBy(_._1)
      .foreach { case (src, ls) =>
        val others = ls.map(_.other).distinct.sorted
        if (others.size > 1) {
          inc(ctx, "EXACT_CONFLICT")
          write(
            ConflictsDir,
            upickle.default.write(
              ExactConflict(
                ExactConflict.SchemaVersion,
                self,
                src,
                others,
                ls.map(_.identifier).distinct.sorted,
                ChainRecords.derived(stage, Producer, self, Identifiers.Version, self +: others)
              )
            )
          )
        }
      }
    stubs.headOption.foreach { stub =>
      val isWork = stub.startsWith("W")
      val json = stub.drop(1)
      val source =
        if (isWork) Wire.decode[WorkRecord](json).map(_.source.wire).getOrElse("")
        else upickle.default.read[MentionContext](json).source
      val matched = links.exists(l => if (isWork) l.otherKind == IdentifierPosting.Work else true)
      val what = if (isWork) "WORKS" else "MENTIONS"
      inc(ctx, s"${if (matched) "MATCHED" else "UNMATCHED"}_${what}_$source")
      if (!matched) write(if (isWork) UnmatchedWorksDir else UnmatchedMentionsDir, json)
    }
  }
}
