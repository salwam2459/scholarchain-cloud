package scholarchain.hadoop.dblp

import org.scalatest.funsuite.AnyFunSuite
import scholarchain.hadoop.TestSupport

class DblpParserSpec extends AnyFunSuite {

  private val parser = new DblpRecordParser(TestSupport.entities)

  private def parsed(i: Int): DblpRecord =
    parser.parse(TestSupport.mainRecords(i)).fold(f => fail(s"${f.code}: ${f.message}"), identity)

  // ---- entity declarations

  test(
    "DTD entities: decimal and hex references resolve; parameter entities and comments are ignored"
  ) {
    val e = TestSupport.entities.values
    assert(e("uuml") == "ü")
    assert(e("ouml") == "ö")
    assert(e("reg") == "®")
    assert(!e.contains("field"), "parameter entity")
    assert(!e.contains("commented"), "declaration inside a comment")
    assert(e.size == 6)
  }

  test("DTD entities: a value with markup or a bare ampersand is rejected at load time") {
    assert(DblpEntities.fromDtd("<!ENTITY bad \"<b>x</b>\">").isLeft)
    assert(DblpEntities.fromDtd("<!ENTITY bad \"a & b\">").isLeft)
    assert(DblpEntities.fromDtd("<!ENTITY bad \"&#xZZ;\">").isLeft)
    assert(DblpEntities.fromDtd("<!-- nothing -->").isLeft)
  }

  test("DTD entities: the first declaration of a name wins (XML rule)") {
    val e = DblpEntities.fromDtd("<!ENTITY a \"&#65;\"><!ENTITY a \"&#66;\">").toOption.get
    assert(e.values("a") == "A")
  }

  test("substitution turns entities into character references; built-ins stay; unknown fails") {
    val e = TestSupport.entities
    assert(e.substitute("M&uuml;ller &amp; &lt;x&gt;") == Right("M&#252;ller &amp; &lt;x&gt;"))
    assert(e.substitute("&nope;") == Left("undeclared entity &nope;"))
  }

  test("an entity whose value is '<' is substituted as a character reference, never as markup") {
    val e = DblpEntities.fromDtd("<!ENTITY lt2 \"&#60;\">").toOption.get
    val p = new DblpRecordParser(e)
    val r = p.parse("<article key=\"a/b/1\"><title>x &lt2; y</title></article>")
    assert(r.map(_.titles) == Right(Vector("x < y")))
  }

  // ---- record parsing

  test("well-formed record: key, attributes, ordered authors, ORCID attribute, venue, links") {
    val r = parsed(0)
    assert(r.element == "article")
    assert(r.key.contains("journals/synth/Alpha20"))
    assert(r.mdate.contains("2020-01-01"))
    assert(r.authors.map(_.name) == Vector("Ana Synth", "Jürgen Müller 0001", "Bo Example"))
    assert(r.authors.head.orcidAttribute.contains("https://orcid.org/0000-0000-0000-001x"))
    assert(r.authors(1).orcidAttribute.isEmpty)
    assert(r.years == Vector("2020"))
    assert(r.journals == Vector("Synth. J."))
    assert(r.ees == Vector("https://doi.org/10.0000/SYNTH.Alpha"))
    assert(r.urls == Vector("db/journals/synth/synth1.html#Alpha20"))
  }

  test("multiline title with inline markup is flattened to its text") {
    assert(parsed(0).titles == Vector("A Synthetic Study of\n  Multiline Titles."))
  }

  test("Unicode text in a UTF-8 record survives parsing") {
    val r = parser.parse(
      "<article key=\"a/b/1\"><author>Zoë Ångström</author><title>漢字 𝔘 Ωmega</title></article>"
    )
    assert(r.map(_.authors.map(_.name)) == Right(Vector("Zoë Ångström")))
    assert(r.map(_.titles) == Right(Vector("漢字 𝔘 Ωmega")))
  }

  test("missing optional fields give empty vectors, not failures") {
    val r = parser.parse("<article key=\"a/b/1\"><title>Only a title.</title></article>")
    assert(
      r.map(x => (x.authors, x.years, x.journals, x.ees, x.urls)) ==
        Right((Vector.empty, Vector.empty, Vector.empty, Vector.empty, Vector.empty))
    )
    assert(parser.parse("<article><title>T</title></article>").map(_.key) == Right(None))
  }

  test("repeated authors are all kept, in document order") {
    assert(parsed(8).authors.map(_.name) == Vector("Same Person", "Other Person", "Same Person"))
  }

  test("malformed XML and undeclared entities are typed failures") {
    assert(parser.parse(TestSupport.mainRecords(12)).left.map(_.code) == Left("MALFORMED_XML"))
    assert(parser.parse(TestSupport.mainRecords(7)).left.map(_.code) == Left("UNDECLARED_ENTITY"))
    assert(parser.parse("<article key=\"a\"><title>T</title></article><x/>").isLeft)
    assert(parser.parse("<article key=\"a\"><title>T</title>").isLeft)
  }

  test("a DOCTYPE or external entity inside a record is never processed") {
    val hostile = "<!DOCTYPE a [<!ENTITY x SYSTEM \"file:///etc/passwd\">]>" +
      "<article key=\"a/b/1\"><title>&x;</title></article>"
    // &x; is not declared in the dblp DTD, so substitution fails before any XML parsing.
    assert(parser.parse(hostile).left.map(_.code) == Left("UNDECLARED_ENTITY"))
    val noEntity =
      "<!DOCTYPE a [<!ELEMENT a ANY>]><article key=\"a/b/1\"><title>T</title></article>"
    assert(parser.parse(noEntity).isLeft, "DTD support is off")
  }
}
