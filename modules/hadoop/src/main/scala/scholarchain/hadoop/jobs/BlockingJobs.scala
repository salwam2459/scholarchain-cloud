package scholarchain.hadoop.jobs

import org.apache.hadoop.conf.{Configuration, Configured}
import org.apache.hadoop.fs.Path
import org.apache.hadoop.io.Text
import org.apache.hadoop.util.{Tool, ToolRunner}
import scholarchain.core.*
import scholarchain.core.resolution.{MatchCandidate, MatchCandidateKind}
import scholarchain.hadoop.common.*
import scholarchain.hadoop.matching.*

// ============================================================================================ J05

/**
 * J05 BlockingKeyJob: unmatched works and mention contexts (J04) -> bounded candidate blocks.
 * Contract: `modules/hadoop/docs/J05-J06-blocking-candidates.md`.
 */
object BlockingKeyJob {
  val Name = "j05-blocking-key"
  val Producer = "hadoop.j05-blocking-key"
  val ctr = new Ctr("scholarchain.j05")

  val BlocksDir = "blocks"
  val OversizeDir = "oversize-blocks"

  val mapSide: Vector[String] =
    Vector(
      "MAP_ACCEPTED",
      "BLANK_LINES",
      "BLOCK_KEYS_EMITTED",
      "LEVEL0_KEYS",
      "LEVEL1_KEYS",
      "MEMBERS_WITHOUT_KEY"
    ) ++
      ChainSettings.J05Kinds.map(k => s"INPUT_${Ctr.token(k._1)}") ++
      StageRejectReason.all.map(c => s"REJECT_$c")

  val reduceSide: Vector[String] =
    Vector(
      "BLOCK_KEYS",
      "BLOCKS_EMITTED",
      "SINGLETON_BLOCKS",
      "OVERSIZE_BLOCK",
      "OVERSIZE_BLOCK_MEMBERS",
      "BLOCK_MEMBERS_EMITTED",
      "DUPLICATE_MEMBERS"
    ) ++
      Vector(Blocking.MentionFamily, Blocking.WorkFamily).flatMap(f =>
        Vector(s"BLOCKS_${Ctr.token(f)}", s"OVERSIZE_BLOCK_${Ctr.token(f)}")
      )

  def main(args: Array[String]): Unit =
    sys.exit(ToolRunner.run(new Configuration(), new BlockingKeyJob, args))

  def settings(conf: Configuration): J05Settings = ChainSettings.orThrow(ChainSettings.j05(conf))

  def run(conf: Configuration): Either[Vector[String], JobResult] =
    ChainSettings.j05(conf).flatMap { s =>
      JobDriver.run(
        conf,
        s.stage,
        Name,
        () => ChainJob.requireInputs(conf, s.inputs),
        job =>
          ChainJob.configure(
            job,
            classOf[BlockingKeyJob],
            s.inputs,
            classOf[BlockingKeyMapper],
            classOf[BlockingKeyReducer]
          ),
        (_, fs, root) => {
          val stats = OutputFiles
            .readDir(fs, new Path(root, StageKeys.StatsDir), conf)
            .map(upickle.default.read[BlockStatsLine](_))
          val largest = stats.flatMap(_.largest).reduceOption(BlockStat.max)
          Vector(
            "inputs" -> ChainJob.inputsJson(conf, s.inputs),
            "maxBlockSize" -> ujson.Num(s.maxBlockSize),
            "maxCoauthorKeys" -> ujson.Num(s.maxCoauthorKeys),
            "outputs" -> ujson.Arr(BlocksDir, OversizeDir, StageKeys.RejectsDir),
            "largestBlockingGroup" -> largest
              .map(b =>
                ujson.Obj(
                  "blockKey" -> b.blockKey,
                  "size" -> b.size.toDouble,
                  "oversize" -> b.oversize
                )
              )
              .getOrElse(ujson.Null),
            "oversizePolicy" -> "a key above max-size is counted, recorded in oversize-blocks/, and not expanded; members are compared through their narrower level-1 keys"
          )
        }
      )
    }

  def member(w: WorkRecord): BlockMember =
    BlockMember(
      w.workId,
      Blocking.WorkFamily,
      w.source.wire,
      w.workId,
      w.normalizedTitle,
      w.normalizedTitle,
      w.year,
      w.venueId,
      w.authors.sortBy(_.position).map(_.normalizedName),
      None,
      w.doi,
      w.authors.size
    )

  def member(m: MentionContext): BlockMember =
    BlockMember(
      m.mentionId,
      Blocking.MentionFamily,
      m.source,
      m.workId,
      m.normalizedName,
      m.normalizedTitle,
      m.year,
      m.venueId,
      m.coauthorNames,
      m.orcid,
      None,
      m.teamSize
    )
}

