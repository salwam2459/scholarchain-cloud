package scholarchain.services.api

import java.nio.charset.StandardCharsets

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.services.api.ApiTestSupport.*

/**
 * The reference examples under `scholarchain/services/api/examples/` match the contracts: each
 * decodes into its model, and a live response of the same kind has exactly the example's field
 * structure (every object key, recursively).
 */
class ContractExamplesSpec extends AnyFunSuite {

  private def example(name: String): String = {
    val in = getClass.getResourceAsStream(s"/scholarchain/services/api/examples/$name")
    assert(in != null, s"missing example $name")
    try new String(in.readAllBytes(), StandardCharsets.UTF_8)
    finally in.close()
  }

  /** The set of key paths of every object in the value (array elements share the path `[]`). */
  private def shape(v: ujson.Value, at: String = "$"): Set[String] = v match {
    case ujson.Obj(fs) => fs.toSet.flatMap { case (k, x) => shape(x, s"$at.$k") + s"$at.$k" }
    case ujson.Arr(xs) => xs.toSet.flatMap(shape(_, s"$at[]"))
    case _             => Set.empty
  }

  test("the request examples are accepted by the live API") {
    withApi() { api =>
      val sync = api.post(example("query-request-sync.json"))
      assert(sync.status == 200, sync.body)
      assert(json(sync)("sessionId").str == "s-client-7")
      val async = api.post(example("query-request-async.json"))
      assert(async.status == 202, async.body)
      api.awaitTerminal(json(async)("jobId").str)
    }
  }

  test("query-response, job-reference, job-status, and error examples match live responses") {
    withApi() { api =>
      val live = api.post(example("query-request-async.json").replace("ASYNC", "SYNC"))
      val ex = example("query-response.json")
      upickle.default.read[QueryResponse](ex)
      assert(shape(ujson.read(ex)) == shape(json(live)))

      val ref = api.post(example("query-request-async.json"))
      val exRef = example("job-reference.json")
      upickle.default.read[JobReference](exRef)
      assert(shape(ujson.read(exRef)) == shape(json(ref)))

      val done = api.awaitTerminal(json(ref)("jobId").str)
      val exStatus = example("job-status.json")
      upickle.default.read[JobStatusView](exStatus)
      assert(shape(ujson.read(exStatus)) == shape(done))

      val err = api.post("""{"question": "q?", "constraints": {"maxPathDepth": 50}}""")
      val exErr = example("error.json")
      val decoded = upickle.default.read[ErrorEnvelope](exErr)
      assert(decoded.error.code == json(err)("error")("code").str)
      assert(decoded.error.status == err.status)
      assert(decoded.error.details == upickle.default.read[ErrorEnvelope](err.body).error.details)
      assert(shape(ujson.read(exErr)) == shape(json(err)))
    }
  }

  test("evidence, graph-node, and graph-neighbors examples match live responses") {
    withApi() { api =>
      val q = upickle.default.read[QueryResponse](api.post("""{"question": "q?"}""").body)
      val ev = api.get(s"/v1/evidence/${q.answer.get.claims.head.evidenceIds.head}")
      val exEv = example("evidence.json")
      upickle.default.read[EvidenceResponse](exEv)
      assert(shape(ujson.read(exEv)) == shape(json(ev)))

      val node = api.get(s"/v1/graph/nodes/${GraphFixtures.Hub}")
      val exNode = example("graph-node.json")
      upickle.default.read[GraphNodeResponse](exNode)
      assert(shape(ujson.read(exNode)) == shape(json(node)))

      val page = api.get(s"/v1/graph/nodes/${GraphFixtures.Hub}/neighbors?depth=2&limit=2")
      val exPage = example("graph-neighbors.json")
      val decoded = upickle.default.read[NeighborsResponse](exPage)
      assert(decoded.truncated && decoded.nextCursor.isDefined)
      assert(json(page)("truncated").bool)
      assert(shape(ujson.read(exPage)) == shape(json(page)))

      val explain = api.get(s"/v1/explain/${q.queryId}")
      assert(explain.status == 200, explain.body)
      val exExplain = example("explain.json")
      upickle.default.read[scholarchain.services.api.explain.ExplainResponse](exExplain)
      assert(shape(ujson.read(exExplain)) == shape(json(explain)))
    }
  }

  test("health and readiness examples match live responses") {
    withApi() { api =>
      val h = api.get("/healthz", auth = false)
      val exH = example("health.json")
      assert(
        upickle.default.read[ops.HealthView](exH) == upickle.default.read[ops.HealthView](h.body)
      )
      api.graph.failWith = Some(
        scholarchain.storage.ports.CollaborationReadError
          .Store(scholarchain.storage.ports.StorageError.Transient("n", "t"))
      )
      val r = api.get("/readyz", auth = false)
      val exR = example("readiness.json")
      val decoded = upickle.default.read[ops.ReadinessView](exR)
      assert(
        decoded.checks
          .map(_.name) == upickle.default.read[ops.ReadinessView](r.body).checks.map(_.name)
      )
      assert(shape(ujson.read(exR)) == shape(json(r)))
    }
  }

  test("readyz emits readiness-v2 (with jobRegistry) and the v2 example decodes and round-trips") {
    assert(ops.ReadinessService.Schema == "readiness-v2")
    assert(ops.ReadinessService.RetiredSchemas == Vector("readiness-v1"))
    val exR = example("readiness.json")
    val decoded = upickle.default.read[ops.ReadinessView](exR)
    assert(decoded.schemaVersion == "readiness-v2")
    assert(decoded.jobRegistry == "durable")
    val rewritten = upickle.default.write(decoded)
    assert(upickle.default.read[ops.ReadinessView](rewritten) == decoded)
    assert(ujson.read(rewritten) == ujson.read(exR))
    withApi() { api =>
      val live = json(api.get("/readyz", auth = false))
      assert(live("schemaVersion").str == "readiness-v2")
      assert(Set("durable", "in-process-local").contains(live("jobRegistry").str))
      assert(!api.get("/readyz", auth = false).body.contains("readiness-v1"))
    }
  }

  test("every JSON response type has a reference example") {
    val types = Vector(
      "query-response.json" -> ApiSchemas.QueryResponse,
      "job-reference.json" -> ApiSchemas.JobReference,
      "job-status.json" -> ApiSchemas.JobStatus,
      "error.json" -> ApiSchemas.Error,
      "evidence.json" -> GraphSchemas.Evidence,
      "graph-node.json" -> GraphSchemas.GraphNode,
      "graph-neighbors.json" -> GraphSchemas.Neighbors,
      "explain.json" -> scholarchain.services.api.explain.ExplainResponse.Schema,
      "health.json" -> ops.ReadinessService.HealthSchema,
      "readiness.json" -> ops.ReadinessService.Schema
    )
    types.foreach { case (file, schema) =>
      val j = ujson.read(example(file))
      val v =
        j.obj.get("schemaVersion").orElse(j.obj.get("error").flatMap(_.obj.get("schemaVersion")))
      assert(v.map(_.str).contains(schema), file)
    }
  }
}
