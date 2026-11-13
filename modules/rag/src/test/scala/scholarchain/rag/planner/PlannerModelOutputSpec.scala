package scholarchain.rag.planner

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.{CollaborationMetric, QueryIntent}
import scholarchain.rag.agents.AgentTestSupport
import scholarchain.rag.llm.{AttemptStatus, LlmUsage, ScriptedLlmClient, ScriptedReply}

/**
 * Every model reply is validated before use. Malformed replies are retried only within the
 * configured bound (`max-retries` = 2, so at most 3 calls), then the deterministic rules take over
 * or the planner refuses. The audit keeps codes and hashes, never the reply text.
 */
class PlannerModelOutputSpec extends AnyFunSuite {
  import AgentTestSupport.*
  import PlannerTestSupport.*

  private val question = "Which researchers have the most distinct coauthors in 2020-2026?"
  private val valid = proposal(
    Seq("RESEARCHER_RANKING"),
    window = Some(window(2020, 2026)),
    metric = Some("DISTINCT_COAUTHOR_COUNT")
  )
  private val maxCalls = settings().planner.maxRetries + 1

  private def run(replies: ScriptedReply*) = {
    val client = ScriptedLlmClient.sequence(replies*)
    (planner(client).plan("q-7", question), client)
  }

  private def firstCodes(r: ScriptedReply): Vector[String] = {
    val (o, _) = run(r)
    o.audit.modelAttempts.head.codes
  }

  test("malformed structured output is rejected with the matching code") {
    val cases: Vector[(String, String)] = Vector(
      "Sure! Here is the plan you asked for." -> "RESPONSE_NOT_JSON",
      ("```json\n" + text(valid) + "\n```") -> "RESPONSE_NOT_JSON",
      (text(valid) + " trailing") -> "RESPONSE_NOT_JSON",
      "[1, 2, 3]" -> "RESPONSE_NOT_OBJECT",
      text(valid).replace("\"intents\"", "\"intents\":[\"BRIDGE_RANKING\"],\"intents\"") ->
        "RESPONSE_DUPLICATE_MEMBER",
      text(valid).replace("{\"startYear\":2020", "{\"startYear\":2020,\"startYear\":2019") ->
        "RESPONSE_DUPLICATE_MEMBER",
      ("{" + " " * 5000 + "}") -> "RESPONSE_TOO_LONG",
      edit(valid, "rankingMetric", None) -> PlanProposal.MissingMember,
      edit(valid, "cypher", Some(ujson.Str("MATCH (n) RETURN n"))) -> PlanProposal.UnknownMember,
      edit(valid, "schemaVersion", Some(ujson.Str("query-plan-proposal-v0"))) ->
        PlanProposal.WrongSchemaVersion,
      edit(valid, "intents", Some(ujson.Arr("DELETE_GRAPH"))) -> PlanProposal.UnknownIntent,
      edit(valid, "intents", Some(ujson.Arr())) -> PlanProposal.NoIntent,
      edit(valid, "intents", Some(ujson.Str("RESEARCHER_RANKING"))) -> PlanProposal.WrongType,
      edit(valid, "rankingMetric", Some(ujson.Str("H_INDEX"))) -> PlanProposal.UnknownMetric,
      edit(valid, "researcherNames", Some(ujson.Arr("A B", "A B"))) -> PlanProposal.DuplicateItem,
      edit(valid, "researcherNames", Some(ujson.Arr("a", "b", "c", "d", "e"))) ->
        PlanProposal.TooManyItems,
      edit(valid, "window", Some(window(2026, 2020))) -> PlanProposal.InvalidWindow,
      edit(valid, "window", Some(ujson.read("""{"startYear":2020.5,"endYear":2026}"""))) ->
        PlanProposal.InvalidWindow,
      edit(valid, "window", Some(ujson.read("""{"startYear":2020,"endYear":2026,"x":1}"""))) ->
        PlanProposal.UnknownMember
    )
    cases.foreach { case (reply, code) =>
      assert(firstCodes(ScriptedReply.Text(reply)).contains(code), s"$code for $reply")
    }
  }

  test("a schema-valid reply that breaks the policy is rejected too") {
    val noMetric = edit(valid, "rankingMetric", Some(ujson.Null))
    assert(firstCodes(ScriptedReply.Text(noMetric)).contains("POLICY_RANKING_METRIC_UNSPECIFIED"))
    val wrongWindow = edit(valid, "window", Some(window(1999, 2000)))
    assert(
      firstCodes(ScriptedReply.Text(wrongWindow)).contains("POLICY_WINDOW_NOT_AVAILABLE:1999-2000")
    )
    val strayMetric = text(proposal(Seq("COMMUNITY_COMPARISON"), metric = Some("CORENESS")))
    assert(
      firstCodes(ScriptedReply.Text(strayMetric)).contains("POLICY_METRIC_WITHOUT_RANKING_INTENT")
    )
  }

