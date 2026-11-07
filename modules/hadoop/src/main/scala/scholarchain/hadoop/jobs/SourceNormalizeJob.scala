package scholarchain.hadoop.jobs

import org.apache.hadoop.conf.{Configuration, Configured}
import org.apache.hadoop.fs.Path
import org.apache.hadoop.util.{Tool, ToolRunner}
import scholarchain.core.*
import scholarchain.core.resolution.OrcidProfile
import scholarchain.hadoop.common.*
import scholarchain.hadoop.sources.*
import upickle.default.{macroRW, ReadWriter}

/** J02 map-output value for one source record: its bundle and where it came from. Internal. */
final case class SourceCandidate(bundle: SourceBundleWire, inputFile: String, byteOffset: Long)
object SourceCandidate { implicit val rw: ReadWriter[SourceCandidate] = macroRW }

/** Wire form of the record part of a SourceBundle (entities travel under their own keys). */
final case class SourceBundleWire(
    work: Option[WorkRecord],
    extras: Option[SourceWorkExtras],
    abstractText: Option[SourceAbstract],
    profile: Option[OrcidProfile],
    request: Option[DoiRequest],
    gap: Option[FetchGap]
)
object SourceBundleWire { implicit val rw: ReadWriter[SourceBundleWire] = macroRW }

/**
 * J02 SourceNormalizeJob: OpenAlex, Crossref, and ORCID subset files, the DBLP DOI-request rows,
 * and the fetchers' status rows -> normalized core WorkRecord, AuthorMention, Venue, Institution,
 * and Topic records plus hadoop-local side records and versioned rejects. Contract:
 * `modules/hadoop/docs/J02-source-normalize.md`.
 */
object SourceNormalizeJob {
  val Name = "j02-source-normalize"
  val Producer = "hadoop.j02-source-normalize"
  val ctr = new Ctr("scholarchain.j02")

  val WorksDir = "works"
  val MentionsDir = "author-mentions"
  val ExtrasDir = "source-extras"
  val AbstractsDir = "abstracts"
  val ProfilesDir = "orcid-profiles"
  val RequestsDir = "doi-requests"
  val GapsDir = "fetch-gaps"
  val VenuesDir = "venues"
  val InstitutionsDir = "institutions"
  val TopicsDir = "topics"

  val Sources: Vector[String] = Vector("OPENALEX", "CROSSREF", "ORCID", "DOI_REQUEST", "FETCH_GAP")

  val mapSide: Vector[String] =
    ChainSettings.J02Kinds.map(k => s"INPUT_${Ctr.token(k._1)}") ++
      Vector("MAP_ACCEPTED", "HEADER_ROW", "FETCH_OK", "BLANK_LINES") ++
      SourceReject.all.map(c => s"REJECT_$c") ++
      Vector("OPENALEX", "CROSSREF", "ORCID").flatMap(s => SourceIssue.all.map(i => s"${s}_$i"))

  val reduceSide: Vector[String] =
    Sources.flatMap(s => Vector(s"ACCEPTED_$s")) ++
      Vector(
        "ACCEPTED_RECORDS",
        "DUPLICATE_RECORDS",
        "CONFLICT_KEYS",
        "MERGED_REQUESTED_DOIS",
        "MENTIONS_OPENALEX",
        "MENTIONS_CROSSREF",
        "VENUES_EMITTED",
        "INSTITUTIONS_EMITTED",
        "TOPICS_EMITTED",
        "ENTITY_NAME_VARIANTS",
        "ABSTRACTS_EMITTED",
        s"REJECT_${SourceReject.DuplicateKeyConflict}",
        s"REJECT_${SourceReject.SchemaFailure}"
      ) ++
      Vector("OPENALEX_MISS", "CROSSREF_MISS", "ORCID_ERROR_TOO_LARGE").map(s => s"FETCH_GAP_$s")

  def main(args: Array[String]): Unit =
    sys.exit(ToolRunner.run(new Configuration(), new SourceNormalizeJob, args))

