package scholarchain.storage.fakes

import scala.collection.mutable

import scholarchain.storage.config.S3VectorsSettings
import scholarchain.storage.ports._
import scholarchain.storage.vectors.VectorMetadataSchema

/**
 * An in-process S3 Vectors bucket. It enforces what the service enforces, independently of the
 * writer: the index must exist; every vector must have the index dimension and finite components;
 * keys must be distinct within a PutVectors call; at most `max-vectors-per-put` vectors per call
 * and `max-get-keys` keys per GetVectors call; metadata within the total and filterable budgets
 * (filterable = not among the index's non-filterable keys); topK within `max-top-k`. Queries
 * evaluate the rendered filter JSON (`$eq`, `$in` with any-element semantics on lists, `$gte`,
 * `$lte`, `$and`); any other operator is an error, and a filter on a non-filterable key is an
 * error.
 *
 * `failPuts` scripts failures of the next PutVectors calls; every call is counted.
 */
final class InMemoryVectorStore(limits: S3VectorsSettings)
    extends VectorStore
    with VectorSearchExecutor
    with VectorIndexCatalog
    with VectorIndexProvisioner {

  val indexes: mutable.Map[String, VectorIndexSpec] = mutable.LinkedHashMap.empty
  val vectors: mutable.Map[String, mutable.LinkedHashMap[String, StoredVector]] =
    mutable.LinkedHashMap.empty
  val putCalls: mutable.Buffer[(String, Vector[String])] = mutable.Buffer.empty
  val getCalls: mutable.Buffer[(String, Vector[String])] = mutable.Buffer.empty
  val searches: mutable.Buffer[(String, Int, Option[ujson.Obj])] = mutable.Buffer.empty
  val failPuts: mutable.Queue[StorageError] = mutable.Queue.empty

  def create(spec: VectorIndexSpec): Either[StorageError, Unit] =
    if (indexes.contains(spec.name)) Left(StorageError.PreconditionFailed("CreateIndex", spec.name))
    else if (spec.dimension < limits.minDimension || spec.dimension > limits.maxDimension)
      Left(StorageError.Permanent("CreateIndex", s"dimension ${spec.dimension}"))
    else if (spec.nonFilterableKeys.size > limits.maxNonFilterableKeys)
      Left(StorageError.Permanent("CreateIndex", "too many non-filterable keys"))
    else {
      indexes(spec.name) = spec
      vectors(spec.name) = mutable.LinkedHashMap.empty
      Right(())
    }

  def describe(indexName: String): Either[StorageError, Option[VectorIndexSpec]] =
    Right(indexes.get(indexName))

  def get(indexName: String, keys: Vector[String]): Either[StorageError, Vector[ExistingVector]] = {
    getCalls += ((indexName, keys))
    vectors.get(indexName) match {
      case None => Left(StorageError.NotFound("GetVectors", indexName))
      case Some(_) if keys.size > limits.maxGetKeys =>
        Left(StorageError.Permanent("GetVectors", s"${keys.size} keys"))
      case Some(vs) =>
        Right(keys.flatMap(k => vs.get(k).map(v => ExistingVector(v.key, v.metadata))))
    }
  }

  def put(indexName: String, batch: Vector[StoredVector]): Either[StorageError, Unit] = {
    putCalls += ((indexName, batch.map(_.key)))
    if (failPuts.nonEmpty) Left(failPuts.dequeue())
    else
      (indexes.get(indexName), vectors.get(indexName)) match {
        case (Some(spec), Some(vs)) =>
          val problem =
            if (batch.isEmpty) Some("no vectors")
            else if (batch.size > limits.maxVectorsPerPut) Some(s"${batch.size} vectors")
            else if (batch.map(_.key).distinct.size != batch.size)
              Some("duplicate keys in the request")
            else
              batch.iterator
                .flatMap { v =>
                  val (total, filterable) =
                    VectorMetadataSchema.sizes(v.metadata, spec.nonFilterableKeys)
                  if (v.data.size != spec.dimension) Some(s"${v.key}: dimension ${v.data.size}")
                  else if (v.data.exists(f => f.isNaN || f.isInfinite))
                    Some(s"${v.key}: not finite")
                  else if (total > limits.maxMetadataBytes) Some(s"${v.key}: metadata $total bytes")
                  else if (filterable > limits.maxFilterableMetadataBytes)
                    Some(s"${v.key}: filterable metadata $filterable bytes")
                  else None
                }
                .nextOption()
          problem match {
            case Some(p) => Left(StorageError.Permanent("PutVectors", s"ValidationException: $p"))
            case None    => batch.foreach(v => vs(v.key) = v); Right(())
          }
        case _ => Left(StorageError.NotFound("PutVectors", indexName))
      }
  }

  def search(
      indexName: String,
      vector: Vector[Float],
      topK: Int,
      filter: Option[ujson.Obj]
  ): Either[StorageError, Vector[RawVectorHit]] = {
    searches += ((indexName, topK, filter))
    (indexes.get(indexName), vectors.get(indexName)) match {
      case (Some(spec), Some(vs)) =>
        if (topK < 1 || topK > limits.maxTopK)
          Left(StorageError.Permanent("QueryVectors", s"topK $topK"))
        else if (vector.size != spec.dimension)
          Left(StorageError.Permanent("QueryVectors", "dimension"))
        else {
          val matched = vs.values.toVector.map { v =>
            filter
              .fold[Either[String, Boolean]](Right(true))(f =>
                InMemoryVectorStore.matches(f, v.metadata, spec)
              )
              .map(ok => v -> ok)
          }
          matched.collectFirst { case Left(e) => e } match {
            case Some(e) => Left(StorageError.Permanent("QueryVectors", s"ValidationException: $e"))
            case None =>
              Right(
                matched
                  .collect { case Right((v, true)) => v }
                  .map(v =>
                    RawVectorHit(
                      v.key,
                      Some(distance(spec.distanceMetric, vector, v.data)),
                      v.metadata
                    )
                  )
                  .sortBy(h => (h.distance.get, h.key))
                  .take(topK)
              )
          }
        }
      case _ => Left(StorageError.NotFound("QueryVectors", indexName))
    }
  }

  private def distance(metric: DistanceMetric, a: Vector[Float], b: Vector[Float]): Double = {
    val dot = a.zip(b).map { case (x, y) => x.toDouble * y }.sum
    metric match {
      case DistanceMetric.Euclidean =>
        math.sqrt(a.zip(b).map { case (x, y) => (x.toDouble - y) * (x.toDouble - y) }.sum)
      case DistanceMetric.Cosine =>
        def norm(v: Vector[Float]) = math.sqrt(v.map(x => x.toDouble * x).sum)
        1.0 - dot / (norm(a) * norm(b))
    }
  }
}