final class BlockingKeyJob extends Configured with Tool {
  override def run(args: Array[String]): Int =
    StageTool.report(BlockingKeyJob.Name, BlockingKeyJob.run(getConf))
}

/** J05 mapper: one unmatched record -> `B|<level>|<block key>` -> BlockMember JSON. */
final class BlockingKeyMapper extends RoutedLineMapper {
  import BlockingKeyJob.*

  private var maxCoauthorKeys = 0

  protected def jobName: String = Name
  protected def producer: String = Producer
  protected def ctr: Ctr = BlockingKeyJob.ctr
  protected def mapSideCounters: Vector[String] = mapSide
  protected def init(conf: Configuration) = {
    val s = settings(conf)
    maxCoauthorKeys = s.maxCoauthorKeys
    (s.stage, s.snapshots, s.inputs, 0)
  }

  protected def mapLine(kind: String, offset: Long, line: String, ctx: Ctx): Unit = {
    val parsed: Either[(String, Vector[String]), (BlockMember, Vector[Blocking.Key])] = kind match {
      case "works" =>
        ChainRecords.work(line, snapshots).map(w => (member(w), Blocking.workKeys(member(w))))
      case _ =>
        ChainRecords.read[MentionContext](line).map { m =>
          val b = member(m)
          (b, Blocking.mentionKeys(b, maxCoauthorKeys, stage.oversizeThreshold))
        }
    }
    parsed match {
      case Left((code, reasons)) => reject(ctx, kind, code, reasons, None, None, None, offset, line)
      case Right((b, keys)) =>
        ctr.inc(ctx, "MAP_ACCEPTED")
        if (keys.isEmpty) ctr.inc(ctx, "MEMBERS_WITHOUT_KEY")
        val json = upickle.default.write(b)
        keys.foreach { k =>
          ctr.inc(ctx, "BLOCK_KEYS_EMITTED")
          ctr.inc(ctx, if (k.level == 0) "LEVEL0_KEYS" else "LEVEL1_KEYS")
          emit(ctx, s"B|${k.level}|${k.key}", json)
        }
    }
  }
}

/**
 * J05 reducer: streams one block key's members, keeping at most `max-size` distinct members. A key
 * with more members is an oversize block: counted, recorded with its full size, and not emitted.
 * Memory per key is bounded by the maximum block size.
 */
final class BlockingKeyReducer extends ChainReducer {
  import BlockingKeyJob.*

  private var maxSize = 0
  private var blocks = 0L
  private var oversize = 0L
  private var largest: Option[BlockStat] = None

  protected def ctr: Ctr = BlockingKeyJob.ctr
  protected def reduceSideCounters: Vector[String] = reduceSide
  protected def init(conf: Configuration): StageSettings = {
    val s = settings(conf)
    maxSize = s.maxBlockSize
    s.stage
  }
  override protected def statsLine: Option[String] =
    Some(
      upickle.default.write(
        BlockStatsLine(BlockStatsLine.SchemaVersion, stage.runId, blocks, oversize, largest)
      )
    )

  protected def reduceKey(key: String, values: Vector[String], ctx: Ctx): Unit = ()

  override def reduce(key: Text, values: java.lang.Iterable[Text], ctx: Ctx): Unit = {
    val k = key.toString
    if (k.startsWith("X|")) super.reduce(key, values, ctx)
    else {
      val level = k.split('|')(1).toInt
      val blockKey = k.drop(4)
      val kept = scala.collection.mutable.TreeMap.empty[String, String]
      var seen = 0L
      var duplicates = 0L
      val it = values.iterator()
      while (it.hasNext) {
        val v = it.next().toString
        seen += 1
        if (kept.size <= maxSize) {
          val id = upickle.default.read[BlockMember](v).entityId
          if (kept.contains(id)) duplicates += 1 else kept.put(id, v)
        }
      }
      if (duplicates > 0) inc(ctx, "DUPLICATE_MEMBERS", duplicates)
      inc(ctx, "BLOCK_KEYS")
      val size = if (kept.size <= maxSize) kept.size.toLong else seen - duplicates
      val isOversize = kept.size > maxSize
      val family = if (blockKey.startsWith("M")) Blocking.MentionFamily else Blocking.WorkFamily
      val stat = BlockStat(blockKey, size, isOversize)
      largest = Some(largest.fold(stat)(BlockStat.max(_, stat)))
      val prov = ChainRecords.derived(stage, Producer, blockKey, Blocking.Version, Vector.empty)
      if (isOversize) {
        oversize += 1
        inc(ctx, "OVERSIZE_BLOCK")
        inc(ctx, s"OVERSIZE_BLOCK_${Ctr.token(family)}")
        inc(ctx, "OVERSIZE_BLOCK_MEMBERS", size)
        write(
          OversizeDir,
          upickle.default.write(
            OversizeBlock(OversizeBlock.SchemaVersion, blockKey, family, level, size, maxSize, prov)
          )
        )
      } else if (kept.size < 2) inc(ctx, "SINGLETON_BLOCKS")
      else {
        blocks += 1
        inc(ctx, "BLOCKS_EMITTED")
        inc(ctx, s"BLOCKS_${Ctr.token(family)}")
        inc(ctx, "BLOCK_MEMBERS_EMITTED", kept.size.toLong)
        val members = kept.valuesIterator.map(upickle.default.read[BlockMember](_)).toVector
        val rec = BlockRecord(
          BlockRecord.SchemaVersion,
          blockKey,
          family,
          level,
          members.size,
          members,
          prov.copy(derivedFrom = members.map(_.entityId))
        )
        write(s"$BlocksDir/family=$family", upickle.default.write(rec))
      }
    }
  }
}