  def run(conf: Configuration): Either[Vector[String], JobResult] =
    ChainSettings.j02(conf).flatMap { s =>
      JobDriver.run(
        conf,
        s.stage,
        Name,
        () => ChainJob.requireInputs(conf, s.inputs),
        job =>
          ChainJob.configure(
            job,
            classOf[SourceNormalizeJob],
            s.inputs,
            classOf[SourceNormalizeMapper],
            classOf[SourceNormalizeReducer]
          ),
        (job, _, _) => {
          val c = job.getCounters.getGroup(ctr.group)
          def v(n: String): Double = c.findCounter(n).getValue.toDouble
          Vector(
            "inputs" -> ChainJob.inputsJson(conf, s.inputs),
            "snapshots" -> ujson.Obj(
              "run" -> s.snapshots.run,
              "openalex" -> s.snapshots.openAlex,
              "crossref" -> s.snapshots.crossref,
              "orcid" -> s.snapshots.orcid
            ),
            "outputs" -> ujson.Arr(
              WorksDir,
              MentionsDir,
              ExtrasDir,
              AbstractsDir,
              ProfilesDir,
              RequestsDir,
              GapsDir,
              VenuesDir,
              InstitutionsDir,
              TopicsDir,
              StageKeys.RejectsDir
            ),
            "joinHazards" -> ujson.Obj(
              "returnedDoiDiffersFromRequested" -> ujson.Obj(
                "openalex" -> v(s"OPENALEX_${SourceIssue.DoiMismatch}"),
                "crossref" -> v(s"CROSSREF_${SourceIssue.DoiMismatch}"),
                "handling" -> "joined on requested_doi (WorkRecord.doi); returned DOI kept in source-extras"
              ),
              "requestedButNotFetched" -> ujson.Obj(
                "openalexMiss" -> v("FETCH_GAP_OPENALEX_MISS"),
                "crossrefMiss" -> v("FETCH_GAP_CROSSREF_MISS"),
                "handling" -> "written to fetch-gaps/; J03 counts requested DOIs without a source record"
              ),
              "orcidDiscarded" -> ujson.Obj(
                "errorTooLarge" -> v("FETCH_GAP_ORCID_ERROR_TOO_LARGE"),
                "handling" -> "written to fetch-gaps/; no profile is produced for that iD"
              )
            )
          )
        }
      )
    }

  def settings(conf: Configuration): J02Settings = ChainSettings.orThrow(ChainSettings.j02(conf))

  def context(s: J02Settings): SourceContext = SourceContext(s.stage.runId, s.snapshots, Producer)

  /**
   * The merged work and its mentions as wire JSON, written only when every record passes its core
   * validator (`Wire.encodeValid`); Left is every error, mention paths prefixed `authors[i]:`.
   */
  def encodeWork(w: WorkRecord): Either[Vector[ValidationError], (String, Vector[String])] = {
    val mentions = w.authors.zipWithIndex.map { case (m, i) =>
      Wire.encodeValid(m).left.map(_.map(e => e.copy(path = s"authors[$i]:${e.path}")))
    }
    val errs = Wire.encodeValid(w).left.toOption.toVector.flatten ++
      mentions.collect { case Left(es) => es }.flatten
    if (errs.nonEmpty) Left(errs)
    else Right((Wire.encode(w), mentions.collect { case Right(j) => j }))
  }

  /** The merged ORCID profile as wire JSON, only when it passes the core validator. */
  def encodeProfile(p: OrcidProfile): Either[Vector[ValidationError], String] =
    Wire.encodeValid(p)
}

final class SourceNormalizeJob extends Configured with Tool {
  override def run(args: Array[String]): Int =
    StageTool.report(SourceNormalizeJob.Name, SourceNormalizeJob.run(getConf))
}

/**
 * J02 mapper: one line -> `R|<source>|<record id>` (SourceCandidate), `V|`, `I|`, `T|` (entity
 * JSON), or `X|<source>|<file>@<offset>` (StageReject).
 */
final class SourceNormalizeMapper extends RoutedLineMapper {
  import SourceNormalizeJob.*

  private var sctx: SourceContext = null

  protected def jobName: String = Name
  protected def producer: String = Producer
  protected def ctr: Ctr = SourceNormalizeJob.ctr
  protected def mapSideCounters: Vector[String] = mapSide
  protected def init(conf: Configuration) = {
    val s = settings(conf)
    sctx = context(s)
    (s.stage, s.snapshots, s.inputs, s.maxLineBytes)
  }

  private def sourceOf(kind: String): (String, Option[SourceType]) = kind match {
    case "openalex"        => ("openalex", Some(SourceType.OpenAlex))
    case "crossref"        => ("crossref", Some(SourceType.Crossref))
    case "orcid"           => ("orcid", Some(SourceType.Orcid))
    case "doi-requests"    => ("doi-requests", Some(SourceType.Dblp))
    case "status-openalex" => ("fetch-status", Some(SourceType.OpenAlex))
    case "status-crossref" => ("fetch-status", Some(SourceType.Crossref))
    case _                 => ("fetch-status", Some(SourceType.Orcid))
  }