object InMemoryVectorStore {

  /** Evaluates a rendered filter against one vector's metadata. */
  def matches(
      filter: ujson.Value,
      metadata: Map[String, MetadataValue],
      spec: VectorIndexSpec
  ): Either[String, Boolean] = filter match {
    case ujson.Obj(fields) if fields.size == 1 && fields.contains("$and") =>
      fields("$and") match {
        case ujson.Arr(parts) if parts.nonEmpty =>
          parts.foldLeft[Either[String, Boolean]](Right(true)) { (acc, p) =>
            acc.flatMap(ok => matches(p, metadata, spec).map(ok && _))
          }
        case other => Left(s"$$and needs a non-empty array, got $other")
      }
    case ujson.Obj(fields) if fields.size == 1 =>
      val (key, condition) = fields.head
      if (key.startsWith("$")) Left(s"unsupported operator $key")
      else if (spec.nonFilterableKeys.contains(key)) Left(s"$key is not filterable")
      else
        condition match {
          case ujson.Obj(ops) if ops.size == 1 =>
            val (op, arg) = ops.head
            val value = metadata.get(key)
            (op, arg, value) match {
              case ("$eq", ujson.Str(s), v) => Right(v.contains(MetadataValue.Str(s)))
              case ("$in", ujson.Arr(items), v) =>
                val wanted = items.collect { case ujson.Str(s) => s }.toSet
                if (wanted.size != items.size) Left(s"$$in on $key needs strings")
                else
                  Right(v match {
                    case Some(MetadataValue.Str(s))      => wanted.contains(s)
                    case Some(MetadataValue.StrList(vs)) => vs.exists(wanted.contains)
                    case _                               => false
                  })
              case ("$gte", ujson.Num(n), v) =>
                Right(v.exists { case MetadataValue.Num(x) => x >= n; case _ => false })
              case ("$lte", ujson.Num(n), v) =>
                Right(v.exists { case MetadataValue.Num(x) => x <= n; case _ => false })
              case (other, a, _) => Left(s"unsupported condition $other $a on $key")
            }
          case other => Left(s"$key needs one operator, got $other")
        }
    case other => Left(s"malformed filter $other")
  }
}
