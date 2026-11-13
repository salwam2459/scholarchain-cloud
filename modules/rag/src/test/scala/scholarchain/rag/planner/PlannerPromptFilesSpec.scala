package scholarchain.rag.planner

import java.nio.charset.StandardCharsets
import java.nio.file.Files

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.{CollaborationMetric, QueryIntent}
import scholarchain.rag.agents.AgentTestSupport
import scholarchain.rag.llm.{PromptTemplate, ScriptedLlmClient}

/**
 * The versioned prompt and schemas: the packaged prompt resource is byte-identical to the reviewed
 * copy under `prompts/`, and the JSON Schemas agree with the parser and the request writer.
 */
class PlannerPromptFilesSpec extends AnyFunSuite {
  import AgentTestSupport.*

  private def read(rel: String) =
    new String(Files.readAllBytes(repoRoot.resolve(rel)), StandardCharsets.UTF_8)
      .replace("\r\n", "\n")

  private val promptPath = "prompts/query-planner-prompt-v1.txt"
  private val resource = "scholarchain/rag/prompts/query-planner-prompt-v1.txt"

  test("the packaged prompt resource equals the reviewed prompt under prompts/") {
    val packaged = PromptTemplate.resourceText(resource).fold(e => fail(e), identity)
    assert(packaged.replace("\r\n", "\n") == read(promptPath))
    assert(read(promptPath).startsWith("prompt-version: " + QueryPlannerAgent.PromptVersion + "\n"))
  }

  test("the proposal schema lists exactly the parser's members, vocabularies, and version") {
    val schema = ujson.read(read("prompts/schemas/query-plan-proposal-v1.schema.json"))
    assert(schema("required").arr.map(_.str).toVector == PlanProposal.Members)
    assert(schema("properties").obj.keys.toVector.sorted == PlanProposal.Members.sorted)
    assert(schema("additionalProperties").bool == false)
    assert(schema("properties")("schemaVersion")("const").str == PlanProposal.SchemaVersion)
    assert(
      schema("properties")("intents")("items")("enum").arr.map(_.str).toVector ==
        QueryIntent.wireTokens
    )
    assert(
      schema("properties")("rankingMetric")("oneOf")(1)("enum").arr.map(_.str).toVector ==
        CollaborationMetric.researcherLevel.map(_.wire)
    )
    assert(PlanProposal.RankableMetrics == CollaborationMetric.researcherLevel)
    assert(
      schema("$defs")("window")("required").arr.map(_.str).toVector == PlanProposal.WindowMembers
    )
  }

  test("the request schema lists exactly the members the planner writes into the data section") {
    val schema = ujson.read(read("prompts/schemas/query-planner-request-v1.schema.json"))
    val data = QueryPlannerAgent.requestData("q", settings().planner)
    assert(schema("required").arr.map(_.str).toSet == data.obj.keySet.toSet)
    assert(
      schema("properties")("requestSchemaVersion")("const").str ==
        QueryPlannerAgent.RequestSchemaVersion
    )
    assert(
      schema("properties")("bounds")("required").arr.map(_.str).toSet ==
        data("bounds").obj.keySet.toSet
    )
  }

  test("the rendered prompt fills every placeholder with fixed vocabulary") {
    val p = planner(new FakePlannerModel()).render("Who are the coauthors of Ada Lovelace?")
    assert(!p.contains("{{"))
    assert(p.contains(QueryIntent.wireTokens.mkString(", ")))
    assert(p.contains(CollaborationMetric.researcherLevel.map(_.wire).mkString(", ")))
    // community-level metrics are never offered to the model as ranking metrics
    CollaborationMetric.communityLevel.foreach(m => assert(!p.contains(m.wire), m.wire))
    assert(p.contains("\"schemaVersion\": \"" + PlanProposal.SchemaVersion + "\""))
  }

  test("a prompt of another version, or one without a well-formed data section, does not load") {
    val s = settings().planner
    assert(
      QueryPlannerAgent
        .load(s.copy(promptVersion = "query-planner-prompt-v0"), new FakePlannerModel())
        .isLeft
    )
    val noData =
      "prompt-version: query-planner-prompt-v1\n{{RESPONSE_SCHEMA_VERSION}} {{INTENTS}} {{METRICS}}\n"
    assert(
      PromptTemplate
        .parse(
          "query-planner-prompt-v1",
          noData,
          Vector("{{RESPONSE_SCHEMA_VERSION}}"),
          QueryPlannerAgent.DataBegin,
          QueryPlannerAgent.DataEnd,
          QueryPlannerAgent.DataPlaceholder
        )
        .isLeft
    )
    assert(
      QueryPlannerAgent
        .load(
          s.copy(promptResource = "scholarchain/rag/prompts/missing.txt"),
          ScriptedLlmClient.sequence(
            scholarchain.rag.llm.ScriptedReply.Failure("x")
          )
        )
        .isLeft
    )
  }
}
