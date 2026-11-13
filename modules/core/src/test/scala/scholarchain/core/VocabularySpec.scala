package scholarchain.core

import org.scalatest.funsuite.AnyFunSuite
import scholarchain.core.resolution.MatchCandidateKind
import upickle.default.{read, write}

/** Frozen wire tokens of every closed vocabulary. Changing a list is a wire change. */
class VocabularySpec extends AnyFunSuite {

  private def frozen[A <: WireToken](e: WireEnum[A], tokens: Vector[String]): Unit = {
    test(s"${e.vocabularyName}: tokens are frozen") {
      assert(e.wireTokens == tokens)
    }
    test(s"${e.vocabularyName}: every member round-trips as its JSON string token") {
      import e.readWriter
      e.values.foreach { v =>
        val json = write(v)
        assert(json == "\"" + v.wire + "\"")
        assert(read[A](json) == v)
      }
    }
  }

  frozen(SourceType, Vector("DBLP", "OPENALEX", "ORCID", "CROSSREF", "SCHOLARCHAIN"))
  frozen(MatchOutcome, Vector("ACCEPTED", "REJECTED", "UNRESOLVED", "CONFLICT"))
  frozen(
    EvidenceType,
    Vector(
      "SOURCE_RECORD",
      "COAUTHOR_EDGE",
      "GRAPH_PATH",
      "METRIC",
      "COMMUNITY",
      "MATCH_DECISION",
      "TEXT_CHUNK"
    )
  )
  frozen(
    CollaborationMetric,
    Vector(
      "PUBLICATION_COUNT",
      "DISTINCT_COAUTHOR_COUNT",
      "TOTAL_COAUTHOR_OCCURRENCES",
      "AVERAGE_COAUTHORS_PER_PAPER",
      "MAXIMUM_COAUTHORS_ON_ONE_PAPER",
      "WEIGHTED_DEGREE",
      "COMPONENT_SIZE",
      "BRIDGE_SCORE",
      "CORENESS",
      "COMMUNITY_SIZE",
      "CROSS_COMMUNITY_EDGE_COUNT"
    )
  )

  test("CollaborationMetric: value kind and subject of every metric are frozen") {
    val decimal = Set("AVERAGE_COAUTHORS_PER_PAPER", "WEIGHTED_DEGREE", "BRIDGE_SCORE")
    val community = Set("COMMUNITY_SIZE", "CROSS_COMMUNITY_EDGE_COUNT")
    CollaborationMetric.values.foreach { m =>
      assert(m.integral == !decimal.contains(m.wire), m.wire)
      assert(m.communityLevel == community.contains(m.wire), m.wire)
    }
    assert(
      CollaborationMetric.communityLevel.map(_.wire) ==
        Vector("COMMUNITY_SIZE", "CROSS_COMMUNITY_EDGE_COUNT")
    )
    assert(
      CollaborationMetric.researcherLevel ++ CollaborationMetric.communityLevel ==
        CollaborationMetric.values
    )
  }
  frozen(
    QueryOperation,
    Vector(
      "RESOLVE_RESEARCHERS",
      "RANK_RESEARCHERS",
      "COLLABORATION_METRICS",
      "FIND_PATHS",
      "COMMUNITY_ANALYSIS",
      "BRIDGE_ANALYSIS",
      "SEMANTIC_CONTEXT",
      "TEMPORAL_TREND"
    )
  )
  frozen(
    QueryIntent,
    Vector(
      "RESEARCHER_RANKING",
      "MAXIMUM_TEAM_SIZE",
      "DIRECT_COAUTHORS",
      "SHORTEST_PATH",
      "COMPONENT_LOOKUP",
      "COMMUNITY_COMPARISON",
      "BRIDGE_RANKING",
      "TEMPORAL_COMPARISON",
      "TOPIC_FILTER",
      "INSTITUTION_FILTER",
      "SEMANTIC_EXPLANATION"
    )
  )
  frozen(
    VerificationStatus,
    Vector("VERIFIED", "PARTIALLY_SUPPORTED", "UNSUPPORTED", "CONFLICTING")
  )
  frozen(NameResolutionStatus, Vector("RESOLVED", "AMBIGUOUS", "ABSTAINED"))
  frozen(
    NodeType,
    Vector(
      "RESEARCHER",
      "AUTHOR_MENTION",
      "WORK",
      "VENUE",
      "INSTITUTION",
      "TOPIC",
      "TEXT_CHUNK",
      "DATASET_SNAPSHOT"
    )
  )
  frozen(
    EdgeType,
    Vector(
      "AUTHORED",
      "RESOLVES_TO",
      "COAUTHORED_WITH",
      "PUBLISHED_IN",
      "AFFILIATED_WITH",
      "HAS_TOPIC",
      "DERIVED_FROM",
      "SUPPORTED_BY"
    )
  )
  frozen(WorkIdNamespace, Vector("doi", "dblp", "openalex", "arxiv"))
  frozen(ExternalIdScheme, Vector("orcid", "openalex-author", "dblp-person"))
  frozen(MatchCandidateKind, Vector("mention", "work"))

  test("only COAUTHORED_WITH is undirected") {
    assert(EdgeType.values.filter(_.undirected) == Vector(EdgeType.CoauthoredWith))
  }

  test("an unknown token fails to decode") {
    assert(intercept[Exception](read[MatchOutcome]("\"accepted\"")).getMessage.contains("accepted"))
  }

  test("every node type names at least one known ID namespace") {
    NodeType.values.foreach { t =>
      assert(t.idNamespaces.nonEmpty && t.idNamespaces.forall(IdNamespace.all.contains), t.wire)
    }
  }
}
