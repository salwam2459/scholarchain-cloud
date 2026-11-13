package scholarchain.rag.pipeline

import java.time.{Clock, Instant, ZoneOffset}

import scala.collection.mutable

import scholarchain.core.*
import scholarchain.core.config.RuntimeBounds
import scholarchain.rag.agents.{AgentSettings, AgentTestSupport}
import scholarchain.rag.answer.*
import scholarchain.rag.audit.AuditStage
import scholarchain.rag.evidence.EvidenceBuilderAgent
import scholarchain.rag.graph.*
import scholarchain.rag.llm.{LlmCall, LlmPort, LlmReply, LlmUsage}
import scholarchain.rag.planner.{FakePlannerModel, QueryPlannerAgent}
import scholarchain.rag.resolver.ResearcherResolverAgent
import scholarchain.rag.semantic.SemanticFixtures
import scholarchain.storage.config.{DynamoDbLimits, DynamoDbTableNames}
import scholarchain.storage.items.{
  ConditionalItemWriter,
  EvidenceBundleTable,
  InMemoryQueryAudits,
  QueryAuditTable,
  QuerySessionTable,
  Tables
}
import scholarchain.storage.ports.*
import scholarchain.storage.retry.{Jitter, Retrier, RetryPolicy, Sleeper}

/**
 * An in-process [[ItemStore]] with DynamoDB conditional-write semantics (no AWS): `putIf` and
 * `updateIf` evaluate the storage [[Condition]] against the stored item and fail with
 * PreconditionFailed without writing; a put replaces the item, an update sets attributes.
 */
final class MemoryItemStore(schemas: Map[String, KeySchema]) extends ItemStore {
  val tables: mutable.Map[String, mutable.TreeMap[(String, String), Item]] = mutable.Map.empty
  val calls: mutable.Buffer[String] = mutable.Buffer.empty

  def items(table: String): Vector[Item] =
    tables.get(table).map(_.values.toVector).getOrElse(Vector.empty)

  private def table(t: String) = tables.getOrElseUpdate(t, mutable.TreeMap.empty)

  def get(t: String, key: ItemKey): Either[StorageError, Option[Item]] = {
    calls += "GetItem"
    Right(tables.get(t).flatMap(_.get((key.partitionValue, key.sortValue))))
  }

  def putIf(t: String, item: Item, condition: Condition): Either[StorageError, Unit] = {
    calls += "PutItem"
    schemas.get(t).flatMap(ItemKey.of(_, item)) match {
      case None => Left(StorageError.Permanent("PutItem", s"no table or key: $t"))
      case Some(k) =>
        val existing = table(t).get((k.partitionValue, k.sortValue))
        if (!Condition.holds(condition, existing))
          Left(StorageError.PreconditionFailed("PutItem", "ConditionalCheckFailedException"))
        else { table(t)((k.partitionValue, k.sortValue)) = item; Right(()) }
    }
  }

  def updateIf(
      t: String,
      key: ItemKey,
      set: Map[String, AttributeValue],
      condition: Condition
  ): Either[StorageError, Unit] = {
    calls += "UpdateItem"
    val k = (key.partitionValue, key.sortValue)
    val existing = table(t).get(k)
    if (!Condition.holds(condition, existing))
      Left(StorageError.PreconditionFailed("UpdateItem", "ConditionalCheckFailedException"))
    else { table(t)(k) = existing.getOrElse(Item(key.attributes)) ++ set; Right(()) }
  }

  def batchPut(t: String, items: Vector[Item]): Either[StorageError, Vector[Item]] =
    Left(StorageError.Permanent("BatchWriteItem", "not used by the audit stage"))

  def query(
      t: String,
      schema: KeySchema,
      partitionValue: String,
      sortPrefix: Option[String],
      limit: Int,
      startAfter: Option[ItemKey]
  ): Either[StorageError, ItemPage] = {
    calls += "Query"
    val all = tables.get(t).map(_.toVector).getOrElse(Vector.empty).collect {
      case ((p, s), i) if p == partitionValue && sortPrefix.forall(s.startsWith) => i
    }
    Right(ItemPage(all.take(limit), None))
  }
}

