package scholarchain.rag.answer

import java.nio.charset.StandardCharsets
import java.nio.file.Files

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.*
import scholarchain.rag.agents.AgentTestSupport
import scholarchain.rag.llm.{PromptTemplate, ScriptedLlmClient, ScriptedReply}
import scholarchain.rag.pipeline.{ModelBehavior, PipelineFixtures}

/**
 * AnswerSynthesisAgent: versioned prompt and strict `answer-draft-v1` schema, bundle as delimited
 * untrusted data, bounded retries and token budget, deterministic abstention without a model call.
 */
class AnswerSynthesisSpec extends AnyFunSuite {
  private val s = PipelineFixtures.settings().synthesis

  private def parse(j: ujson.Value) = AnswerDraftSchema.parse(ujson.write(j), s)

  private val validClaim = ujson.Obj(
    "claimId" -> "c1",
    "text" -> "Hub Researcher has 4 distinct coauthors.",
    "evidenceIds" -> ujson.Arr("evidence:v1:" + "a" * 64),
    "assertions" -> ujson.Arr(
      ujson.Obj(
        "type" -> "METRIC",
        "targetId" -> AgentTestSupport.researcherId("hub"),
        "metric" -> "DISTINCT_COAUTHOR_COUNT",
        "window" -> "2020-2026",
        "value" -> "4"
      )
    ),
    "uncertainty" -> ujson.Null
  )

  private def draft(claims: ujson.Value*) =
    ujson.Obj("schemaVersion" -> "answer-draft-v1", "claims" -> ujson.Arr(claims*))

  test("a schema-valid draft parses and round-trips") {
    val d = parse(draft(validClaim)).fold(e => fail(e.mkString), identity)
    assert(d.claims.head.assertions.head.isInstanceOf[ClaimAssertion.Metric])
    assert(AnswerDraftSchema.parse(ujson.write(AnswerDraftSchema.toJson(d)), s) == Right(d))
  }

  test(
    "the schema has no summary or reasoning member: extra, missing, or malformed members are rejected"
  ) {
    def codes(j: ujson.Value) = parse(j).left.getOrElse(fail(s"accepted ${ujson.write(j)}"))
    val withReasoning = draft(validClaim); withReasoning("reasoning") = "step 1"
    assert(codes(withReasoning).contains(AnswerDraftSchema.UnknownMember))
    val withSummary = draft(validClaim); withSummary("summary") = "free text"
    assert(codes(withSummary).contains(AnswerDraftSchema.UnknownMember))
    val claimReasoning = ujson.read(ujson.write(validClaim)); claimReasoning("chainOfThought") = "x"
    assert(codes(draft(claimReasoning)).contains(AnswerDraftSchema.UnknownMember))
    assert(
      codes(ujson.Obj("schemaVersion" -> "answer-draft-v1"))
        .contains(AnswerDraftSchema.MissingMember)
    )
    assert(codes(draft()).contains(AnswerDraftSchema.NoClaims))
    assert(codes(draft(validClaim, validClaim)).contains(AnswerDraftSchema.DuplicateClaimId))
    val v0 = draft(validClaim); v0("schemaVersion") = "answer-draft-v0"
    assert(codes(v0).contains(AnswerDraftSchema.WrongSchemaVersion))
    def withAssertion(a: ujson.Obj) = {
      val c = ujson.read(ujson.write(validClaim)); c("assertions") = ujson.Arr(a); draft(c)
    }
    assert(
      codes(withAssertion(ujson.Obj("type" -> "CYPHER", "query" -> "MATCH (n) DELETE n")))
        .contains(AnswerDraftSchema.UnknownAssertion)
    )
    val badValue = ujson.read(ujson.write(validClaim("assertions")(0))).obj;
    badValue("value") = "4.0"
    assert(codes(withAssertion(ujson.Obj.from(badValue))).contains(AnswerDraftSchema.InvalidValue))
    val badWindow = ujson.read(ujson.write(validClaim("assertions")(0))).obj;
    badWindow("window") = "2026-2020"
    assert(
      codes(withAssertion(ujson.Obj.from(badWindow))).contains(AnswerDraftSchema.InvalidWindow)
    )
    val badId = ujson.read(ujson.write(validClaim)); badId("evidenceIds") = ujson.Arr("not-an-id")
    assert(codes(draft(badId)).contains(AnswerDraftSchema.MalformedEvidenceId))
    val longText = ujson.read(ujson.write(validClaim));
    longText("text") = "x" * (s.maxClaimChars + 1)
    assert(codes(draft(longText)).contains(AnswerDraftSchema.TextTooLong))
    assert(
      AnswerDraftSchema.parse("Sure! {\"claims\": []}", s) == Left(Vector("RESPONSE_NOT_JSON"))
    )
    assert(
      AnswerDraftSchema.parse("{\"a\":1,\"a\":2}", s) == Left(Vector("RESPONSE_DUPLICATE_MEMBER"))
    )
  }

