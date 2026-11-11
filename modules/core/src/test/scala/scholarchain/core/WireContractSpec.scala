package scholarchain.core

import scala.collection.mutable

import org.scalatest.funsuite.AnyFunSuite
import upickle.default.ReadWriter

/**
 * Frozen JSON wire examples, one or more per record type. Each example is the exact byte-for-byte
 * wire form of a representative record, so renaming, removing, adding, or reordering any field of
 * any record fails a test. A change to any of these strings is a wire change: bump the record's
 * schema version in SchemaVersions and add a new frozen example instead of editing an old one.
 *
 * IDs are written out literally, never computed: readable IDs by hand, hashed IDs from the
 * `printf ... | sha256sum` oracles (see StableIdSpec). Map-valued fields are written with keys in
 * ascending order on both Scala builds.
 */
class WireContractSpec extends AnyFunSuite {

  private val Work = "work:v1:doi:10.0000/synthetic.work.1"
  private val Run = "run:v1:1440bea4e58c96eabba4fdba8c46c870cdaef9ee5db35d8d3359f9f08426717c"
  private val M1 = "mention:v1:b13905a5eee298ecd519b1a69fd0d379f02c2ff160351f5e013b5183db383f40"
  private val M2 = "mention:v1:81682bbf9a85583abba20313f0d67472965d4c4f535a1c9e61e28d452f4b4422"
  // printf 'mention\x1fv1\x1fDBLP\x1fsynthetic/conf/Example1\x1f3' | sha256sum (Phase 4 oracle)
  private val M3 = "mention:v1:7ebeaf98130f2d77864f4ae07c2f286894652ceb540280a453066217e8fa5bb5"
  private val A = "researcher:v1:orcid:0000-0000-0000-001X"
  private val B = "researcher:v1:orcid:0000-0000-0000-0028"
  private val Venue = "venue:v1:9f2d7f76aeff876c9f20615f7a5df79b3bc73561fb14d9a95942b68185189dad"
  private val Inst =
    "institution:v1:9abc599cfcb74ed8a96880be2a65e759ba9c4f44823601b22a4588dcea7f13fd"
  private val Topic = "topic:v1:a7ccca856f0faaedb6e1b1aceb0b7ffbd6c36c641498091204aa13bdb31dddb4"
  private val Edge =
    "coauthor-edge:v1:e8f9caafeffa202ab45c4e46d71aefb7ca2f4c34b8c77bfdf585a0d846518ec4"
  private val GEdge =
    "graph-edge:v1:b38fc5863171abee4fcf6835f19f509db56c9ab6cf8ad10d74e24ef676ed635f"
  private val Md =
    "match-decision:v1:adb44b0713f0e94aafead90469520d32aae1c6dad88bd7595ea2f5e163ed318f"
  private val Chunk = "chunk:v1:088ab55f86ba338f6cc7c17242471703f938bc60bd59944665f238d5317b3b51"
  private val EvText =
    "evidence:v1:4020f92b315ebadc4f5e5d2ffa017c66cbb8a23d4f6383c4855b6f3083400873"
  private val EvMetric =
    "evidence:v1:ef167d8e320c89ffd6e310493c4ed3c83c03a29c2d0c35553882369488c9c7d5"
  private val EvSource =
    "evidence:v1:08cffea8b38ef74070af884f47acce56999df2ecf62751449d1416b3a741e1a5"
  private val Bundle =
    "evidence-bundle:v1:cbde7a10c4e717148a2bb2f20394b7fde3224ed7dfbce75a9cfbc1c21fd0a54b"
  private val TextHash = "sha256:6778ec8c1d707ebe19e49d2dd60c679293691ba6358387044dd1409dce91d0be"
  private val InDigest = "sha256:a40299a37ab73d8bcc5ef0a74cbc1543781934becf82f8498abe4fe8a10734cf"
  private val CfgDigest = "sha256:c4469f28d3595855356f45e46aafff83e9326e257c94d5aab758cf25d8c40469"
  private val Fingerprint =
    "sha256:e9c64e461c5422d950fed0d627bc1ea7d175d384bcd3ffebfcc6a83f8d1f989c"
  private val Nonce = "6f1c2a9e4b7d3c5a8e0f1b2d3c4a5e6f"