// ============================================================================================ J06

/**
 * J06 CandidateJoinJob: J05 blocks -> one MatchCandidate (features only) per distinct member pair.
 * Contract: `modules/hadoop/docs/J05-J06-blocking-candidates.md`.
 */
object CandidateJoinJob {
  val Name = "j06-candidate-join"
  val Producer = "hadoop.j06-candidate-join"
  val ctr = new Ctr("scholarchain.j06")

  val CandidatesDir = "candidates"

  val mapSide: Vector[String] =
    Vector("MAP_ACCEPTED", "BLANK_LINES", "PAIRS_FROM_BLOCKS", "SAME_WORK_PAIRS_SKIPPED") ++
      ChainSettings.J06Kinds.map(k => s"INPUT_${Ctr.token(k._1)}") ++
      (StageRejectReason.all :+ "OVERSIZE_BLOCK").map(c => s"REJECT_$c")

  val reduceSide: Vector[String] =
    Vector(
      "CANDIDATES",
      "DUPLICATE_PAIRS",
      "CROSS_SOURCE_CANDIDATES",
      "CANDIDATES_MENTION",
      "CANDIDATES_WORK",
      s"REJECT_${StageRejectReason.SchemaFailure}"
    )

  def main(args: Array[String]): Unit =
    sys.exit(ToolRunner.run(new Configuration(), new CandidateJoinJob, args))

  def settings(conf: Configuration): J06Settings = ChainSettings.orThrow(ChainSettings.j06(conf))

  def run(conf: Configuration): Either[Vector[String], JobResult] =
    ChainSettings.j06(conf).flatMap { s =>
      JobDriver.run(
        conf,
        s.stage,
        Name,
        () => ChainJob.requireInputs(conf, s.inputs),
        job =>
          ChainJob.configure(
            job,
            classOf[CandidateJoinJob],
            s.inputs,
            classOf[CandidateJoinMapper],
            classOf[CandidateJoinReducer]
          ),
        (_, _, _) =>
          Vector(
            "inputs" -> ChainJob.inputsJson(conf, s.inputs),
            "featureVersion" -> ujson.Str(Features.Version),
            "outputs" -> ujson.Arr(CandidatesDir, StageKeys.RejectsDir),
            "decisions" -> ujson.Str(
              "none: candidates carry features only; thresholds and outcomes belong to entity resolution"
            )
          )
      )
    }

  /**
   * The candidate for one pair, from the evidence of every block that produced it. Left: a member
   * field that is not a core vocabulary token. The reducer writes the result only through
   * `Wire.encodeValid`, so a candidate the core validator refuses is rejected, never written.
   */
  def candidate(
      stage: StageSettings,
      evidence: Vector[PairEvidence]
  ): Either[Vector[String], MatchCandidate] = {
    val e = evidence.minBy(_.blockKey)
    val keys = evidence.map(_.blockKey).distinct.sorted
    val (a, b) = (e.a, e.b)
    val feats =
      if (a.family == Blocking.MentionFamily) Features.mention(a, b, keys.size)
      else Features.work(a, b, keys.size)
    val ck = MatchCandidate.keyOf(a.entityId, b.entityId)
    def field[T](name: String, value: Option[T], raw: String): Either[Vector[String], T] =
      value.toRight(Vector(s"$$.$name: unknown token '$raw'"))
    for {
      kind <- field("kind", MatchCandidateKind.fromWire(a.family), a.family)
      sourceA <- field("sourceA", SourceType.fromWire(a.source), a.source)
      sourceB <- field("sourceB", SourceType.fromWire(b.source), b.source)
    } yield MatchCandidate(
      SchemaVersions.MatchCandidate.current,
      ck,
      kind,
      a.entityId,
      b.entityId,
      sourceA,
      sourceB,
      a.workId,
      b.workId,
      keys,
      feats,
      Features.Version,
      ChainRecords.derived(stage, Producer, ck, Features.Version, Vector(a.entityId, b.entityId))
    )
  }

