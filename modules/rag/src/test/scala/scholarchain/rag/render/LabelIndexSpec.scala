package scholarchain.rag.render

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.storage.ports.{CellValue, ExportRow}

class LabelIndexSpec extends AnyFunSuite {
  private def row(cells: (String, String)*) = ExportRow(cells.map { case (k, v) =>
    k -> CellValue.Text(v)
  }.toMap)
  private val r1 = "researcher-identity:v1:" + "a" * 64

  test("a lookup prefers the document's window, then the widest window, independent of row order") {
    val rows = Vector(
      row("researcherId" -> r1, "displayName" -> "Name 2000s", "window" -> "2000-2009"),
      row("researcherId" -> r1, "displayName" -> "Name all", "window" -> "1964-2026"),
      row("researcherId" -> r1, "displayName" -> "Name 2020s", "window" -> "2020-2026")
    )
    Vector(rows, rows.reverse).foreach { rs =>
      val idx = LabelIndex.build(rs.iterator, Iterator.empty, Iterator.empty, 10).toOption.get
      assert(idx.researcherName(r1, "2020-2026").contains("Name 2020s"))
      assert(idx.researcherName(r1, "2010-2019").contains("Name all"))
      assert(idx.researcherName("researcher-identity:v1:" + "b" * 64, "2020-2026").isEmpty)
    }
  }

  test("work labels carry the venue name of the same window") {
    val idx = LabelIndex
      .build(
        Iterator.empty,
        Iterator(
          row(
            "workId" -> "work:v1:dblp:x",
            "title" -> "T",
            "venueId" -> "venue:v1:v",
            "window" -> "2020-2026"
          )
        ),
        Iterator(row("venueId" -> "venue:v1:v", "name" -> "DAC", "window" -> "2020-2026")),
        10
      )
      .toOption
      .get
    assert(idx.work("work:v1:dblp:x", "2020-2026").contains(WorkLabel("T", Some("DAC"))))
  }

  test("conflicting labels, incomplete rows, and too many rows refuse the build") {
    val conflict = LabelIndex.build(
      Iterator(
        row("researcherId" -> r1, "displayName" -> "A", "window" -> "2020-2026"),
        row("researcherId" -> r1, "displayName" -> "B", "window" -> "2020-2026")
      ),
      Iterator.empty,
      Iterator.empty,
      10
    )
    assert(conflict.left.toOption.get.contains("two different labels"))
    assert(
      LabelIndex
        .build(Iterator(row("researcherId" -> r1)), Iterator.empty, Iterator.empty, 10)
        .isLeft
    )
    val many = Iterator.tabulate(5)(i =>
      row("researcherId" -> s"r$i", "displayName" -> "x", "window" -> "2020-2026")
    )
    assert(
      LabelIndex
        .build(many, Iterator.empty, Iterator.empty, 3)
        .left
        .toOption
        .get
        .contains("more than 3")
    )
  }
}
