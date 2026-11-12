package scholarchain.tests.embedding

import org.scalatest.funsuite.AnyFunSuite
import scholarchain.rag.RagSettings
import scholarchain.storage.embedding.EmbeddingRunSummary
import scholarchain.storage.loaders.StagingStatus
import scholarchain.storage.ports.*
import scholarchain.storage.vectors.VectorMetadataSchema
import scholarchain.tests.embedding.EmbeddingKit.*
import scholarchain.tests.embedding.RagKit.*
import scholarchain.tests.storage.{LoaderHarness, StorageKit, SyntheticRun}

/**
 * Contract alignment of `topic-institution-summary-v1` (Phase 8 decision: the index holds
 * INSTITUTION documents only). Owners: storage-engineer (routing), rag-engineer (templates and the
 * routing cross-check).
 *
 * Requirements covered:
 *   - R-P8-ROUTE-1: the Phase 7 contract kit routes INSTITUTION to the index, and rag's routing
 *     cross-check accepts it.
 *   - R-P8-ROUTE-2: a TOPIC_INSTITUTION_SUMMARY row is refused routing by the storage loader and by
 *     the embedding queue, is recorded, and stores nothing; INSTITUTION rows of the same load
 *     store.
 *   - R-P8-ROUTE-3: storage settings that route TOPIC_INSTITUTION_SUMMARY fail rag's cross-check,
 *     and even when routed, rag renders no TOPIC_INSTITUTION_SUMMARY document.
 */
class InstitutionRoutingSpec extends AnyFunSuite {

  private val inst = institution("I-route-1")

  private def routingProblems(problems: Vector[String]): Vector[String] =
    problems.filter(p => p.contains("routes document type") || p.contains("does not route"))

  test("R-P8-ROUTE-1: the contract kit routes INSTITUTION and rag's cross-check agrees") {
    assert(StorageKit.DocTypes("topic-institution-summary-v1") == "INSTITUTION")
    val idx = StorageKit.Settings.s3vectors.index("topic-institution-summary-v1").get
    assert(idx.documentTypes == Vector("INSTITUTION"))
    assert(StorageKit.Settings.s3vectors.indexForDocumentType("TOPIC_INSTITUTION_SUMMARY").isEmpty)
    assert(routingProblems(RagSettings.crossCheck(rag(), StorageKit.Settings.s3vectors)).isEmpty)
  }

  test("R-P8-ROUTE-2: the Phase 7 S3 Vectors loader refuses a TOPIC_INSTITUTION_SUMMARY row") {
    val rows = SyntheticRun.summaryRows ++ Vector(
      SyntheticRun.summaryRow("summary-ti", "TOPIC_INSTITUTION_SUMMARY", inst, "a topic summary"),
      SyntheticRun.summaryRow("summary-in", "INSTITUTION", inst, "an institution summary")
    )
    val h = new LoaderHarness(
      SyntheticRun.build(SyntheticRun.defaultRows + ("semantic-summaries" -> rows))
    )
    val rep = h.vectorLoader.load(h.directory)
    assert(rep.status == StagingStatus.Incomplete, rep)
    val refused = h.ledger.rejected.filter(_.subject.endsWith("/summary-ti"))
    assert(refused.map(_.reason) == Vector(RejectReason.InvalidRecord), h.ledger.rejected)
    assert(refused.head.detail.contains("TOPIC_INSTITUTION_SUMMARY"))
    val docTypes = h.vectors.allStored.map(v => str(v.metadata, VectorMetadataSchema.DocType))
    assert(docTypes.contains("INSTITUTION") && !docTypes.contains("TOPIC_INSTITUTION_SUMMARY"))
    assert(h.vectors.index(StorageKit.IndexNames("topic-institution-summary-v1")).size == 1)
  }

  test("R-P8-ROUTE-2: the embedding queue refuses it while scanning, before rendering") {
    val rows = Vector(
      institutionRow("summary-in", inst, "Kestrel Institute"),
      summary(
        "summary-ti",
        "TOPIC_INSTITUTION_SUMMARY",
        inst,
        Vector(fact("name", "x", true, "institutions", inst, "name"))
      )
    )
    val p = new Pipeline(rows, labels(Map.empty, Map.empty))
    val s = p.ingest()
    assert(s.status == EmbeddingRunSummary.Incomplete, s.toJson)
    val refused = p.h.ledger.rejected.filter(_.subject.endsWith("/summary-ti"))
    assert(
      refused.size == 1 && refused.head.reason == RejectReason.InvalidRecord,
      p.h.ledger.rejected
    )
    val stored = p.h.storedVectors
    assert(
      stored.size == 1 && str(stored.head.metadata, VectorMetadataSchema.DocType) == "INSTITUTION"
    )
    assert(list(stored.head.metadata, VectorMetadataSchema.InstitutionIds) == Vector(inst))
  }

  test("R-P8-ROUTE-3: routing TOPIC_INSTITUTION_SUMMARY fails the cross-check; rag still refuses") {
    val routed = loadEnv(
      RagKit.Dimension,
      routing =
        Map("topic-institution-summary-v1" -> Vector("INSTITUTION", "TOPIC_INSTITUTION_SUMMARY"))
    ).fold(e => fail(e.mkString("; ")), identity)
    val problems = routingProblems(RagSettings.crossCheck(rag(), routed.storage.s3vectors))
    assert(problems.exists(_.contains("TOPIC_INSTITUTION_SUMMARY")), problems)
    val h = new QueueHarness(
      routed,
      Vector(
        summary(
          "summary-ti",
          "TOPIC_INSTITUTION_SUMMARY",
          inst,
          Vector(fact("name", "x", true, "institutions", inst, "name"))
        )
      )
    )
    h.texts =
      scholarchain.rag.embedding.SummaryContentProvider.create(rag(), labels(Map.empty, Map.empty))
    h.embedding = () => embedder()
    val s = h.run()
    val refused = h.ledger.rejected
    assert(refused.size == 1 && refused.head.detail.contains("no template"), refused)
    assert(h.storedVectors.isEmpty && s.bedrock.invocations == 0)
  }
}