  protected def mapLine(kind: String, offset: Long, line: String, ctx: Ctx): Unit = {
    val (partition, source) = sourceOf(kind)
    val outcome = kind match {
      case "openalex"        => SourceNormalizers.openAlex(line, sctx)
      case "crossref"        => SourceNormalizers.crossref(line, sctx)
      case "orcid"           => SourceNormalizers.orcid(line, sctx)
      case "doi-requests"    => SourceNormalizers.doiRequest(line, sctx)
      case "status-openalex" => SourceNormalizers.fetchStatus(line, SourceType.OpenAlex, sctx)
      case "status-crossref" => SourceNormalizers.fetchStatus(line, SourceType.Crossref, sctx)
      case _                 => SourceNormalizers.fetchStatus(line, SourceType.Orcid, sctx)
    }
    outcome match {
      case SourceOutcome.Skipped(code) => ctr.inc(ctx, code)
      case SourceOutcome.Rejected(code, key, reasons) =>
        reject(ctx, partition, code, reasons, source, key, None, offset, line)
      case SourceOutcome.Accepted(b) =>
        ctr.inc(ctx, "MAP_ACCEPTED")
        val prefix = source
          .filter(s =>
            Set[SourceType](SourceType.OpenAlex, SourceType.Crossref, SourceType.Orcid)
              .contains(s) && b.gap.isEmpty
          )
          .map(_.wire)
        prefix.foreach(p => b.issues.foreach(i => ctr.inc(ctx, s"${p}_$i")))
        val wire = SourceBundleWire(b.work, b.extras, b.abstractText, b.profile, b.request, b.gap)
        emit(
          ctx,
          s"R|${b.recordKey}",
          upickle.default.write(SourceCandidate(wire, inputFile, offset))
        )
        b.venues.foreach(v => emit(ctx, s"V|${v.venueId}", Wire.encode(v)))
        b.institutions.foreach(i => emit(ctx, s"I|${i.institutionId}", Wire.encode(i)))
        b.topics.foreach(t => emit(ctx, s"T|${t.topicId}", Wire.encode(t)))
    }
  }
}

/**
 * J02 reducer. `R|` keys: candidates with one content signature are one record (extra copies count
 * as duplicates; the requested DOIs of all copies are merged); several signatures are a conflict
 * and every copy is rejected. `V|`, `I|`, `T|`: the most frequent JSON wins (ties: the smallest).
 */
final class SourceNormalizeReducer extends ChainReducer {
  import SourceNormalizeJob.*

  protected def ctr: Ctr = SourceNormalizeJob.ctr
  protected def reduceSideCounters: Vector[String] = reduceSide
  protected def init(conf: Configuration): StageSettings = settings(conf).stage
  override protected def rejectPartitionColumn: String = "source"

  private def lower(s: SourceType): String = s.wire.toLowerCase(java.util.Locale.ROOT)

  /** The candidate with request-specific fields blanked: equal signatures are one record. */
  private def signature(b: SourceBundleWire): String = {
    val w = b.work.map(w =>
      w.copy(doi = None, provenance = w.provenance.copy(derivedFrom = Vector.empty))
    )
    val e = b.extras.map(e =>
      e.copy(
        requestedDois = Vector.empty,
        doiMatch = false,
        retrievedAtUtc = Vector.empty,
        provenance = e.provenance.copy(derivedFrom = Vector.empty)
      )
    )
    val p = b.profile.map(_.copy(retrievedAtUtc = None))
    upickle.default.write(SourceBundleWire(w, e, b.abstractText, p, b.request, b.gap))
  }

  protected def reduceKey(key: String, values: Vector[String], ctx: Ctx): Unit =
    key.take(2) match {
      case "R|" => reduceRecord(key, values.map(upickle.default.read[SourceCandidate](_)), ctx)
      case tag =>
        val counts =
          values.groupBy(identity).view.mapValues(_.size).toVector.sortBy { case (j, n) => (-n, j) }
        if (counts.size > 1) inc(ctx, "ENTITY_NAME_VARIANTS", counts.size - 1L)
        val chosen = counts.head._1
        tag match {
          case "V|" => inc(ctx, "VENUES_EMITTED"); write(VenuesDir, chosen)
          case "I|" => inc(ctx, "INSTITUTIONS_EMITTED"); write(InstitutionsDir, chosen)
          case _    => inc(ctx, "TOPICS_EMITTED"); write(TopicsDir, chosen)
        }
    }