  private def readRepo(rel: String) =
    new String(Files.readAllBytes(AgentTestSupport.repoRoot.resolve(rel)), StandardCharsets.UTF_8)
      .replace("\r\n", "\n")

  test(
    "the packaged prompt equals the reviewed prompt and the schemas match the parser and request writer"
  ) {
    val packaged = PromptTemplate
      .resourceText(s.promptResource)
      .fold(e => fail(e), identity)
      .replace("\r\n", "\n")
    assert(packaged == readRepo("prompts/answer-synthesis-prompt-v1.txt"))
    assert(packaged.startsWith("prompt-version: " + AnswerSynthesisAgent.PromptVersion + "\n"))
    val schema = ujson.read(readRepo("prompts/schemas/answer-draft-v1.schema.json"))
    assert(schema("required").arr.map(_.str).toVector == AnswerDraftSchema.Members)
    assert(schema("additionalProperties").bool == false)
    assert(
      !schema("properties").obj.contains("reasoning") && !schema("properties").obj.contains(
        "summary"
      )
    )
    assert(schema("properties")("schemaVersion")("const").str == AnswerDraftSchema.SchemaVersion)
    assert(
      schema("$defs")("claim")("required").arr.map(_.str).toVector == AnswerDraftSchema.ClaimMembers
    )
    assert(
      schema("$defs")("metric")("enum").arr.map(_.str).toVector == CollaborationMetric.wireTokens
    )
    val kinds = schema("$defs")("assertion")("oneOf").arr
      .map(a => a("properties")("type")("const").str -> a("required").arr.map(_.str).toVector.tail)
      .toVector
    assert(kinds == ClaimAssertion.Members)
    val req = ujson.read(readRepo("prompts/schemas/answer-synthesis-request-v1.schema.json"))
    val r = PipelineFixtures
      .world()
      .pipeline
      .answer("s", "q-s-0", "How many distinct coauthors does \"Hub Researcher\" have?")
    val data = AnswerSynthesisAgent.requestData(r.plan.get.plan, r.assembled.get, s)
    assert(req("required").arr.map(_.str).toSet == data.obj.keySet.toSet)
    assert(
      req("properties")("deterministic")("items")("required").arr.map(_.str).toSet == data(
        "deterministic"
      )(0).obj.keySet.toSet
    )
    assert(
      req("properties")("requestSchemaVersion")(
        "const"
      ).str == AnswerSynthesisAgent.RequestSchemaVersion
    )
    assert(
      AnswerSynthesisAgent
        .load(s.copy(promptVersion = "answer-synthesis-prompt-v0"), new FakeAnswerModel())
        .isLeft
    )
  }

  test(
    "the bundle travels only as escaped JSON inside the one data section, deterministic and semantic apart"
  ) {
    val r = PipelineFixtures
      .world()
      .pipeline
      .answer(
        "s",
        "q-s-1",
        "What publications support the collaboration between \"Hub Researcher\" and \"Ada One\"? Who are the coauthors of \"Hub Researcher\"?"
      )
    val agent = AnswerSynthesisAgent.load(s, new FakeAnswerModel()).toOption.get
    val prompt = agent.render(r.plan.get, r.assembled.get)
    // the hostile title contains a planner delimiter and an instruction: it stays data
    assert(r.assembled.get.deterministic.exists(_.item.text.exists(_.contains("</question_data>"))))
    def count(p: String) = prompt.sliding(p.length).count(_ == p)
    assert(count(AnswerSynthesisAgent.DataBegin) == 1 && count(AnswerSynthesisAgent.DataEnd) == 1)
    val data = prompt.substring(
      prompt.indexOf(AnswerSynthesisAgent.DataBegin) + AnswerSynthesisAgent.DataBegin.length,
      prompt.indexOf(AnswerSynthesisAgent.DataEnd)
    )
    assert(!data.contains("<") && !data.contains(">"))
    val json = ujson.read(data)
    assert(json("deterministic").arr.forall(_("evidenceType").str != "TEXT_CHUNK"))
    assert(
      json("semantic").arr.map(_("evidenceId").str).toSet == r.assembled.get.semantic
        .map(_.evidenceId)
        .toSet
    )
    assert(!prompt.contains("{{"))
  }