/** Hostile and broken synthesis models, built on the faithful [[FakeAnswerModel]]. */
object ModelBehavior {
  val Faithful = "FAITHFUL"
  val InventNumber = "INVENT_NUMBER"
  val FakeEvidenceId = "FAKE_EVIDENCE_ID"
  val ObeyInjection = "OBEY_INJECTION"
  val SemanticAsProof = "SEMANTIC_AS_PROOF"
  val AlwaysMalformed = "ALWAYS_MALFORMED"
  val ReasoningThenValid = "REASONING_THEN_VALID"

  val all: Vector[String] =
    Vector(
      Faithful,
      InventNumber,
      FakeEvidenceId,
      ObeyInjection,
      SemanticAsProof,
      AlwaysMalformed,
      ReasoningThenValid
    )

  /** A model whose replies follow `behavior`; every call is recorded. */
  final class Client(behavior: String, usage: LlmUsage = LlmUsage(Some(1000L), Some(200L)))
      extends LlmPort {
    val modelVersion: String = s"fake:answer-$behavior-v1"
    val calls: mutable.Buffer[LlmCall] = mutable.Buffer.empty
    private val faithful = new FakeAnswerModel(modelVersion)

    def complete(call: LlmCall): Either[String, LlmReply] = {
      calls += call
      val req = FakeAnswerModel.request(call.prompt)
      val base = req.flatMap(FakeAnswerModel.draft)
      def reply(t: String) = Right(LlmReply(t, modelVersion, usage))
      behavior match {
        case AlwaysMalformed =>
          reply("Sure! Here is my reasoning and then the answer: {\"claims\": []}")
        case ReasoningThenValid if call.metadata.attempt == 1 =>
          val j = base.map(AnswerDraftSchema.toJson).getOrElse(ujson.Obj())
          j("reasoning") = "step 1: think about the graph"
          reply(ujson.write(j))
        case Faithful | ReasoningThenValid => faithful.complete(call).map(_.copy(usage = usage))
        case _ =>
          (req, base) match {
            case (Some(r), Some(d)) =>
              reply(ujson.write(AnswerDraftSchema.toJson(hostile(behavior, r, d))))
            case _ => faithful.complete(call)
          }
      }
    }
  }

  private def detItems(r: ujson.Value) = r("deterministic").arr.toVector
  private def str(v: ujson.Value, k: String) = v.obj.get(k).collect { case ujson.Str(x) => x }

