package scholarchain.hadoop.sources

import scholarchain.core.Orcid
import scholarchain.hadoop.TestSupport
import scholarchain.hadoop.common.SnapshotSet

/** Synthetic enrichment envelopes in the subset-file layout (every value is invented). */
object SourceFixtures {

  val snapshots: SnapshotSet = SnapshotSet(TestSupport.Snapshot, "oa-snap", "cr-snap", "orcid-snap")
  val ctx: SourceContext =
    SourceContext(TestSupport.runId(), snapshots, "hadoop.j02-source-normalize")

  /** A valid ORCID iD in the 0000-0000-0000 block with the given last base digits. */
  def orcidFor(n: Int): String = {
    val base = f"000000000000$n%03d"
    val c = Orcid.checkCharacter(base)
    s"${base.substring(0, 4)}-${base.substring(4, 8)}-${base.substring(8, 12)}-${base.substring(12, 15)}$c"
  }

  def openAlex(
      requested: String = "10.0000/synth.alpha",
      returned: Option[String] = Some("https://doi.org/10.0000/SYNTH.Alpha"),
      id: String = "https://openalex.org/W100",
      title: String = "A Synthetic Study of Multiline Titles",
      httpStatus: Int = 200,
      authors: Seq[ujson.Value] = Seq(
        ujson.Obj(
          "author_position" -> "first",
          "raw_author_name" -> "Ana Synth",
          "author" -> ujson.Obj(
            "id" -> "https://openalex.org/A1",
            "display_name" -> "Ana Synth",
            "orcid" -> s"https://orcid.org/${orcidFor(1)}"
          ),
          "institutions" -> ujson.Arr(
            ujson.Obj(
              "id" -> "https://openalex.org/I10",
              "display_name" -> "Synthetic University",
              "country_code" -> "BR"
            )
          ),
          "raw_affiliation_strings" -> ujson.Arr("Synthetic University, Nowhere")
        ),
        ujson.Obj(
          "author_position" -> "last",
          "raw_author_name" -> "Bo Example",
          "author" -> ujson.Obj(
            "id" -> "https://openalex.org/A2",
            "display_name" -> "Bo Example",
            "orcid" -> ujson.Null
          ),
          "institutions" -> ujson.Arr()
        )
      )
  ): String =
    ujson.write(
      ujson.Obj(
        "source" -> "openalex",
        "requested_doi" -> requested,
        "doi_match" -> returned.exists(_.toLowerCase.endsWith(requested)),
        "endpoint" -> s"https://api.openalex.org/works/doi:$requested",
        "http_status" -> httpStatus,
        "retrieved_at_utc" -> "2026-11-06T00:00:00Z",
        "record" -> ujson.Obj(
          "id" -> id,
          "doi" -> returned.map(ujson.Str(_)).getOrElse(ujson.Null),
          "ids" -> ujson
            .Obj("openalex" -> id, "doi" -> returned.map(ujson.Str(_)).getOrElse(ujson.Null)),
          "title" -> title,
          "display_name" -> title,
          "publication_year" -> 2020,
          "type" -> "article",
          "authorships" -> ujson.Arr.from(authors),
          "primary_location" -> ujson.Obj(
            "source" -> ujson.Obj("id" -> "https://openalex.org/S5", "display_name" -> "Synth. J.")
          ),
          "locations" -> ujson.Arr(
            ujson.Obj("landing_page_url" -> "https://arxiv.org/abs/0000.00001")
          ),
          "topics" -> ujson.Arr(
            ujson.Obj(
              "id" -> "https://openalex.org/T7",
              "display_name" -> "Synthetic Topics",
              "score" -> 0.75
            )
          ),
          "abstract_inverted_index" -> ujson.Obj(
            "synthetic" -> ujson.Arr(1),
            "A" -> ujson.Arr(0),
            "abstract." -> ujson.Arr(2)
          )
        )
      )
    )

