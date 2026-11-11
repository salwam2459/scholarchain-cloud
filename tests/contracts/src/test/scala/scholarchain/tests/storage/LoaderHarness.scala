package scholarchain.tests.storage

import scala.collection.mutable

import scholarchain.core.Sha256
import scholarchain.storage.loaders.*
import scholarchain.storage.ports.*
import scholarchain.storage.vectors.VectorWriter
import scholarchain.tests.storage.StorageKit.*

/**
 * A deterministic stand-in for the embedding stage (rag-engineer's Phase 8 work): renders the
 * `facts` cell to text and derives a non-zero 3-component embedding from the text hash. Tests can
 * override the text per source key, refuse rows, or change the model version.
 */
final class FakeContentProvider extends VectorContentProvider {
  var textOf: Map[String, String] = Map.empty
  var refuse: Set[String] = Set.empty
  var modelVersion = "embed-v1"
  var chunksOf: Map[String, Vector[RenderedChunk]] = Map.empty
  val rendered: mutable.ArrayBuffer[VectorSourceRow] = mutable.ArrayBuffer.empty

  def embed(text: String): Vector[Float] = {
    val h = Sha256.hexOfUtf8(text)
    (0 until 3).toVector.map(i => 0.1f + Integer.parseInt(h.substring(i * 2, i * 2 + 2), 16) / 256f)
  }

  def render(row: VectorSourceRow): Either[String, Vector[RenderedChunk]] = {
    rendered += row
    if (refuse.contains(row.sourceKey)) Left("refused by the test provider")
    else
      chunksOf.get(row.sourceKey) match {
        case Some(cs) => Right(cs)
        case None =>
          val facts = row.content match {
            case CellValue.Items(vs) =>
              vs.collect { case CellValue.Struct(f) =>
                f.values.collect { case CellValue.Text(t) => t }
              }.flatten
            case _ => Vector.empty
          }
          val t = textOf.getOrElse(
            row.sourceKey,
            s"${row.documentType} ${row.subjectId}: ${facts.mkString("; ")}"
          )
          val researchers =
            if (row.documentType == "RESEARCHER_PROFILE") Vector(row.subjectId) else Vector.empty
          Right(
            Vector(
              RenderedChunk(
                None,
                t,
                "render-v1",
                embed(t),
                modelVersion,
                FilterAttributes(
                  researchers,
                  Vector.empty,
                  Vector.empty,
                  Vector.empty,
                  Vector("DBLP")
                )
              )
            )
          )
      }
  }
}

/** One set of fakes behind all four loaders, so a test can load and reload the same run. */
class LoaderHarness(val run: SyntheticRun.Built) {
  val objects = new FakeObjectStore
  val dy: StorageKit.Dynamo = dynamo()
  val vectors = new FakeVectorStore(Settings.s3vectors.indexes.map(_.spec))
  val bulk = new FakeBulkLoader
  val ledger = new FakeLedger
  val provider = new FakeContentProvider
  val sleeper = new NoSleep
  val rowSource: FakeRowSource = run.rowSource()
  val directory: MapRunDirectory = run.directory()

  def s3Loader: S3StagingLoader =
    new S3StagingLoader(objects, Buckets, Settings, ledger, retrier(sleeper))

  def dynamoLoader: DynamoDbManifestLoader =
    new DynamoDbManifestLoader(dy.artifacts, dy.names.artifactRegistry, Settings, ledger)

  def neptuneLoader: NeptuneManifestLoader =
    new NeptuneManifestLoader(
      objectWriter(objects, sleeper),
      objects,
      Buckets,
      bulk,
      rowSource,
      dy.artifacts,
      Settings,
      "us-east-1",
      retrier(sleeper),
      sleeper,
      ledger
    )

  def vectorWriter: VectorWriter =
    new VectorWriter(
      vectors,
      objectWriter(objects, sleeper),
      Buckets,
      Settings,
      retrier(sleeper),
      ledger
    )

  def vectorLoader: S3VectorsManifestLoader =
    new S3VectorsManifestLoader(
      vectorWriter,
      vectors,
      rowSource,
      provider,
      dy.artifacts,
      Settings,
      ledger
    )

  /** A snapshot of every store, compared before and after a reload. */
  def snapshot: (
      Vector[(String, Vector[Byte], Map[String, String])],
      Vector[(String, Vector[Item])],
      Vector[
        (String, Vector[(String, Vector[Float], Map[String, MetadataValue])])
      ]
  ) = (
    objects.objects.toVector
      .map { case (l, s) => (l.toString, s.body.toVector, s.metadata) }
      .sortBy(_._1),
    dy.store.tables.toVector.map { case (n, t) => n -> t.values.toVector }.sortBy(_._1),
    vectors.indexes.toVector
      .map { case (n, i) =>
        n -> i.values.toVector.map(v => (v.key, v.data, v.metadata)).sortBy(_._1)
      }
      .sortBy(_._1)
  )
}
