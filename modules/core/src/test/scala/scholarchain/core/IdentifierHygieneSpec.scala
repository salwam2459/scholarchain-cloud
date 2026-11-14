package scholarchain.core

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.normalization.Identifiers

/**
 * Phase 11 (repair 01, finding D4): two spellings of one identifier that differ only by invisible
 * characters or by Unicode edge spaces normalize to one value (so they meet in one reducer), and a
 * non-ASCII space inside an identifier is refused. Never a third, distinct identifier.
 *
 * Every noise character is written as a Unicode escape so the source stays plain ASCII.
 */
class IdentifierHygieneSpec extends AnyFunSuite {
  import Fixtures.ok

  private val Zwsp = "​"
  private val SoftHyphen = "­"
  private val Bom = "﻿"
  private val Zwj = "‍"
  private val Lrm = "‎"
  private val Nbsp = " "
  private val ThinSpace = " "
  private val NarrowNbsp = " "
  private val Ideographic = "　"
  private val FigureSpace = " "

  private val invisible = Vector(Zwsp, SoftHyphen, Bom, Zwj, Lrm)
  private val unicodeSpaces = Vector(Nbsp, ThinSpace, NarrowNbsp, Ideographic, FigureSpace)

  private val CleanDoi = "10.0000/adv.noise"

  /** Every spelling must normalize to `clean` or be refused. */
  private def meetsOrRefused(results: Vector[(String, Either[String, String])], clean: String) = {
    val bad = results.collect { case (label, Right(v)) if v != clean => s"$label -> $v" }
    assert(bad.isEmpty, bad.mkString("; "))
  }

  test("D4: invisible characters inside or around a DOI are removed") {
    invisible.foreach { c =>
      Vector(
        "10.0000/adv.no" + c + "ise",
        c + "10.0000/adv.noise",
        "10.0000/adv.noise" + c,
        "https://doi.org/" + c + "10.0000/ADV.NOISE"
      ).foreach { raw =>
        assert(Doi.normalize(raw) == Right(CleanDoi), raw.map(ch => ch.toInt.toHexString))
        assert(Identifiers.doi(raw) == Right(CleanDoi))
        assert(
          WorkId.of(WorkIdNamespace.Doi, raw) == Right("work:v1:doi:10.0000/adv.noise"),
          raw.map(ch => ch.toInt.toHexString)
        )
      }
    }
  }

  test("D4: leading and trailing Unicode spaces around a DOI are stripped") {
    unicodeSpaces.foreach { s =>
      Vector(CleanDoi + s, s + CleanDoi, s + " " + CleanDoi + " " + s, "doi:" + s + CleanDoi)
        .foreach(raw => assert(Doi.normalize(raw) == Right(CleanDoi), s.head.toInt.toHexString))
    }
  }

  test("D4: a non-ASCII space inside a DOI is refused, never a distinct DOI") {
    unicodeSpaces.foreach { s =>
      val raw = "10.0000/adv." + s + "noise"
      assert(Doi.normalize(raw).isLeft, s.head.toInt.toHexString)
      assert(WorkId.of(WorkIdNamespace.Doi, raw).isLeft)
    }
    // An interior ASCII space is unchanged (behavior before Phase 11).
    assert(Doi.normalize("10.0000/a b") == Right("10.0000/a b"))
  }

  test("D4: the adversarial R-DOI-5 spellings all meet the clean DOI or are refused") {
    val noisy = Vector(
      "zwsp" -> ("10.0000/adv.no" + Zwsp + "ise"),
      "soft hyphen" -> ("10.0000/adv.noi" + SoftHyphen + "se"),
      "bom" -> (Bom + "10.0000/adv.noise"),
      "nbsp" -> ("10.0000/adv.noise" + Nbsp),
      "thin" -> ("10.0000/adv.noise" + ThinSpace),
      "ideographic" -> ("10.0000/adv.noise" + Ideographic)
    )
    meetsOrRefused(noisy.map { case (l, r) => l -> Doi.normalize(r) }, CleanDoi)
    meetsOrRefused(noisy.map { case (l, r) => l -> Identifiers.doi(r) }, CleanDoi)
  }

  test("D4: Doi.isNormalized rejects noise, and parse rejects a noisy work ID") {
    assert(Doi.isNormalized(CleanDoi))
    (invisible ++ unicodeSpaces).foreach { c =>
      assert(!Doi.isNormalized(CleanDoi + c))
      assert(!Doi.isNormalized("10.0000/adv." + c + "noise"))
      val encoded = IdEncoding.encode(CleanDoi + c).toOption.get
      assert(!WorkId.isWellFormed("work:v1:doi:" + encoded), encoded)
    }
  }