  private def reduceRecord(key: String, cs: Vector[SourceCandidate], ctx: Ctx): Unit = {
    val bySig = cs.groupBy(c => signature(c.bundle)).toVector.sortBy(_._1)
    if (bySig.size > 1) {
      inc(ctx, "CONFLICT_KEYS")
      val sourceName = key.split('|')(1)
      cs.sortBy(c => (c.inputFile, c.byteOffset)).foreach { c =>
        inc(ctx, s"REJECT_${SourceReject.DuplicateKeyConflict}")
        val src = SourceType.fromWire(sourceName).orElse(Some(SourceType.ScholarChain))
        writeReject(
          ctx,
          sourceName,
          StageRejects.build(
            Name,
            Producer,
            stage,
            SourceReject.DuplicateKeyConflict,
            Vector(s"${bySig.size} different records share key ${key.drop(2)}"),
            c.bundle.work.map(_.workId),
            src,
            Some(key.split('|').drop(2).mkString("|")),
            c.inputFile,
            c.byteOffset,
            upickle.default.write(c.bundle).take(stage.excerptChars)
          )
        )
      }
    } else {
      val copies = cs.sortBy(c => (c.inputFile, c.byteOffset))
      if (copies.size > 1) inc(ctx, "DUPLICATE_RECORDS", copies.size - 1L)
      val first = copies.head
      val b = first.bundle
      b.work.foreach { w0 =>
        val requested =
          copies.flatMap(_.bundle.extras.toVector.flatMap(_.requestedDois)).distinct.sorted
        val e0 = b.extras.get
        val doi = e0.returnedDoi.filter(requested.contains).orElse(requested.headOption)
        val derived = requested.map(d => s"doi:$d")
        val w = w0.copy(doi = doi, provenance = w0.provenance.copy(derivedFrom = derived))
        val e = e0.copy(
          requestedDois = requested,
          doiMatch = e0.returnedDoi.exists(requested.contains),
          retrievedAtUtc =
            copies.flatMap(_.bundle.extras.toVector.flatMap(_.retrievedAtUtc)).distinct.sorted,
          provenance = e0.provenance.copy(derivedFrom = derived)
        )
        encodeWork(w) match {
          case Left(errs) => schemaReject(key, first, Some(w.workId), errs, ctx)
          case Right((wj, ms)) =>
            inc(ctx, "ACCEPTED_RECORDS")
            if (requested.size > 1) inc(ctx, "MERGED_REQUESTED_DOIS", requested.size - 1L)
            val src = lower(w.source)
            inc(ctx, s"ACCEPTED_${w.source.wire}")
            write(s"$WorksDir/source=$src", wj)
            ms.foreach(m => write(s"$MentionsDir/source=$src", m))
            inc(ctx, s"MENTIONS_${w.source.wire}", w.authors.size.toLong)
            write(s"$ExtrasDir/source=$src", upickle.default.write(e))
            b.abstractText.foreach { a =>
              inc(ctx, "ABSTRACTS_EMITTED")
              write(s"$AbstractsDir/source=$src", upickle.default.write(a))
            }
        }
      }
      b.profile.foreach { p0 =>
        val retrieved =
          copies.flatMap(_.bundle.profile.flatMap(_.retrievedAtUtc)).distinct.sorted.headOption
        encodeProfile(p0.copy(retrievedAtUtc = retrieved)) match {
          case Left(errs) => schemaReject(key, first, None, errs, ctx)
          case Right(json) =>
            inc(ctx, "ACCEPTED_RECORDS")
            inc(ctx, "ACCEPTED_ORCID")
            write(ProfilesDir, json)
        }
      }
      b.request.foreach { r =>
        inc(ctx, "ACCEPTED_RECORDS")
        inc(ctx, "ACCEPTED_DOI_REQUEST")
        write(RequestsDir, upickle.default.write(r))
      }
      b.gap.foreach { g =>
        inc(ctx, "ACCEPTED_RECORDS")
        inc(ctx, "ACCEPTED_FETCH_GAP")
        inc(ctx, s"FETCH_GAP_${g.source}_${Ctr.token(g.state)}")
        write(
          s"$GapsDir/source=${g.source.toLowerCase(java.util.Locale.ROOT)}",
          upickle.default.write(g)
        )
      }
    }
  }

  /** A record that fails its core validator after the merge is rejected, never written. */
  private def schemaReject(
      key: String,
      c: SourceCandidate,
      workId: Option[String],
      errs: Vector[ValidationError],
      ctx: Ctx
  ): Unit = {
    val sourceName = key.split('|')(1)
    inc(ctx, s"REJECT_${SourceReject.SchemaFailure}")
    writeReject(
      ctx,
      sourceName,
      StageRejects.build(
        Name,
        Producer,
        stage,
        SourceReject.SchemaFailure,
        StageRejects.describe(errs),
        workId,
        SourceType.fromWire(sourceName).orElse(Some(SourceType.ScholarChain)),
        Some(key.split('|').drop(2).mkString("|")),
        c.inputFile,
        c.byteOffset,
        upickle.default.write(c.bundle).take(stage.excerptChars)
      )
    )
  }
}

/** Path helpers for wiring J02 outputs into later jobs. */
object SourceOutputs {
  def works(root: Path): Vector[Path] =
    Vector("openalex", "crossref").map(s =>
      new Path(root, s"${SourceNormalizeJob.WorksDir}/source=$s")
    )
}