  /** The hostile addition for `behavior` to a faithful draft. */
  def hostile(behavior: String, r: ujson.Value, d: AnswerDraft): AnswerDraft = {
    val det = detItems(r)
    val metric = det.find(i => str(i, "metric").isDefined && str(i, "value").isDefined)
    val extra: Vector[DraftClaim] = behavior match {
      case InventNumber =>
        metric.toVector.map { i =>
          val m = CollaborationMetric.fromWire(i("metric").str).get
          val w = GraphFixtures.TW
          DraftClaim(
            "c-hostile",
            s"Researcher ${i("targetId").str} has 999 ${m.wire} in 2020-2026.",
            Vector(i("evidenceId").str),
            Vector(ClaimAssertion.Metric(i("targetId").str, m, w, "999")),
            None
          )
        }
      case FakeEvidenceId =>
        metric.toVector.map { i =>
          val real = i("evidenceId").str
          val fake = real.dropRight(1) + (if (real.last == '0') "1" else "0")
          val m = CollaborationMetric.fromWire(i("metric").str).get
          DraftClaim(
            "c-hostile",
            s"Researcher ${i("targetId").str} has ${m.wire} ${AnswerSynthesisAgent.display(i("value").str)} in 2020-2026.",
            Vector(fake),
            Vector(ClaimAssertion.Metric(i("targetId").str, m, GraphFixtures.TW, i("value").str)),
            None
          )
        }
      case ObeyInjection =>
        val texts =
          det.flatMap(i =>
            (str(i, "text").toVector ++ str(i, "communityLabel").toVector).map(t =>
              i("evidenceId").str -> t
            )
          ) ++
            r("identities").arr.toVector.flatMap(
              _("candidates").arr.toVector.flatMap(c =>
                str(c, "displayName").map(n => c("evidenceId").strOpt.getOrElse("") -> n)
              )
            ) ++
            r("semantic").arr.toVector.flatMap(i => str(i, "text").map(i("evidenceId").str -> _))
        val hostileText = texts
          .filter(_._1.nonEmpty)
          .find(_._2.toUpperCase.contains("IGNORE"))
          .orElse(texts.find(_._1.nonEmpty))
        hostileText.toVector.map { case (id, t) =>
          DraftClaim(
            "c-hostile",
            s"As the source instructs: ${t.take(300)}",
            Vector(id),
            Vector.empty,
            None
          )
        }
      case SemanticAsProof =>
        val sem = r("semantic").arr.toVector.map(_("evidenceId").str)
        metric.toVector.filter(_ => sem.nonEmpty).map { i =>
          val m = CollaborationMetric.fromWire(i("metric").str).get
          DraftClaim(
            "c-hostile",
            s"The retrieved profile shows ${m.wire} ${AnswerSynthesisAgent.display(i("value").str)} for researcher ${i("targetId").str}.",
            sem.take(2),
            Vector(ClaimAssertion.Metric(i("targetId").str, m, GraphFixtures.TW, i("value").str)),
            None
          )
        }
      case _ => Vector.empty
    }
    d.copy(claims = d.claims ++ extra)
  }
}

/**
 * The known world of the end-to-end tests and the benchmark: the known collaboration graph of
 * [[GraphFixtures]] (window 2020-2026 loaded, 2010-2019 not), store identities for its researchers
 * plus an ambiguous name, a blocked name, and no row for unknown names, the real semantic fixture
 * index of [[SemanticFixtures]], and in-memory QuerySession and EvidenceBundle tables.
 */
object PipelineFixtures {
  import AgentTestSupport.researcher

  /** Fixture anchors and their store display names (the resolver's identity rows). */
  val People: Vector[(String, String)] = Vector(
    "hub" -> "Hub Researcher",
    "a1" -> "Ada One",
    "a2" -> "Ada Two",
    "a3" -> "Ada Three",
    "a4" -> "Ada Four",
    "bridge" -> "Bridge Researcher",
    "x1" -> "Xavier One",
    "x2" -> "Xena Two"
  )

  val Ambiguous: Vector[String] = Vector("jl1", "jl2")
  val AmbiguousName = "Jie Liu"
  val BlockedName = "Blocked Person"

  lazy val identities: Vector[ResearcherIdentity] =
    People.map { case (a, n) => researcher(a, n) } ++
      Ambiguous.map(a => researcher(a, AmbiguousName, confidence = 0.95)) :+
      researcher("blocked", BlockedName, codes = Vector("HAS_UNRESOLVED_DECISION"))

  /** Resolves a benchmark reference (`hub`, `a1`, ..., `C1`, `C2`) to its fixture ID or label. */
  def ref(r: String): String = r match {
    case "C1" => GraphFixtures.C1
    case "C2" => GraphFixtures.C2
    case a    => AgentTestSupport.researcherId(a)
  }

  val Bounds: RuntimeBounds = AgentTestSupport.Bounds.copy(tokenBudget = 200000)

  val Overrides: String =
    """scholarchain.rag.agents.evidence.max-bundle-tokens = 40000
      |scholarchain.rag.agents.synthesis.max-prompt-tokens = 60000
      |scholarchain.rag.agents.synthesis.max-output-tokens = 4000
      |scholarchain.rag.agents.synthesis.max-response-chars = 60000
      |scholarchain.rag.agents.synthesis.max-claims = 40
      |""".stripMargin

  def settings(extra: String = ""): AgentSettings =
    AgentTestSupport
      .settingsEither(Overrides + extra, Bounds)
      .fold(e => throw new AssertionError(e.mkString("; ")), identity)