  test("D4: arXiv IDs and OpenAlex work and author IDs get the same hygiene") {
    val noise = invisible ++ unicodeSpaces
    noise.foreach { c =>
      assert(
        WorkId.normalize(WorkIdNamespace.Arxiv, "arXiv:" + c + "0000.00001" + c) ==
          Right("0000.00001")
      )
      assert(
        WorkId.normalize(WorkIdNamespace.OpenAlexWork, c + "https://openalex.org/W1" + c) ==
          Right("W1")
      )
      assert(Identifiers.arxiv(c + "arXiv:0000.00001v2" + c) == Right("0000.00001"))
      assert(Identifiers.openAlexWork(c + "https://openalex.org/w12" + c) == Right("W12"))
      assert(Identifiers.openAlexAuthor(c + "A12" + c) == Right("A12"))
    }
    invisible.foreach(c =>
      assert(WorkId.normalize(WorkIdNamespace.OpenAlexWork, "W" + c + "1") == Right("W1"))
    )
    unicodeSpaces.foreach(c =>
      assert(WorkId.normalize(WorkIdNamespace.OpenAlexWork, "W" + c + "1").isLeft)
    )
  }

  test("D4: dblp record and person keys are exact source keys: trimmed only, never cleaned") {
    // R-UNI-2 (Phase 4): dblp keys that differ by an invisible character are different works.
    invisible.foreach { c =>
      val noisy = ok(WorkId.normalize(WorkIdNamespace.DblpKey, "conf/x/" + c + "A1"))
      assert(noisy == "conf/x/" + c + "A1")
      assert(
        WorkId.of(WorkIdNamespace.DblpKey, noisy) != WorkId.of(WorkIdNamespace.DblpKey, "conf/x/A1")
      )
      assert(
        ResearcherId.normalizeExternal(ExternalIdScheme.DblpPerson, "homepages/" + c + "00") ==
          Right("homepages/" + c + "00")
      )
    }
    assert(Identifiers.dblpKey("  conf/x/A1  ") == Right("conf/x/A1"))
    assert(
      ResearcherId.normalizeExternal(ExternalIdScheme.DblpPerson, " homepages/00/0000 ") ==
        Right("homepages/00/0000")
    )
    // The frozen interior ASCII space in a dblp key is unchanged.
    assert(
      WorkId.of(WorkIdNamespace.DblpKey, "conf/x/A b%c") == Right("work:v1:dblp:conf/x/A%20b%25c")
    )
  }

  test("D4: ORCID iDs and OpenAlex author IDs get the same hygiene") {
    val orcid = "0000-0000-0000-001X"
    (invisible ++ unicodeSpaces).foreach { c =>
      assert(Orcid.normalize(c + orcid + c) == Right(orcid))
      assert(Orcid.normalize("https://orcid.org/" + c + "0000-0000-0000-001x") == Right(orcid))
      assert(ResearcherId.orcid(orcid + c) == Right("researcher:v1:orcid:" + orcid))
      assert(
        ResearcherId.normalizeExternal(
          ExternalIdScheme.OpenAlexAuthor,
          c + "https://openalex.org/A1" + c
        ) ==
          Right("A1")
      )
    }
    invisible.foreach(c => assert(Orcid.normalize("0000-0000-" + c + "0000-001X") == Right(orcid)))
    unicodeSpaces.foreach { c =>
      assert(Orcid.normalize("0000-0000-" + c + "0000-001X").isLeft)
      assert(ResearcherId.normalizeExternal(ExternalIdScheme.OpenAlexAuthor, "A" + c + "1").isLeft)
    }
    assert(ResearcherId.normalizeExternal(ExternalIdScheme.OpenAlexAuthor, Nbsp + Zwsp).isLeft)
  }

  test("D4: IdentifierText.clean is idempotent and leaves clean identifiers unchanged") {
    Vector(CleanDoi, "conf/x/A b%c", "0000-0000-0000-001X", "W1", "").foreach { v =>
      assert(IdentifierText.clean(v) == v)
      assert(IdentifierText.clean(IdentifierText.clean(Bom + v + Nbsp)) == v)
    }
    // A supplementary-plane tag character is ignorable; a supplementary letter is kept.
    val tag = new String(Character.toChars(0xe0041))
    val letter = new String(Character.toChars(0x1d400))
    assert(IdentifierText.clean("a" + tag + "b") == "ab")
    assert(IdentifierText.clean("a" + letter) == "a" + letter)
  }
}
