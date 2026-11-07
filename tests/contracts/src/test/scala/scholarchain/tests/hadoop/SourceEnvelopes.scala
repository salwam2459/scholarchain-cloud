package scholarchain.tests.hadoop

import scholarchain.core.Orcid
import scholarchain.hadoop.common.SnapshotSet
import scholarchain.hadoop.sources.{SourceContext, SourceOutcome}

/**
 * Synthetic enrichment envelopes in the J02 subset-file layout (`requested_doi` or
 * `requested_orcid`, `http_status`, `record`), built field by field so tests can drop or corrupt
 * any one field. Every value is invented.
 */
object SourceEnvelopes {

  val snapshots: SnapshotSet =
    SnapshotSet(AdversarialSupport.Snapshot, "oa-adv", "cr-adv", "orcid-adv")

  val ctx: SourceContext =
    SourceContext(AdversarialSupport.runId, snapshots, "hadoop.j02-source-normalize")

  /** A valid ORCID iD with the given last base digits (check character computed by core). */
  def orcidFor(n: Int): String = {
    val base = f"000000000000$n%03d"
    val c = Orcid.checkCharacter(base)
    s"${base.substring(0, 4)}-${base.substring(4, 8)}-${base.substring(8, 12)}-${base.substring(12, 15)}$c"
  }

  /** An ORCID iD whose check character is X (so the lowercase-x spelling can be tested). */
  lazy val orcidWithX: String =
    (0 to 999).map(orcidFor).find(_.endsWith("X")).getOrElse(sys.error("no X check digit found"))

  def openAlexAuthor(name: ujson.Value, id: ujson.Value = "https://openalex.org/A1"): ujson.Obj =
    ujson.Obj(
      "raw_author_name" -> name,
      "author" -> ujson.Obj("id" -> id, "display_name" -> name, "orcid" -> ujson.Null),
      "institutions" -> ujson.Arr()
    )

  def openAlexRecord(
      id: ujson.Value = "https://openalex.org/W100",
      doi: ujson.Value = "https://doi.org/10.0000/adv.alpha",
      title: ujson.Value = "Adversarial Alpha",
      year: ujson.Value = 2020,
      authorships: ujson.Value = ujson.Arr(openAlexAuthor("Ana Synth"))
  ): ujson.Obj =
    ujson.Obj(
      "id" -> id,
      "doi" -> doi,
      "title" -> title,
      "display_name" -> title,
      "publication_year" -> year,
      "authorships" -> authorships
    )

  def doiEnvelope(
      requested: Option[ujson.Value] = Some("10.0000/adv.alpha"),
      status: ujson.Value = 200,
      record: Option[ujson.Value] = Some(openAlexRecord())
  ): String = {
    val o = ujson.Obj("retrieved_at_utc" -> "2026-11-06T00:00:00Z", "http_status" -> status)
    requested.foreach(r => o("requested_doi") = r)
    record.foreach(r => o("record") = r)
    ujson.write(o)
  }

  def crossrefRecord(
      doi: ujson.Value = "10.0000/ADV.ALPHA",
      title: ujson.Value = ujson.Arr("Adversarial Alpha"),
      issued: Option[ujson.Value] = Some(ujson.Obj("date-parts" -> ujson.Arr(ujson.Arr(2020, 1)))),
      authors: ujson.Value = ujson.Arr(ujson.Obj("given" -> "Ana", "family" -> "Synth"))
  ): ujson.Obj = {
    val o = ujson.Obj("DOI" -> doi, "title" -> title, "author" -> authors)
    issued.foreach(i => o("issued") = i)
    o
  }

  def orcidEnvelope(
      requested: Option[ujson.Value] = Some(orcidFor(1)),
      status: ujson.Value = 200,
      recordOrcid: Option[ujson.Value] = Some(orcidFor(1))
  ): String = {
    val rec = ujson.Obj("given_names" -> "Ana", "family_name" -> "Synth")
    recordOrcid.foreach(o => rec("orcid") = o)
    val o = ujson.Obj("http_status" -> status, "record" -> rec)
    requested.foreach(r => o("requested_orcid") = r)
    ujson.write(o)
  }

  def code(o: SourceOutcome): String = o match {
    case SourceOutcome.Accepted(_)       => "ACCEPTED"
    case SourceOutcome.Rejected(c, _, _) => c
    case SourceOutcome.Skipped(c)        => s"SKIPPED:$c"
  }
}