  private def prov(producer: String, policy: String = "null"): String =
    """{"schemaVersion":"provenance-v1","sourceDataset":"DBLP",""" +
      """"sourceRecordId":"synthetic/conf/Example1","snapshot":"2026-10-31",""" +
      s""""runId":"$Run","producer":"$producer","policyVersion":$policy,""" +
      """"derivedFrom":[]}"""

  private def derivedProv(producer: String): String =
    """{"schemaVersion":"provenance-v1","sourceDataset":"SCHOLARCHAIN",""" +
      s""""sourceRecordId":"$Work","snapshot":"2026-10-31","runId":"$Run",""" +
      s""""producer":"$producer","policyVersion":"coauthor-policy-1",""" +
      s""""derivedFrom":["$Work"]}"""

  private val ErPolicyJson = "\"er-policy-1\""

  private val Window = "{\"startYear\":2015,\"endYear\":2026}"

  val frozenProvenance: String = prov("hadoop.parse-dblp")

  val frozenMention1: String =
    s"""{"schemaVersion":"author-mention-v1","mentionId":"$M1","workId":"$Work",""" +
      """"source":"DBLP","sourceRecordId":"synthetic/conf/Example1","position":1,""" +
      """"rawName":"Ada Example","normalizedName":"ada example","orcid":"0000-0000-0000-001X",""" +
      s""""sourcePersonKey":null,"provenance":${prov("hadoop.parse-dblp")}}"""

  val frozenMention2: String =
    s"""{"schemaVersion":"author-mention-v1","mentionId":"$M2","workId":"$Work",""" +
      """"source":"DBLP","sourceRecordId":"synthetic/conf/Example1","position":2,""" +
      """"rawName":"Bo Sample","normalizedName":"bo sample","orcid":null,""" +
      s""""sourcePersonKey":"synthetic/person2","provenance":${prov("hadoop.parse-dblp")}}"""

  val frozenWork: String =
    s"""{"schemaVersion":"work-record-v1","workId":"$Work","workIdNamespace":"doi",""" +
      """"workIdSource":"10.0000/synthetic.work.1","source":"DBLP",""" +
      """"sourceRecordId":"synthetic/conf/Example1","title":"A Synthetic Study of Coauthorship",""" +
      """"normalizedTitle":"a synthetic study of coauthorship","year":2020,""" +
      s""""venueId":"$Venue","doi":"10.0000/synthetic.work.1","arxivId":null,""" +
      s""""authors":[$frozenMention1,$frozenMention2],""" +
      s""""abstractTextRef":null,"provenance":${prov("hadoop.parse-dblp")}}"""

  val frozenCanonicalResearcher: String =
    s"""{"schemaVersion":"canonical-researcher-v1","researcherId":"$A",""" +
      """"idBasis":{"scheme":"orcid","value":"0000-0000-0000-001X"},"identityAnchor":null,""" +
      """"identityPolicyVersion":"er-policy-1","displayName":"Ada Example",""" +
      """"externalIds":[{"scheme":"orcid","value":"0000-0000-0000-001X"}],""" +
      s""""mentionIds":["$M1"],"confidence":0.97,""" +
      s""""provenance":${prov("entity-resolution.resolve", ErPolicyJson)}}"""

  val frozenAuthorship: String =
    s"""{"schemaVersion":"authorship-v1","workId":"$Work","researcherId":"$A",""" +
      s""""mentionId":"$M1","authorPosition":1,"year":2020,"matchConfidence":0.97,""" +
      s""""matchDecisionId":"$Md","provenance":${prov(
          "entity-resolution.resolve",
          ErPolicyJson
        )}}"""

  val frozenTeam: String =
    s"""{"schemaVersion":"publication-team-v1","workId":"$Work","year":2020,""" +
      s""""memberResearcherIds":["$A","$B"],"authorCount":2,""" +
      s""""provenance":${prov("hadoop.team-extraction")}}"""

  val frozenPair: String =
    s"""{"schemaVersion":"coauthor-pair-candidate-v1","researcherA":"$A","researcherB":"$B",""" +
      s""""workId":"$Work","year":2020,"positionA":1,"positionB":2,"teamSize":2,""" +
      s""""provenance":${prov("hadoop.pair-expansion")}}"""

