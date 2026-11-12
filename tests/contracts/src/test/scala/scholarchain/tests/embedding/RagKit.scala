package scholarchain.tests.embedding

import com.typesafe.config.ConfigFactory
import scholarchain.core.*
import scholarchain.core.config.ModelSettings
import scholarchain.rag.RagSettings
import scholarchain.rag.context.{ObjectStoreTextReader, SemanticContext, SemanticContextBuilder}
import scholarchain.rag.embedding.{LocalHashingEmbedder, SummaryContentProvider}
import scholarchain.rag.render.LabelIndex
import scholarchain.rag.retrieval.SemanticRetriever
import scholarchain.storage.ports.*
import scholarchain.storage.vectors.BoundedVectorQuery
import scholarchain.tests.embedding.EmbeddingKit.Window
import scholarchain.tests.storage.{FakeVectorStore, StorageKit}

/**
 * Rag-side support for the Phase 8 suites (owner: test-engineer): rag settings written here, Spark
 * `spark-semantic-summary-v1` rows built from the documented facts shape, a label index, and a
 * brute-force cosine search over the fake vector store (this suite's own reading of S3 Vectors
 * query semantics and of the filter syntax).
 */
object RagKit {
  val Dimension = 64

  val Models: ModelSettings = ModelSettings("test-llm-unused", LocalHashingEmbedder.ModelId)

  def ragHocon(extra: String = ""): String =
    s"""scholarchain.rag {
       |  settings-version = 2
       |  embedding {
       |    provider = "local-hashing"
       |    dimensions = $Dimension
       |    normalize = true
       |    region = "us-east-1"
       |    credentials-profile = "default-chain"
       |    max-input-chars = 8000
       |  }
       |  rendering {
       |    max-untrusted-value-chars = 200
       |    max-label-lines = 10
       |    max-filter-ids = 8
       |    max-filter-ids-total = 16
       |    max-filterable-bytes = 2048
       |    max-document-bytes = 32768
       |  }
       |  chunking {
       |    max-chunk-chars = 300
       |    overlap-sentences = 1
       |    max-chunks-per-document = 8
       |    permitted-abstract-sources = ["OPENALEX"]
       |  }
       |  context {
       |    max-items = 5
       |    max-semantic-lines-per-item = 20
       |    max-store-facts-per-item = 40
       |    max-text-bytes = 32768
       |  }
       |}
       |$extra
       |""".stripMargin

  def ragEither(extra: String = ""): Either[Vector[String], RagSettings] =
    RagSettings.fromConfig(ConfigFactory.parseString(ragHocon(extra)).resolve(), Models)

  def rag(extra: String = ""): RagSettings =
    ragEither(extra).fold(e => throw new IllegalStateException(e.mkString("; ")), identity)

  def embedder(s: RagSettings = rag()): LocalHashingEmbedder =
    LocalHashingEmbedder
      .fromSettings(s.embedding)
      .fold(e => throw new IllegalStateException(e), identity)

  private def ok[A](e: Either[String, A]): A =
    e.fold(m => throw new IllegalStateException(m), identity)

  def researcher(key: String): String = ok(ResearcherId.identity("identity-v1", s"emb-$key"))
  def work(key: String): String = ok(WorkId.of(WorkIdNamespace.DblpKey, s"conf/emb/$key"))
  def institution(key: String): String =
    ok(EntityKeyId.of(IdNamespace.Institution, "openalex-institution", key))
  def venue(key: String): String = ok(EntityKeyId.of(IdNamespace.Venue, "dblp-venue", key))
  def community(r: String): String = s"community:$Window:$r"

  def T(s: String): CellValue = CellValue.Text(s)