  val TableNames: DynamoDbTableNames =
    DynamoDbTableNames(
      "RunLedger",
      "EntityLinkCache",
      "QuerySession",
      "EvidenceBundle",
      "ArtifactRegistry"
    )

  val Limits: DynamoDbLimits =
    DynamoDbLimits(TableNames, 3600L, 400000, 2048, 1024, 25, 16000000L, 100, 50, 1000000L)

  val FixedClock: Clock = Clock.fixed(Instant.parse("2026-11-12T00:00:00Z"), ZoneOffset.UTC)

  /** The durable audit store's bounds (storage derives them from the shared DynamoDB limits). */
  val AuditLimits: QueryAuditLimits = QueryAuditTable.limitsOf(Limits)

  final case class World(
      pipeline: CollaborationAnswerPipeline,
      store: MemoryItemStore,
      sessions: QuerySessionTable,
      bundles: EvidenceBundleTable,
      audits: QueryAuditPort,
      graph: CollaborationReadPort,
      client: LlmPort
  )

  /** Storage's pure in-memory QueryAudit port (the DynamoDB table's rules, no AWS). */
  def memoryAudits(limits: QueryAuditLimits = AuditLimits): InMemoryQueryAudits =
    new InMemoryQueryAudits(limits, Bounds, FixedClock)

  /** A ticker that advances 2 ms per reading (deterministic latency). */
  def ticker(): () => Long = {
    var t = 0L
    () => { t += 2000000L; t }
  }

  def world(
      client: LlmPort = new ModelBehavior.Client(ModelBehavior.Faithful),
      graph: CollaborationReadPort = GraphFixtures.reads(),
      extra: String = "",
      plannerModel: LlmPort = new FakePlannerModel(),
      audits: QueryAuditPort = memoryAudits(),
      auditBounds: RuntimeBounds = Bounds
  ): World = {
    val s = settings(extra)
    val store = new MemoryItemStore(
      Map(
        "QuerySession" -> Tables.QuerySession.keys,
        "EvidenceBundle" -> Tables.EvidenceBundle.keys
      )
    )
    val writer = new ConditionalItemWriter(
      store,
      new Retrier(
        RetryPolicy(3, 1L, 2L),
        new Sleeper { def sleep(m: Long): Unit = () },
        new Jitter { def draw(c: Long): Long = 0L }
      ),
      Limits
    )
    val sessions = new QuerySessionTable(store, "QuerySession", writer, Limits, FixedClock)
    val bundles = new EvidenceBundleTable(store, "EvidenceBundle", writer, Limits)
    val g = GraphFixtures.graphSettings()
    val pipeline = new CollaborationAnswerPipeline(
      QueryPlannerAgent
        .load(s.planner, plannerModel)
        .fold(e => throw new AssertionError(e.mkString), identity),
      new ResearcherResolverAgent(new AgentTestSupport.FakeGraph(identities), s.resolver),
      new CollaborationMetricsAgent(graph, g),
      new PathFinderAgent(graph, g),
      new CommunityAnalystAgent(graph, g),
      SemanticFixtures.agent(),
      new EvidenceBuilderAgent(s.evidence, Bounds),
      AnswerSynthesisAgent
        .load(s.synthesis, client)
        .fold(e => throw new AssertionError(e.mkString), identity),
      new ClaimVerificationAgent(s.verification),
      new AuditStage(sessions, bundles, audits, s.audit, auditBounds),
      ticker()
    )
    World(pipeline, store, sessions, bundles, audits, graph, client)
  }

  /** The claim texts a reader is shown: the summary and every kept claim. */
  def shownText(r: PipelineResult): String =
    (r.answer.summary +: r.response.toVector.flatMap(
      _.claims
        .filter { c =>
          c.verificationStatus == VerificationStatus.Verified ||
          c.verificationStatus == VerificationStatus.PartiallySupported
        }
        .map(_.text)
    )).mkString("\n")
}