  val frozenEdge: String =
    s"""{"schemaVersion":"coauthor-edge-v1","edgeId":"$Edge","researcherA":"$A",""" +
      s""""researcherB":"$B","window":$Window,"policyVersion":"coauthor-policy-1",""" +
      """"jointPublicationCount":1,"firstCollaborationYear":2020,"lastCollaborationYear":2020,""" +
      s""""representativeWorkIds":["$Work"],"provenance":${derivedProv("spark.coauthor-graph")}}"""

  val frozenMetrics: String =
    s"""{"schemaVersion":"researcher-metrics-v1","researcherId":"$A","window":$Window,""" +
      """"metricVersion":"metrics-1","publicationCount":4,"distinctCoauthorCount":3,""" +
      """"totalCoauthorOccurrences":6,"averageCoauthorsPerPaper":1.5,""" +
      """"maximumCoauthorsOnOnePaper":2,"weightedDegree":6,"componentId":"cc-1",""" +
      """"componentSize":3,"communityId":"community-1","bridgeMeasure":"approximateBetweenness",""" +
      s""""bridgeScore":0.25,"coreness":2,"provenance":${derivedProv("spark.metrics")}}"""

  val frozenVenue: String =
    s"""{"schemaVersion":"venue-v1","venueId":"$Venue","sourceNamespace":"dblp-venue",""" +
      """"sourceKey":"synthetic/conf","name":"Synthetic Conference",""" +
      s""""provenance":${prov("hadoop.parse-dblp")}}"""

  val frozenInstitution: String =
    s"""{"schemaVersion":"institution-v1","institutionId":"$Inst",""" +
      """"sourceNamespace":"synthetic-institution","sourceKey":"inst-1",""" +
      """"name":"Synthetic Institute","countryCode":"ZZ",""" +
      s""""provenance":${prov("hadoop.parse-dblp")}}"""

  val frozenTopic: String =
    s"""{"schemaVersion":"topic-v1","topicId":"$Topic","sourceNamespace":"synthetic-topic",""" +
      """"sourceKey":"topic-1","label":"distributed systems",""" +
      s""""provenance":${prov("hadoop.parse-dblp")}}"""

  /** Five feature entries: a hash map on both builds, written in ascending key order. */
  val frozenMatchDecision: String =
    s"""{"schemaVersion":"match-decision-v1","decisionId":"$Md","sourceId":"$M1",""" +
      s""""targetId":"$A","features":{"affiliationMatch":0,"coauthorOverlap":0.25,""" +
      """"nameSimilarity":0.92,"orcidExact":1,"venueOverlap":0.5},""" +
      """"rulesFired":["EXACT_ORCID"],"decision":"ACCEPTED","confidence":0.97,""" +
      """"reasonCodes":["ORCID_MATCH"],"policyVersion":"er-policy-1","modelVersion":null,""" +
      s""""promptVersion":null,"decidedAt":"2026-10-31T12:00:00Z","runId":"$Run",""" +
      s""""provenance":${prov("entity-resolution.resolve", ErPolicyJson)}}"""

  val frozenGraphNode: String =
    s"""{"schemaVersion":"graph-node-v1","nodeId":"$A","nodeType":"RESEARCHER",""" +
      """"label":"Ada Example","properties":{"displayName":"Ada Example"},""" +
      s""""provenance":${derivedProv("storage.neptune-loader")}}"""

  val frozenGraphEdge: String =
    s"""{"schemaVersion":"graph-edge-v1","edgeId":"$GEdge","edgeType":"COAUTHORED_WITH",""" +
      s""""fromId":"$A","toId":"$B","policyVersion":"coauthor-policy-1",""" +
      s""""sourceEvidence":"$Edge","properties":{"firstCollaborationYear":"2020",""" +
      """"jointPublicationCount":"1","lastCollaborationYear":"2020","window":"2015-2026"},""" +
      s""""provenance":${derivedProv("storage.neptune-loader")}}"""

  val frozenTextEvidence: String =
    s"""{"schemaVersion":"evidence-item-v1","evidenceId":"$EvText","evidenceType":"TEXT_CHUNK",""" +
      s""""targetId":"$Chunk","workId":"$Work","sourceUri":"urn:scholarchain:synthetic:chunk:1",""" +
      s""""chunkId":"$Chunk","graphPath":null,"metric":null,"window":null,"communityId":null,""" +
      s""""score":0.842,"text":"A bounded supporting excerpt.","textHash":"$TextHash",""" +
      s""""provenance":${prov("rag.semantic-context")}}"""