  /** One fact of the Spark `facts` array: name, value, untrusted flag, one evidence cell. */
  def fact(
      name: String,
      value: String,
      untrusted: Boolean,
      table: String,
      key: String,
      column: String
  ): CellValue =
    CellValue.Struct(
      Map(
        "name" -> T(name),
        "value" -> T(value),
        "untrustedText" -> CellValue.Bool(untrusted),
        "evidence" -> CellValue.Items(
          Vector(
            CellValue.Struct(
              Map(
                "table" -> T(table),
                "window" -> T(Window),
                "key" -> T(key),
                "column" -> T(column),
                "value" -> T(value)
              )
            )
          )
        )
      )
    )

  def summary(id: String, kind: String, subject: String, facts: Vector[CellValue]): ExportRow =
    ExportRow(
      Map(
        "summaryId" -> T(id),
        "summaryKind" -> T(kind),
        "subjectId" -> T(subject),
        "summaryVersion" -> T("semantic-summary-v1"),
        "facts" -> CellValue.Items(facts),
        "window" -> T(Window)
      )
    )

  /** Profile metrics with distinctive values, each citing its Spark table. */
  final case class Metrics(
      publicationCount: String = "48213",
      distinctCoauthorCount: String = "77731",
      coreness: String = "5931",
      componentSize: String = "60617"
  )

  def profile(
      id: String,
      r: String,
      name: String,
      works: Vector[String] = Vector.empty,
      m: Metrics = Metrics()
  ): ExportRow =
    summary(
      id,
      "RESEARCHER_PROFILE",
      r,
      Vector(
        fact("displayName", name, untrusted = true, "researchers", r, "displayName"),
        fact(
          "publicationCount",
          m.publicationCount,
          false,
          "researcher-collaboration-stats",
          r,
          "publicationCount"
        ),
        fact(
          "distinctCoauthorCount",
          m.distinctCoauthorCount,
          false,
          "researcher-collaboration-stats",
          r,
          "distinctCoauthorCount"
        ),
        fact("coreness", m.coreness, false, "researcher-coreness", r, "coreness"),
        fact("componentSize", m.componentSize, false, "researcher-components", r, "componentSize"),
        fact("communityId", community(r), false, "researcher-communities", r, "communityId")
      ) ++ (if (works.isEmpty) Vector.empty
            else
              Vector(
                fact(
                  "maximumCoauthorsWorkIds",
                  works.mkString("[", ", ", "]"),
                  false,
                  "researcher-collaboration-stats",
                  r,
                  "maximumCoauthorsWorkIds"
                )
              ))
    )

  /** A WORK row; `authors` become `author[i].researcherId` facts in the given order of `order`. */
  def workRow(
      id: String,
      w: String,
      title: String,
      venueName: String,
      authors: Vector[String],
      order: Vector[Int] = Vector.empty
  ): ExportRow = {
    val authorFacts = authors.zipWithIndex.map { case (a, i) =>
      fact(s"author[$i].researcherId", a, false, "authored", s"$a|$w", "researcherId")
    }
    val ordered = if (order.isEmpty) authorFacts else order.map(authorFacts)
    summary(
      id,
      "WORK",
      w,
      Vector(
        fact("title", title, untrusted = true, "works", w, "title"),
        fact("year", "2001", false, "works", w, "year"),
        fact("source", "DBLP", false, "works", w, "source"),
        fact("venueName", venueName, untrusted = true, "venues", venue("v1"), "name")
      ) ++ ordered
    )
  }

  def institutionRow(id: String, inst: String, name: String): ExportRow =
    summary(
      id,
      "INSTITUTION",
      inst,
      Vector(
        fact("name", name, untrusted = true, "institutions", inst, "name"),
        fact("countryCode", "SG", false, "institutions", inst, "countryCode"),
        fact("sourceDataset", "OPENALEX", false, "institutions", inst, "provenance.sourceDataset")
      )
    )

  /** Labels: researcher display names and work titles, all in [[Window]]. */
  def labels(names: Map[String, String], titles: Map[String, String]): LabelIndex = {
    val rs = names.toVector.map { case (id, n) =>
      ExportRow(Map("researcherId" -> T(id), "displayName" -> T(n), "window" -> T(Window)))
    }
    val ws = titles.toVector.map { case (id, t) =>
      ExportRow(Map("workId" -> T(id), "title" -> T(t), "window" -> T(Window)))
    }
    LabelIndex
      .build(rs.iterator, ws.iterator, Iterator.empty, 10000)
      .fold(e => throw new IllegalStateException(e), identity)
  }