  test("a community-level metric is never a ranking metric: the reply and the policy refuse it") {
    assert(CollaborationMetric.communityLevel.nonEmpty)
    CollaborationMetric.communityLevel.foreach { m =>
      val reply = edit(valid, "rankingMetric", Some(ujson.Str(m.wire)))
      assert(firstCodes(ScriptedReply.Text(reply)).contains(PlanProposal.UnknownMetric), m.wire)
      val (o, client) = run(ScriptedReply.Text(reply))
      assert(client.callCount == maxCalls, m.wire)
      // the model never planned it; the deterministic rules did, with a researcher-level metric
      assert(o.asInstanceOf[PlannerOutcome.Planned].source == PlanSource.DeterministicFallback)
      assert(
        planned(o).plan.rankingMetric.forall(x => !x.communityLevel),
        m.wire
      )
    }
    val community = PlanProposal(
      Vector(QueryIntent.ResearcherRanking),
      Vector.empty,
      None,
      Vector.empty,
      Vector.empty,
      Vector.empty,
      Vector.empty,
      Some(CollaborationMetric.CommunitySize)
    )
    val s = settings().planner
    assert(
      PlanPolicy
        .check(community, question, s)
        .left
        .toOption
        .exists(
          _.contains("POLICY_METRIC_NOT_RANKABLE")
        )
    )
    assert(
      PlanPolicy
        .check(
          community.copy(rankingMetric = Some(CollaborationMetric.DistinctCoauthorCount)),
          question,
          s
        )
        .isRight
    )
  }

  test("a valid first reply is used as is: one call, source MODEL") {
    val (o, client) = run(ScriptedReply.Text(text(valid), LlmUsage(Some(1200L), Some(80L))))
    val p = planned(o).plan
    assert(client.callCount == 1)
    assert(p.rankingMetric.contains(CollaborationMetric.DistinctCoauthorCount))
    val a = o.audit.modelAttempts.head
    assert(a.status == AttemptStatus.Valid)
    assert(a.usage == LlmUsage(Some(1200L), Some(80L)))
    assert(a.estimatedPromptTokens > 0)
    assert(a.responseSha256.exists(_.startsWith("sha256:")))
  }

  test("a malformed reply is retried with a fixed note of codes, and a valid retry is used") {
    val bad = "I think the user wants rankings. {\"intents\": oops"
    val (o, client) = run(ScriptedReply.Text(bad), ScriptedReply.Text(text(valid)))
    assert(o.isInstanceOf[PlannerOutcome.Planned])
    assert(o.asInstanceOf[PlannerOutcome.Planned].source == PlanSource.Model)
    assert(client.callCount == 2)
    assert(
      o.audit.modelAttempts.map(_.status) == Vector(AttemptStatus.Invalid, AttemptStatus.Valid)
    )
    val second = client.calls(1)
    assert(second.metadata.attempt == 2)
    assert(second.prompt.contains("rejected by the validator with these codes: RESPONSE_NOT_JSON"))
    // the rejected text is never echoed back, and never stored in the audit
    assert(!second.prompt.contains("I think the user wants rankings"))
    assert(!o.audit.toString.contains("I think the user wants rankings"))
  }

  test("retries are bounded: after the last attempt the deterministic rules plan the question") {
    val (o, client) = run(ScriptedReply.Text("not json"))
    assert(client.callCount == maxCalls)
    assert(o.audit.modelAttempts.size == maxCalls)
    assert(o.audit.modelAttempts.forall(_.status == AttemptStatus.Invalid))
    assert(o.asInstanceOf[PlannerOutcome.Planned].source == PlanSource.DeterministicFallback)
    assert(o.audit.fallbackCodes == Vector("RESPONSE_NOT_JSON"))
    assert(planned(o).plan.intents == Vector(QueryIntent.ResearcherRanking))
  }

  test("retry exhaustion with a question the rules cannot plan refuses (the query abstains)") {
    val client = ScriptedLlmClient.sequence(ScriptedReply.Text("{}"))
    val o = planner(client).plan("q-8", "Who are the top researchers?")
    assert(client.callCount == maxCalls)
    assert(refusal(o).contains("POLICY_RANKING_METRIC_UNSPECIFIED"))
  }

  test("failed calls, exceptions, and replies from another model version count as attempts") {
    val (failed, c1) = run(ScriptedReply.Failure("timeout"))
    assert(c1.callCount == maxCalls)
    assert(failed.audit.modelAttempts.forall(_.status == AttemptStatus.CallFailed))
    val (thrown, c2) = run(ScriptedReply.Throws("socket closed"))
    assert(c2.callCount == maxCalls)
    assert(thrown.audit.modelAttempts.forall(_.codes == Vector("CALL_FAILED")))
    val (other, c3) = run(ScriptedReply.OtherModelVersion(text(valid), "someone-else:v9"))
    assert(c3.callCount == maxCalls)
    assert(other.audit.modelAttempts.forall(_.status == AttemptStatus.ModelVersionMismatch))
    assert(other.audit.modelAttempts.head.respondedModelVersion.contains("someone-else:v9"))
    // each still falls back deterministically
    Vector(failed, thrown, other).foreach(o =>
      assert(o.asInstanceOf[PlannerOutcome.Planned].source == PlanSource.DeterministicFallback)
    )
  }

  test("a prompt over the token budget is never sent; the rules plan instead") {
    val client = ScriptedLlmClient.sequence(ScriptedReply.Text(text(valid)))
    val tiny = planner(client, "scholarchain.rag.agents.planner.max-prompt-tokens = 100")
    val o = tiny.plan("q-9", question)
    assert(client.callCount == 0)
    assert(o.audit.modelAttempts.map(_.status) == Vector(AttemptStatus.OverTokenBudget))
    assert(o.asInstanceOf[PlannerOutcome.Planned].source == PlanSource.DeterministicFallback)
  }

  test("the call metadata carries versions and bounds only") {
    val (_, client) = run(ScriptedReply.Text(text(valid)))
    val m = client.calls.head.metadata
    assert(m.promptVersion == QueryPlannerAgent.PromptVersion)
    assert(m.responseSchemaVersion == PlanProposal.SchemaVersion)
    assert(m.stage == QueryPlannerAgent.Stage)
    assert(m.maxOutputTokens == settings().planner.maxOutputTokens)
    assert(m.queryId == "q-7")
  }
}