  val frozenMetricEvidence: String =
    s"""{"schemaVersion":"evidence-item-v1","evidenceId":"$EvMetric","evidenceType":"METRIC",""" +
      s""""targetId":"$A","workId":null,"sourceUri":"urn:scholarchain:synthetic:metrics:1",""" +
      """"chunkId":null,"graphPath":null,"metric":"DISTINCT_COAUTHOR_COUNT",""" +
      s""""window":$Window,"communityId":null,"score":1,"text":null,"textHash":null,""" +
      s""""provenance":${derivedProv("rag.collaboration-metrics")}}"""

  val frozenSourceEvidence: String =
    s"""{"schemaVersion":"evidence-item-v1","evidenceId":"$EvSource",""" +
      s""""evidenceType":"SOURCE_RECORD","targetId":"$Work","workId":"$Work",""" +
      """"sourceUri":"urn:scholarchain:synthetic:dblp:1","chunkId":null,"graphPath":null,""" +
      """"metric":null,"window":null,"communityId":null,"score":1,"text":null,""" +
      s""""textHash":null,"provenance":${prov("rag.source-records")}}"""

  val frozenBundle: String =
    s"""{"schemaVersion":"evidence-bundle-v1","bundleId":"$Bundle","queryId":"qry-synthetic-1",""" +
      s""""items":[$frozenTextEvidence,$frozenMetricEvidence],"truncated":false,""" +
      s""""provenance":${derivedProv("rag.evidence-builder")}}"""

  val frozenQueryPlan: String =
    """{"schemaVersion":"query-plan-v1","queryId":"qry-synthetic-1",""" +
      """"question":"Which researchers have the most distinct coauthors since 2015?",""" +
      """"operations":["RANK_RESEARCHERS","COLLABORATION_METRICS"],"researcherNames":[],""" +
      s""""window":$Window,"topics":["distributed systems"],""" +
      """"rankingMetric":"DISTINCT_COAUTHOR_COUNT","limits":{"graphLimit":100,""" +
      """"vectorLimit":30,"maxPathDepth":6,"maxEvidenceItems":50},"plannerVersion":"planner-1"}"""

  val frozenClaim: String =
    """{"schemaVersion":"answer-claim-v1","claimId":"claim-1",""" +
      """"text":"The researcher has 3 distinct coauthors in the 2015 to 2026 window.",""" +
      s""""evidenceIds":["$EvMetric"],"verificationStatus":"VERIFIED",""" +
      """"uncertainty":"Depends on the identity-resolution policy and dataset snapshots."}"""

  val frozenAnswer: String =
    """{"schemaVersion":"answer-response-v1","queryId":"qry-synthetic-1",""" +
      """"summary":"One researcher ranked by distinct coauthors.",""" +
      s""""claims":[$frozenClaim],"evidenceBundleId":"$Bundle","overallStatus":"VERIFIED",""" +
      """"promptVersions":["synthesis-prompt-1"],"modelVersions":["model-placeholder"]}"""

  val frozenRunManifest: String =
    s"""{"schemaVersion":"run-manifest-v1","runId":"$Run","attemptNonce":"$Nonce",""" +
      s""""inputFingerprint":"$Fingerprint","stage":"hadoop.parse-dblp",""" +
      s""""codeVersion":"code-0.1.0","inputManifestDigest":"$InDigest",""" +
      s""""configDigest":"$CfgDigest","startedAt":"2026-10-31T11:00:00Z",""" +
      """"provenance":{"schemaVersion":"provenance-v1","sourceDataset":"SCHOLARCHAIN",""" +
      s""""sourceRecordId":"$InDigest","snapshot":"2026-10-31","runId":"$Run",""" +
      """"producer":"hadoop.parse-dblp","policyVersion":null,"derivedFrom":[]}}"""

  // ---- Phase 4 mention-level records

  /** Members in source author order (positions 1, 2, 3), which is not sorted order. */
  val frozenMentionTeam: String =
    s"""{"schemaVersion":"mention-publication-team-v1","workId":"$Work","source":"DBLP",""" +
      """"sourceRecordId":"synthetic/conf/Example1","year":2020,""" +
      s""""memberMentionIds":["$M1","$M2","$M3"],""" +
      s""""provenance":${prov("hadoop.publication-team")}}"""