  /** The candidate's wire JSON, or the reasons it is rejected (SCHEMA_FAILURE). */
  def encode(
      stage: StageSettings,
      evidence: Vector[PairEvidence]
  ): Either[Vector[String], (MatchCandidate, String)] =
    candidate(stage, evidence).flatMap(c =>
      Wire.encodeValid(c).left.map(StageRejects.describe).map(j => (c, j))
    )
}

final class CandidateJoinJob extends Configured with Tool {
  override def run(args: Array[String]): Int =
    StageTool.report(CandidateJoinJob.Name, CandidateJoinJob.run(getConf))
}

/** J06 mapper: one block -> `P|<a>|<b>` for each member pair (a sorts before b). */
final class CandidateJoinMapper extends RoutedLineMapper {
  import CandidateJoinJob.*

  private var maxBlock = 0

  protected def jobName: String = Name
  protected def producer: String = Producer
  protected def ctr: Ctr = CandidateJoinJob.ctr
  protected def mapSideCounters: Vector[String] = mapSide
  protected def init(conf: Configuration) = {
    val s = settings(conf)
    maxBlock = s.maxBlockSize
    (s.stage, s.snapshots, s.inputs, 0)
  }

  protected def mapLine(kind: String, offset: Long, line: String, ctx: Ctx): Unit =
    ChainRecords.read[BlockRecord](line) match {
      case Left((code, reasons)) => reject(ctx, kind, code, reasons, None, None, None, offset, line)
      case Right(b) if b.members.size > maxBlock =>
        reject(
          ctx,
          kind,
          "OVERSIZE_BLOCK",
          Vector(s"block has ${b.members.size} members; bound is $maxBlock"),
          None,
          Some(b.blockKey),
          None,
          offset,
          line.take(200)
        )
      case Right(b) =>
        ctr.inc(ctx, "MAP_ACCEPTED")
        val ms = b.members.sortBy(_.entityId)
        var pairs = 0L
        for {
          i <- ms.indices
          j <- (i + 1) until ms.size
        } {
          val (x, y) = (ms(i), ms(j))
          if (x.family == Blocking.MentionFamily && x.workId == y.workId)
            ctr.inc(ctx, "SAME_WORK_PAIRS_SKIPPED")
          else {
            pairs += 1
            emit(
              ctx,
              s"P|${x.entityId}|${y.entityId}",
              upickle.default.write(PairEvidence(b.blockKey, x, y))
            )
          }
        }
        ctr.inc(ctx, "PAIRS_FROM_BLOCKS", pairs)
    }
}

/**
 * J06 reducer: one pair -> one MatchCandidate; extra blocks of the same pair count as duplicates.
 */
final class CandidateJoinReducer extends ChainReducer {
  import CandidateJoinJob.*

  protected def ctr: Ctr = CandidateJoinJob.ctr
  protected def reduceSideCounters: Vector[String] = reduceSide
  protected def init(conf: Configuration): StageSettings = settings(conf).stage

  protected def reduceKey(key: String, values: Vector[String], ctx: Ctx): Unit = {
    val ev = values.map(upickle.default.read[PairEvidence](_))
    if (ev.size > 1) inc(ctx, "DUPLICATE_PAIRS", ev.size - 1L)
    encode(stage, ev) match {
      case Left(reasons) =>
        val first = ev.minBy(_.blockKey)
        inc(ctx, s"REJECT_${StageRejectReason.SchemaFailure}")
        writeReject(
          ctx,
          "blocks",
          StageRejects.build(
            Name,
            Producer,
            stage,
            StageRejectReason.SchemaFailure,
            reasons,
            None,
            None,
            Some(key.drop(2)),
            s"block:${first.blockKey}",
            -1L,
            upickle.default.write(first)
          )
        )
      case Right((c, json)) =>
        inc(ctx, "CANDIDATES")
        inc(ctx, s"CANDIDATES_${Ctr.token(c.kind.wire)}")
        if (c.sourceA != c.sourceB) inc(ctx, "CROSS_SOURCE_CANDIDATES")
        write(s"$CandidatesDir/kind=${c.kind.wire}", json)
    }
  }
}
