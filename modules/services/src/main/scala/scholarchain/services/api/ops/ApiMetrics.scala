package scholarchain.services.api.ops

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.LongAdder

import scala.jdk.CollectionConverters.*

import scholarchain.services.api.{DownstreamFailure, DownstreamGuard}
import scholarchain.services.api.jobs.JobRunner

/**
 * In-process counters for `/metrics` (JDK atomics only; no metrics library).
 *
 * Labels are closed sets, so no user text, ID, key, or body can reach the output and the label
 * cardinality is bounded: the route template (the request path is never used; an unmatched request
 * is `<unmatched>`), the method (one of the HTTP methods below, any other is `OTHER`), the status
 * class (`2xx` .. `5xx`), and the dependency names and outcome codes of the guard.
 */
final class ApiMetrics(routeTemplates: Vector[String]) {
  import ApiMetrics.*

  final private class Latency {
    val count = new LongAdder
    val sumMillis = new LongAdder
    @volatile var maxMillis = 0L
    def add(ms: Long): Unit = {
      count.increment(); sumMillis.add(ms)
      synchronized { if (ms > maxMillis) maxMillis = ms }
    }
  }

  private val requests = new ConcurrentHashMap[(String, String, String), Latency]()
  private val downstream = new ConcurrentHashMap[(String, String), LongAdder]()
  private val knownRoutes = routeTemplates.toSet + Unmatched

  /** Records one finished request (the router's observer). */
  def request(method: String, template: String, status: Int, millis: Long): Unit = {
    val m = if (Methods.contains(method)) method else "OTHER"
    val t = if (knownRoutes.contains(template)) template else Unmatched
    val s = if (status >= 100 && status <= 599) s"${status / 100}xx" else "other"
    requests.computeIfAbsent((m, t, s), _ => new Latency).add(math.max(0L, millis))
  }

  /** Records one guarded downstream call outcome. */
  def downstreamOutcome(dependency: String, outcome: String): Unit =
    downstream.computeIfAbsent((dependency, outcome), _ => new LongAdder).increment()

  /** The Prometheus text exposition (version 0.0.4) of every counter, sorted by labels. */
  def render(runner: JobRunner): String = {
    val b = new StringBuilder
    def line(s: String): Unit = { b.append(s); b.append('\n') }
    val req = requests.asScala.toVector.sortBy(_._1)
    def label(k: (String, String, String)) =
      s"""method="${k._1}",route="${k._2}",status="${k._3}""""
    line(
      "# HELP scholarchain_http_requests_total Requests by method, route template, and status class."
    )
    line("# TYPE scholarchain_http_requests_total counter")
    req.foreach { case (k, l) =>
      line(s"scholarchain_http_requests_total{${label(k)}} ${l.count.sum}")
    }
    line("# HELP scholarchain_http_request_duration_ms_sum Total request latency in milliseconds.")
    line("# TYPE scholarchain_http_request_duration_ms_sum counter")
    req.foreach { case (k, l) =>
      line(s"scholarchain_http_request_duration_ms_sum{${label(k)}} ${l.sumMillis.sum}")
    }
    line(
      "# HELP scholarchain_http_request_duration_ms_max Largest request latency in milliseconds."
    )
    line("# TYPE scholarchain_http_request_duration_ms_max gauge")
    req.foreach { case (k, l) =>
      line(s"scholarchain_http_request_duration_ms_max{${label(k)}} ${l.maxMillis}")
    }
    line(
      "# HELP scholarchain_downstream_calls_total Guarded downstream calls by dependency and outcome."
    )
    line("# TYPE scholarchain_downstream_calls_total counter")
    downstream.asScala.toVector.sortBy(_._1).foreach { case ((d, o), n) =>
      line(s"""scholarchain_downstream_calls_total{dependency="$d",outcome="$o"} ${n.sum}""")
    }
    line("# HELP scholarchain_query_runs Graph-RAG workflow runs by executor state.")
    line("# TYPE scholarchain_query_runs gauge")
    line(s"""scholarchain_query_runs{state="active"} ${runner.activeRuns}""")
    line(s"""scholarchain_query_runs{state="queued"} ${runner.queuedRuns}""")
    b.toString
  }
}

object ApiMetrics {
  val Unmatched = "<unmatched>"
  val Methods: Set[String] = Set("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS")
  val ContentType = "text/plain; version=0.0.4; charset=utf-8"

  /** The closed outcome code of a guarded call. */
  def outcome(r: Either[DownstreamFailure, ?]): String = r match {
    case Right(_)                               => "success"
    case Left(_: DownstreamFailure.Unavailable) => "unavailable"
    case Left(_: DownstreamFailure.Failed)      => "failed"
    case Left(_: DownstreamFailure.TimedOut)    => "timeout"
    case Left(_: DownstreamFailure.CircuitOpen) => "circuit_open"
  }
}

/**
 * A guard that counts the outcome of every call of `inner` per dependency. Dependency names are the
 * fixed names the services pass, never request data.
 */
final class MeteredGuard(inner: DownstreamGuard, metrics: ApiMetrics) extends DownstreamGuard {
  def call[A](dependency: String, budgetMillis: Option[Long] = None)(
      f: => Either[DownstreamFailure, A]
  ): Either[DownstreamFailure, A] = {
    val r = inner.call(dependency, budgetMillis)(f)
    metrics.downstreamOutcome(dependency, ApiMetrics.outcome(r))
    r
  }
  override def openCircuits: Vector[String] = inner.openCircuits
  override def openFor(dependency: String): Option[Long] = inner.openFor(dependency)
}