  def crossref(
      requested: String = "10.0000/synth.alpha",
      doi: String = "10.0000/SYNTH.ALPHA",
      title: Seq[String] = Seq("A Synthetic Study of Multiline Titles"),
      year: Int = 2020,
      authors: Seq[ujson.Value] = Seq(
        ujson.Obj(
          "given" -> "Ana",
          "family" -> "Synth",
          "ORCID" -> s"http://orcid.org/${orcidFor(1)}",
          "sequence" -> "first",
          "affiliation" -> ujson.Arr(ujson.Obj("name" -> "Synthetic University"))
        ),
        ujson.Obj(
          "given" -> "Bo",
          "family" -> "Example",
          "sequence" -> "additional",
          "affiliation" -> ujson.Arr()
        )
      )
  ): String =
    ujson.write(
      ujson.Obj(
        "source" -> "crossref",
        "requested_doi" -> requested,
        "doi_match" -> (doi.toLowerCase == requested),
        "endpoint" -> s"https://api.crossref.org/works/$requested",
        "http_status" -> 200,
        "retrieved_at_utc" -> "2026-11-06T00:00:00Z",
        "record" -> ujson.Obj(
          "DOI" -> doi,
          "title" -> ujson.Arr.from(title.map(ujson.Str(_))),
          "container-title" -> ujson.Arr("Synthetic Journal"),
          "ISSN" -> ujson.Arr("0000-000x"),
          "issued" -> ujson.Obj("date-parts" -> ujson.Arr(ujson.Arr(year, 3))),
          "author" -> ujson.Arr.from(authors),
          "type" -> "journal-article",
          "abstract" -> "<jats:p>A synthetic <jats:italic>abstract</jats:italic>.</jats:p>"
        )
      )
    )

  def orcid(requested: String = orcidFor(1), recordOrcid: String = orcidFor(1)): String =
    ujson.write(
      ujson.Obj(
        "source" -> "orcid-public-api",
        "requested_orcid" -> requested,
        "endpoint" -> s"https://pub.orcid.org/v3.0/$requested/record",
        "http_status" -> 200,
        "retrieved_at_utc" -> "2026-11-06T00:00:00Z",
        "privacy" -> "minimized",
        "record" -> ujson.Obj(
          "orcid" -> recordOrcid,
          "given_names" -> "Ana",
          "family_name" -> "Synth",
          "credit_name" -> ujson.Null,
          "last_modified" -> "2024-01-01T00:00:00Z",
          "employments" -> ujson.Arr(
            ujson.Obj(
              "organization_name" -> "Synthetic University",
              "disambiguation_source" -> "ROR",
              "disambiguated_organization_id" -> "https://ror.org/00synth00",
              "start_year" -> 2019,
              "end_year" -> ujson.Null
            ),
            ujson.Obj(
              "organization_name" -> "Example Lab",
              "disambiguation_source" -> ujson.Null,
              "disambiguated_organization_id" -> ujson.Null
            )
          ),
          "works" -> ujson.Arr(
            ujson.Obj(
              "title" -> "W1",
              "external_ids" -> ujson.Arr(
                ujson
                  .Obj("type" -> "doi", "relationship" -> "self", "value" -> "10.0000/SYNTH.ALPHA")
              )
            ),
            ujson.Obj(
              "title" -> "W2",
              "external_ids" -> ujson.Arr(
                ujson.Obj("type" -> "doi", "relationship" -> "part-of", "value" -> "10.0000/book")
              )
            ),
            ujson.Obj(
              "title" -> "W3",
              "external_ids" -> ujson.Arr(
                ujson.Obj("type" -> "doi", "relationship" -> "self", "value" -> "not-a-doi")
              )
            )
          )
        )
      )
    )

  val doiRequestHeader = "doi\tdblp_key\trecord_type\tyear\tn_authors"
  def doiRequest(
      doi: String = "10.0000/synth.alpha",
      key: String = "journals/synth/Alpha20"
  ): String =
    s"$doi\t$key\tarticle\t2020\t3"
}