  val frozenMentionTeamNoYear: String =
    s"""{"schemaVersion":"mention-publication-team-v1","workId":"$Work","source":"DBLP",""" +
      """"sourceRecordId":"synthetic/conf/Example1","year":null,""" +
      s""""memberMentionIds":["$M1","$M2","$M3"],""" +
      s""""provenance":${prov("hadoop.publication-team")}}"""

  val frozenAuthorPaper: String =
    s"""{"schemaVersion":"author-paper-v1","mentionId":"$M2","workId":"$Work",""" +
      """"source":"DBLP","sourceRecordId":"synthetic/conf/Example1","authorPosition":2,""" +
      s""""year":2020,"provenance":${prov("hadoop.publication-team")}}"""

  /** M3 (7ebe...) sorts before M1 (b139...), so A is the author at position 3. */
  val frozenMentionPair: String =
    s"""{"schemaVersion":"mention-pair-candidate-v1","mentionA":"$M3","mentionB":"$M1",""" +
      s""""workId":"$Work","source":"DBLP","sourceRecordId":"synthetic/conf/Example1",""" +
      """"year":2020,"positionA":3,"positionB":1,"teamSize":3,""" +
      s""""provenance":${prov("hadoop.pair-expansion")}}"""

  val frozenMentionPairNoYear: String =
    s"""{"schemaVersion":"mention-pair-candidate-v1","mentionA":"$M3","mentionB":"$M1",""" +
      s""""workId":"$Work","source":"DBLP","sourceRecordId":"synthetic/conf/Example1",""" +
      """"year":null,"positionA":3,"positionB":1,"teamSize":3,""" +
      s""""provenance":${prov("hadoop.pair-expansion")}}"""

  // ---- Phase 5 entity-resolution inputs (same wire shape as the Phase 4 Hadoop stand-ins)

  // printf 'mention\x1fv1\x1fOPENALEX\x1fW0000000001\x1f1' | sha256sum
  private val MOa = "mention:v1:94bcb5a43d6c75a435244157162d1bca8bdb1c8ae6c0ee770990f05456e7baa4"
  private val OaWork = "work:v1:openalex:W0000000001"

  private def candidateProv(key: String, from: String): String =
    """{"schemaVersion":"provenance-v1","sourceDataset":"SCHOLARCHAIN",""" +
      s""""sourceRecordId":"$key","snapshot":"2026-10-31","runId":"$Run",""" +
      """"producer":"hadoop.j06-candidate-join","policyVersion":"candidate-features-1",""" +
      s""""derivedFrom":$from}"""

  /** Features are `[name, value]` arrays sorted by name; whole doubles are written as integers. */
  val frozenMentionCandidate: String =
    s"""{"schemaVersion":"hadoop-match-candidate-v1","candidateKey":"$MOa|$M1",""" +
      s""""kind":"mention","entityA":"$MOa","entityB":"$M1","sourceA":"OPENALEX",""" +
      s""""sourceB":"DBLP","workA":"$OaWork","workB":"$Work",""" +
      """"blockKeys":["M0|example|a","M1|example|a|y2020"],""" +
      """"features":[["blockCount",2],["nameExact",1],["nameJaroWinkler",0.987654],""" +
      """["yearGap",-1]],"featureVersion":"candidate-features-1",""" +
      s""""provenance":${candidateProv(s"$MOa|$M1", s"""["$MOa","$M1"]""")}}"""

  val frozenWorkCandidate: String =
    s"""{"schemaVersion":"hadoop-match-candidate-v1","candidateKey":"$Work|$OaWork",""" +
      s""""kind":"work","entityA":"$Work","entityB":"$OaWork","sourceA":"DBLP",""" +
      s""""sourceB":"OPENALEX","workA":"$Work","workB":"$OaWork",""" +
      """"blockKeys":["W0|synthetic|work"],""" +
      """"features":[["doiBothKnown",0],["titleExact",1]],"featureVersion":"candidate-features-1",""" +
      s""""provenance":${candidateProv(s"$Work|$OaWork", s"""["$Work","$OaWork"]""")}}"""

  private val orcidProv: String =
    """{"schemaVersion":"provenance-v1","sourceDataset":"ORCID",""" +
      s""""sourceRecordId":"0000-0000-0000-001X","snapshot":"2026-10-31","runId":"$Run",""" +
      """"producer":"hadoop.j02-source-normalize","policyVersion":"source-normalization-1",""" +
      """"derivedFrom":[]}"""