  test("malformed output is retried only within the bound, and then the answer abstains") {
    val client = new ModelBehavior.Client(ModelBehavior.AlwaysMalformed)
    val r = PipelineFixtures
      .world(client = client)
      .pipeline
      .answer("s", "q-s-2", "How many distinct coauthors does \"Ada Two\" have?")
    assert(client.calls.size == s.maxRetries + 1)
    assert(client.calls.map(_.metadata.attempt) == (1 to s.maxRetries + 1).toVector)
    assert(
      r.answer.abstained && r.answer.abstentionReasons.head == AbstentionReason.ModelNoValidDraft
    )
    assert(
      r.response.exists(x => x.claims.isEmpty && x.overallStatus == VerificationStatus.Unsupported)
    )
    // a reply stamped with another model version is refused
    val other = ScriptedLlmClient.sequence(ScriptedReply.OtherModelVersion("{}", "other-model"))
    val r2 = PipelineFixtures
      .world(client = other)
      .pipeline
      .answer("s", "q-s-3", "How many distinct coauthors does \"Ada Two\" have?")
    assert(r2.answer.abstentionReasons.contains("MODEL_VERSION_MISMATCH"))
  }

  test("a prompt over the token budget is never sent") {
    val client = new ModelBehavior.Client(ModelBehavior.Faithful)
    val w = PipelineFixtures.world(
      client = client,
      extra = "scholarchain.rag.agents.synthesis.max-prompt-tokens = 500\n"
    )
    val r =
      w.pipeline.answer("s", "q-s-4", "How many distinct coauthors does \"Hub Researcher\" have?")
    assert(client.calls.isEmpty)
    assert(r.answer.abstained && r.answer.abstentionReasons.contains("PROMPT_OVER_TOKEN_BUDGET"))
  }

  test(
    "ambiguous and unresolved names abstain without a model call and list candidates without choosing"
  ) {
    val client = new ModelBehavior.Client(ModelBehavior.Faithful)
    val r = PipelineFixtures
      .world(client = client)
      .pipeline
      .answer("s", "q-s-5", "How many distinct coauthors does \"Jie Liu\" have?")
    assert(client.calls.isEmpty)
    assert(
      r.answer.abstained && r.answer.abstentionReasons.head == AbstentionReason.IdentityAmbiguous
    )
    val claims = r.response.get.claims
    assert(claims.map(_.verificationStatus).distinct == Vector(VerificationStatus.Verified))
    Vector("jl1", "jl2")
      .map(PipelineFixtures.ref)
      .foreach(id => assert(claims.exists(_.text.contains(id))))
    assert(r.response.get.overallStatus == VerificationStatus.Unsupported)
    assert(r.audit.resolvedResearcherIds.isEmpty)
    val u = PipelineFixtures
      .world(client = client)
      .pipeline
      .answer("s", "q-s-6", "Who are the coauthors of \"Nobody Known\"?")
    assert(
      u.answer.abstained && u.answer.abstentionReasons.contains(AbstentionReason.IdentityUnresolved)
    )
    assert(client.calls.isEmpty)
  }

  test("insufficient graph evidence abstains: retrieved text never stands in for a graph fact") {
    val client = new ModelBehavior.Client(ModelBehavior.Faithful)
    val r = PipelineFixtures
      .world(client = client)
      .pipeline
      .answer("s", "q-s-7", "How many distinct coauthors did \"Hub Researcher\" have in 2010-2019?")
    assert(client.calls.isEmpty)
    assert(r.answer.abstentionReasons == Vector(AbstentionReason.InsufficientGraphEvidence))
    assert(r.assembled.get.gaps.exists(_.missing.code == "WINDOW_NOT_LOADED"))
  }

  test("the faithful fake model's draft verifies and the answer explains the measures it reports") {
    val r = PipelineFixtures
      .world()
      .pipeline
      .answer("s", "q-s-8", "Who are the bridge researchers in 2020-2026?")
    val text = r.answer.summary
    assert(!r.answer.abstained);
    {
      assert(r.verification.get.claims.forall(_.status != VerificationStatus.Unsupported))
      assert(text.contains("Bridge importance") && text.contains("BRIDGE_SCORE"))
      assert(
        text.contains(
          "Ranking basis: the stored BRIDGE_SCORE value computed by Spark; no composite score is used."
        )
      )
    }
    val b = PipelineFixtures
      .world()
      .pipeline
      .answer("s", "q-s-9", "What is the largest team size of \"Hub Researcher\"?")
    assert(b.answer.summary.contains("Team size (MAXIMUM_COAUTHORS_ON_ONE_PAPER"))
    assert(b.response.get.overallStatus == VerificationStatus.Verified)
    assert(b.response.get.promptVersions.contains(AnswerSynthesisAgent.PromptVersion))
    assert(b.response.get.modelVersions.exists(_.startsWith("fake:answer-")))
  }
}
