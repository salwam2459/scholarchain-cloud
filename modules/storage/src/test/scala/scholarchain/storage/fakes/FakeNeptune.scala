package scholarchain.storage.fakes

import scala.collection.mutable

import scholarchain.storage.graph._
import scholarchain.storage.ports._

/**
 * An in-process Neptune bulk loader. `start` reads every staged CSV object under the request's
 * `s3://bucket/prefix/` source from the [[InMemoryObjectStore]] and applies it to an in-memory
 * graph, with the behavior the loader relies on:
 *
 *   - an ID that appears twice in one job, an edge whose endpoint is not a node, an edge whose ID
 *     is not the recomputed core GraphEdgeId, or an existing ID with different content (single
 *     cardinality, `updateSingleCardinalityProperties = false`) fails the job (`LOAD_FAILED`) with
 *     error-log entries, and nothing of that job is applied;
 *   - an existing ID with identical content is a no-op, so reloading the same files creates nothing
 *     new.
 *
 * Status polls report `LOAD_IN_PROGRESS` `pendingPolls` times before the final status (forever when
 * `neverFinish`). Faults can be queued for `start` and `status`.
 */
final class FakeNeptune(store: InMemoryObjectStore) extends GraphBulkLoader {
  val nodes: mutable.LinkedHashMap[String, NodeRecord] = mutable.LinkedHashMap.empty
  val edges: mutable.LinkedHashMap[String, EdgeRecord] = mutable.LinkedHashMap.empty
  val requests: mutable.Buffer[BulkLoadRequest] = mutable.Buffer.empty
  val statusCalls: mutable.Buffer[(String, Boolean)] = mutable.Buffer.empty
  var pendingPolls: Int = 0
  var neverFinish: Boolean = false

  /** When set, every job ends with this status and error log instead of being applied. */
  var forcedFailure: Option[(String, Vector[LoadErrorEntry])] = None
  val startFaults: mutable.Queue[StorageError] = mutable.Queue.empty
  val statusFaults: mutable.Queue[StorageError] = mutable.Queue.empty

  final private case class Job(status: String, errors: Vector[LoadErrorEntry], var pending: Int)
  private val jobs = mutable.LinkedHashMap.empty[String, Job]

  def start(r: BulkLoadRequest): Either[StorageError, String] =
    if (startFaults.nonEmpty) Left(startFaults.dequeue())
    else {
      requests += r
      val id = s"load-${jobs.size + 1}"
      val (status, errors) = forcedFailure.getOrElse(apply(r.source))
      jobs(id) = Job(status, errors, pendingPolls)
      Right(id)
    }

  def status(
      loadId: String,
      includeErrors: Boolean,
      errorsPerPage: Int
  ): Either[StorageError, LoadJobStatus] = {
    statusCalls += ((loadId, includeErrors))
    if (statusFaults.nonEmpty) Left(statusFaults.dequeue())
    else
      jobs.get(loadId) match {
        case None => Left(StorageError.Permanent("GetLoaderJobStatus", s"no load $loadId"))
        case Some(j) =>
          val s =
            if (neverFinish || j.pending > 0) { j.pending -= 1; "LOAD_IN_PROGRESS" }
            else j.status
          Right(
            LoadJobStatus(
              loadId,
              s,
              0L,
              0L,
              0L,
              j.errors.size.toLong,
              if (includeErrors) j.errors.take(errorsPerPage) else Vector.empty
            )
          )
      }
  }

  private def apply(source: String): (String, Vector[LoadErrorEntry]) = {
    val Uri = "s3://([^/]+)/(.*)".r
    val (bucket, prefix) = source match {
      case Uri(b, p) => (b, p)
      case _ => return ("LOAD_FAILED_INVALID_REQUEST", Vector(entry("BAD_SOURCE", source, "", 0)))
    }
    val objects = store.objects.toVector
      .filter { case (l, _) => l.bucket == bucket && l.key.startsWith(prefix) }
      .sortBy(_._1.key)
    val errors = Vector.newBuilder[LoadErrorEntry]
    val newNodes = mutable.LinkedHashMap.empty[String, NodeRecord]
    val newEdges = mutable.LinkedHashMap.empty[String, EdgeRecord]
    objects.foreach { case (loc, stored) =>
      val file = loc.key
      val isNodes = new String(stored.body, "UTF-8").startsWith(":ID,:LABEL")
      if (isNodes)
        NeptuneCsv.parseNodes(stored.body) match {
          case Left(e) => errors += entry("PARSING_ERROR", e, file, 0)
          case Right(ns) =>
            ns.zipWithIndex.foreach { case (n, i) =>
              if (newNodes.contains(n.id)) errors += entry("DUPLICATE_ID", n.id, file, i + 1)
              else if (nodes.get(n.id).exists(_ != n))
                errors += entry("CARDINALITY_VIOLATION", n.id, file, i + 1)
              else newNodes(n.id) = n
            }
        }
      else
        NeptuneCsv.parseEdges(stored.body) match {
          case Left(e) => errors += entry("PARSING_ERROR", e, file, 0)
          case Right(es) =>
            es.zipWithIndex.foreach { case (e, i) =>
              def known(id: String) = nodes.contains(id) || newNodes.contains(id)
              if (newEdges.contains(e.id)) errors += entry("DUPLICATE_ID", e.id, file, i + 1)
              else if (!known(e.fromId) || !known(e.toId))
                errors += entry("FROM_OR_TO_VERTEX_ARE_MISSING", e.id, file, i + 1)
              else if (GraphRecords.edgeIdProblem(e).nonEmpty)
                errors += entry("EDGE_ID_MISMATCH", GraphRecords.edgeIdProblem(e).get, file, i + 1)
              else if (edges.get(e.id).exists(_ != e))
                errors += entry("CARDINALITY_VIOLATION", e.id, file, i + 1)
              else newEdges(e.id) = e
            }
        }
    }
    val all = errors.result()
    if (all.nonEmpty) ("LOAD_FAILED", all)
    else {
      nodes ++= newNodes
      edges ++= newEdges
      ("LOAD_COMPLETED", Vector.empty)
    }
  }

  private def entry(code: String, message: String, file: String, record: Long) =
    LoadErrorEntry(code, message, file, record)
}

/** Records every query and returns a fixed result. */
final class RecordingExecutor(var result: ujson.Value = ujson.Arr()) extends OpenCypherExecutor {
  val calls: mutable.Buffer[(String, ujson.Obj)] = mutable.Buffer.empty
  def execute(query: String, parameters: ujson.Obj): Either[StorageError, ujson.Value] = {
    calls += ((query, parameters))
    Right(result)
  }
}