  val frozenOrcidProfile: String =
    s"""{"schemaVersion":"orcid-profile-v1","orcid":"0000-0000-0000-001X","researcherId":"$A",""" +
      """"givenNames":"Ada","familyName":"Example","creditName":null,""" +
      s""""normalizedName":"ada example","employments":[{"institutionId":"$Inst",""" +
      """"organizationName":"Synthetic Institute","rorId":null,"startYear":2015,""" +
      """"endYear":null}],"workDois":["10.0000/synthetic.work.1"],"workCount":2,""" +
      """"lastModified":"2026-10-01T00:00:00Z","retrievedAtUtc":null,""" +
      s""""provenance":$orcidProv}"""

  /** Record types that have at least one frozen example. */
  private val covered = mutable.LinkedHashSet.empty[String]

  private def frozen[A](recordType: String, label: String, record: A, json: String)(implicit
      rw: ReadWriter[A],
      v: Validator[A]
  ): Unit = {
    covered += recordType
    test(s"$recordType ($label): encodes to the frozen wire example") {
      assert(Wire.encode(record) == json)
    }
    test(s"$recordType ($label): the frozen wire example decodes to the record and validates") {
      assert(Wire.decode[A](json) == Right(record))
    }
  }

  frozen("Provenance", "source", Fixtures.provenance, frozenProvenance)
  frozen("AuthorMention", "with ORCID", Fixtures.mention1, frozenMention1)
  frozen("AuthorMention", "with source person key", Fixtures.mention2, frozenMention2)
  frozen("WorkRecord", "with AuthorMentions", Fixtures.work, frozenWork)
  frozen(
    "CanonicalResearcher",
    "ORCID basis",
    Fixtures.canonicalResearcher,
    frozenCanonicalResearcher
  )
  frozen("AuthorshipRecord", "resolved", Fixtures.authorship, frozenAuthorship)
  frozen("PublicationTeam", "two members", Fixtures.team, frozenTeam)
  frozen("CoauthorPairCandidate", "canonical", Fixtures.pairCandidate, frozenPair)
  frozen("CoauthorEdge", "one window", Fixtures.coauthorEdge, frozenEdge)
  frozen("ResearcherMetrics", "one window", Fixtures.metrics, frozenMetrics)
  frozen("Venue", "dblp venue", Fixtures.venue, frozenVenue)
  frozen("Institution", "with country", Fixtures.institution, frozenInstitution)
  frozen("Topic", "label", Fixtures.topic, frozenTopic)
  frozen("MatchDecision", "five features", Fixtures.matchDecision, frozenMatchDecision)
  frozen("GraphNode", "researcher", Fixtures.graphNode, frozenGraphNode)
  frozen("GraphEdge", "COAUTHORED_WITH", Fixtures.graphEdge, frozenGraphEdge)
  frozen("EvidenceItem", "TEXT_CHUNK", Fixtures.textEvidence, frozenTextEvidence)
  frozen("EvidenceItem", "METRIC", Fixtures.metricEvidence, frozenMetricEvidence)
  frozen("EvidenceItem", "SOURCE_RECORD", Fixtures.dblpSourceEvidence, frozenSourceEvidence)
  frozen("EvidenceBundle", "two items", Fixtures.bundle, frozenBundle)
  frozen("QueryPlan", "ranking", Fixtures.queryPlan, frozenQueryPlan)
  frozen("AnswerClaim", "verified", Fixtures.claim, frozenClaim)
  frozen("AnswerResponse", "one claim", Fixtures.answer, frozenAnswer)
  frozen("RunManifest", "first attempt", Fixtures.runManifest, frozenRunManifest)
  frozen(
    "MentionPublicationTeam",
    "three mentions in author order",
    Fixtures.mentionTeam,
    frozenMentionTeam
  )
  frozen(
    "MentionPublicationTeam",
    "no year",
    Fixtures.mentionTeam.copy(year = None),
    frozenMentionTeamNoYear
  )
  frozen("AuthorPaperRecord", "second author", Fixtures.authorPaper, frozenAuthorPaper)
  frozen("MentionPairCandidate", "year present", Fixtures.mentionPair, frozenMentionPair)
  frozen(
    "MentionPairCandidate",
    "year absent",
    Fixtures.mentionPair.copy(year = None),
    frozenMentionPairNoYear
  )