  /** Cosine distance search over the fake store, with this suite's own filter evaluation. */
  final class BruteForceSearch(store: FakeVectorStore) extends VectorSearchExecutor {
    def search(
        indexName: String,
        vector: Vector[Float],
        topK: Int,
        filter: Option[ujson.Obj]
    ): Either[StorageError, Vector[RawVectorHit]] =
      Right(
        store
          .index(indexName)
          .values
          .toVector
          .filter(v => filter.forall(matches(_, v.metadata)))
          .map(v => RawVectorHit(v.key, Some(1.0 - cosine(vector, v.data)), v.metadata))
          .sortBy(h => (h.distance.get, h.key))
          .take(topK)
      )
  }

  def cosine(a: Vector[Float], b: Vector[Float]): Double = {
    val dot = a.zip(b).map { case (x, y) => x.toDouble * y.toDouble }.sum
    def n(v: Vector[Float]) = math.sqrt(v.map(x => x.toDouble * x).sum)
    dot / (n(a) * n(b))
  }

  def matches(f: ujson.Value, m: Map[String, MetadataValue]): Boolean = f match {
    case o: ujson.Obj if o.value.contains("$and") => o("$and").arr.forall(matches(_, m))
    case o: ujson.Obj =>
      o.value.forall { case (key, cond) =>
        cond.obj.forall {
          case ("$eq", ujson.Str(s)) => m.get(key).contains(MetadataValue.Str(s))
          case ("$in", a: ujson.Arr) =>
            val want = a.value.collect { case ujson.Str(s) => s }.toSet
            m.get(key) match {
              case Some(MetadataValue.Str(s))      => want(s)
              case Some(MetadataValue.StrList(vs)) => vs.exists(want)
              case _                               => false
            }
          case ("$gte", ujson.Num(n)) =>
            m.get(key).exists { case MetadataValue.Num(x) => x >= n; case _ => false }
          case ("$lte", ujson.Num(n)) =>
            m.get(key).exists { case MetadataValue.Num(x) => x <= n; case _ => false }
          case _ => false
        }
      }
    case _ => false
  }

  /**
   * The full local pipeline: rag's renderer behind storage's embedding queue, the local-hashing
   * model, and query, retrieval, and context building over the same fakes.
   */
  final class Pipeline(
      rows: Vector[ExportRow],
      val labelIndex: LabelIndex,
      ragExtra: String = "",
      storageExtra: String = ""
  ) {
    val settings: RagSettings = rag(ragExtra)
    val env: EmbeddingKit.Env = EmbeddingKit.env(Dimension, storageExtra)
    val h = new QueueHarness(env, rows)
    val provider: SummaryContentProvider = SummaryContentProvider.create(settings, labelIndex)
    val model: LocalHashingEmbedder = embedder(settings)
    h.texts = provider
    h.embedding = () => model
    val query = new BoundedVectorQuery(
      new BruteForceSearch(h.vectors),
      env.storage.s3vectors,
      StorageKit.Buckets.curated
    )
    val retriever = new SemanticRetriever(model, settings.embedding, query)

    def ingest(): scholarchain.storage.embedding.EmbeddingRunSummary = h.run()

    def hits(index: String, text: String, k: Int = 5): Vector[VectorHit] =
      retriever
        .search(index, text, k, Some(TimeWindow(2001, 2002)))
        .fold(e => throw new IllegalStateException(e), identity)

    def context(
        index: String,
        hs: Vector[VectorHit],
        reader: scholarchain.rag.context.TextReader = new ObjectStoreTextReader(h.objects)
    ): SemanticContext =
      new SemanticContextBuilder(settings.context, settings.embedding.modelVersion, reader)
        .build("q-emb-1", hs.map(index -> _))
  }
}