  frozen("MatchCandidate", "cross-source mentions", Fixtures.matchCandidate, frozenMentionCandidate)
  frozen("MatchCandidate", "works", Fixtures.workCandidate, frozenWorkCandidate)
  frozen("OrcidProfile", "one employment", Fixtures.orcidProfile, frozenOrcidProfile)

  // Phase 7 Spark run descriptors: the frozen examples are the checked-in Spark-format resources
  // (spark-manifests/*.json), compacted with Spark's key order.
  frozen(
    "LoadManifest",
    "v1 s3-vectors, Spark format",
    SparkManifestFixtures.loadManifest,
    SparkManifestFixtures.compact(SparkManifestFixtures.VectorsV1)
  )
  frozen(
    "LoadManifest",
    "v2 s3-vectors, Spark format (real run, trimmed)",
    SparkManifestFixtures.loadManifestV2,
    SparkManifestFixtures.compact(SparkManifestFixtures.VectorsV2)
  )
  frozen(
    "ReproductionManifest",
    "Spark format",
    SparkManifestFixtures.reproductionManifest,
    SparkManifestFixtures.compact(SparkManifestFixtures.ReproductionFile)
  )

  test("the frozen Phase 5 IDs match the fixture IDs") {
    assert(Fixtures.openAlexMentionId == MOa)
    assert(Fixtures.openAlexWorkId == OaWork)
  }

  test("the frozen mention IDs match the fixture mention IDs") {
    assert(Fixtures.mention1.mentionId == M1)
    assert(Fixtures.mention2.mentionId == M2)
    assert(Fixtures.mentionId3 == M3)
  }

  test("every record type in SchemaVersions has a frozen wire example") {
    assert(covered.toSet == SchemaVersions.all.map(_.recordType).toSet)
  }

  test("map keys are written in ascending order regardless of insertion order or map size") {
    val keys = (1 to 40).map(i => f"k$i%02d").toVector
    val shuffled = keys.reverse.zipWithIndex.map { case (k, i) => k -> s"v$i" }.toMap
    val json = Wire.encode(Fixtures.graphNode.copy(properties = shuffled))
    assert(ujson.read(json)("properties").obj.keys.toVector == keys)
    val features = keys.map(k => k -> 0.5).reverse.toMap
    val md = Wire.encode(Fixtures.matchDecision.copy(features = features))
    assert(ujson.read(md)("features").obj.keys.toVector == keys)
  }

  test("map keys read in any order and re-encode in ascending order") {
    val unsorted = frozenMatchDecision.replace(
      "{\"affiliationMatch\":0,\"coauthorOverlap\":0.25,\"nameSimilarity\":0.92," +
        "\"orcidExact\":1,\"venueOverlap\":0.5}",
      "{\"venueOverlap\":0.5,\"orcidExact\":1,\"nameSimilarity\":0.92," +
        "\"coauthorOverlap\":0.25,\"affiliationMatch\":0}"
    )
    assert(unsorted != frozenMatchDecision)
    val decoded = Wire.decode[MatchDecision](unsorted)
    assert(decoded == Right(Fixtures.matchDecision))
    assert(decoded.map(Wire.encode(_)) == Right(frozenMatchDecision))
  }

  test("unknown JSON keys are ignored on read (forward-compatible readers)") {
    val withExtra = frozenPair.replaceFirst("\\{", "{\"futureField\":1,")
    assert(Wire.decode[CoauthorPairCandidate](withExtra) == Right(Fixtures.pairCandidate))
  }

  test("an absent optional key is a decode failure (writers always emit null)") {
    val noUncertainty = frozenClaim.replace(
      ",\"uncertainty\":\"Depends on the identity-resolution " +
        "policy and dataset snapshots.\"",
      ""
    )
    val result = Wire.decode[AnswerClaim](noUncertainty)
    assert(result.left.toOption.exists(_.exists(_.code == ValidationCode.DecodeFailure)))
  }

  test("an unknown vocabulary token is a decode failure") {
    val bad = frozenMatchDecision.replace("\"ACCEPTED\"", "\"MAYBE\"")
    val result = Wire.decode[MatchDecision](bad)
    assert(result.left.toOption.exists(_.exists(_.code == ValidationCode.DecodeFailure)))
  }
}
