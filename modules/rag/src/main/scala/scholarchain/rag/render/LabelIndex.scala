package scholarchain.rag.render

import scholarchain.core.TimeWindow
import scholarchain.storage.ports.{CellValue, ExportRow}

/** The label of a work: its title and, when known, its venue name. Both are untrusted text. */
final case class WorkLabel(title: String, venueName: Option[String])

/**
 * Human-readable labels for IDs that semantic summaries reference only by ID: researcher display
 * names, work titles, and venue names. Templates use them to write the semantic lines of community,
 * path, and profile documents (who the members are, which papers a path runs through). Labels are
 * untrusted text and are neutralized like every other untrusted value.
 *
 * The index is built from rows of the same Spark run's `researchers`, `works`, and `venues` tables
 * (column names in [[LabelIndex.Columns]]), read by storage's row source; this module reads no
 * files. Lookups prefer the label of the document's own window; otherwise they use the label of the
 * widest window that has one (ties broken by the earliest start year), so the choice is
 * deterministic and does not depend on row order. An ID without a label simply has no label line.
 */
final class LabelIndex private (
    researchers: Map[String, Map[String, String]],
    works: Map[String, Map[String, (String, Option[String])]],
    venues: Map[String, Map[String, String]]
) {
  def size: Int = researchers.size + works.size + venues.size

  def researcherName(id: String, window: String): Option[String] =
    LabelIndex.pick(researchers.get(id), window)

  def work(id: String, window: String): Option[WorkLabel] =
    LabelIndex.pick(works.get(id), window).map { case (title, venueId) =>
      WorkLabel(title, venueId.flatMap(v => LabelIndex.pick(venues.get(v), window)))
    }
}

object LabelIndex {
  object Columns {
    val ResearcherId = "researcherId"
    val DisplayName = "displayName"
    val WorkId = "workId"
    val Title = "title"
    val VenueId = "venueId"
    val VenueName = "name"
    val Window = "window"
  }

  val empty: LabelIndex = new LabelIndex(Map.empty, Map.empty, Map.empty)

  /**
   * Builds the index. At most `maxEntries` rows in total are read (a bound on memory); more rows, a
   * row without its ID, label, or window, or two different labels for the same ID and window refuse
   * the build.
   */
  def build(
      researcherRows: Iterator[ExportRow],
      workRows: Iterator[ExportRow],
      venueRows: Iterator[ExportRow],
      maxEntries: Int
  ): Either[String, LabelIndex] = {
    var count = 0
    def bounded(rows: Iterator[ExportRow], table: String): Either[String, Vector[ExportRow]] = {
      val out = Vector.newBuilder[ExportRow]
      var problem: Option[String] = None
      while (problem.isEmpty && rows.hasNext) {
        count += 1
        if (count > maxEntries) problem = Some(s"$table: more than $maxEntries label rows")
        else out += rows.next()
      }
      problem.toLeft(out.result())
    }
    def text(r: ExportRow, c: String): Option[String] = r.at(c) match {
      case CellValue.Text(s) if s != null && s.trim.nonEmpty => Some(s)
      case _                                                 => None
    }
    def collect[V](
        rows: Vector[ExportRow],
        table: String,
        idCol: String,
        value: ExportRow => Option[V]
    ): Either[String, Map[String, Map[String, V]]] =
      rows.zipWithIndex.foldLeft[Either[String, Map[String, Map[String, V]]]](Right(Map.empty)) {
        case (acc, (r, i)) =>
          acc.flatMap { m =>
            (text(r, idCol), text(r, Columns.Window), value(r)) match {
              case (Some(id), Some(w), Some(v)) =>
                if (TimeWindow.parse(w).isLeft) Left(s"$table row $i: malformed window '$w'")
                else
                  m.get(id).flatMap(_.get(w)) match {
                    case Some(existing) if existing != v =>
                      Left(s"$table: two different labels for $id in window $w")
                    case _ => Right(m.updated(id, m.getOrElse(id, Map.empty).updated(w, v)))
                  }
              case _ => Left(s"$table row $i: missing $idCol, label, or ${Columns.Window}")
            }
          }
      }
    for {
      rs <- bounded(researcherRows, "researchers")
      ws <- bounded(workRows, "works")
      vs <- bounded(venueRows, "venues")
      r <- collect(rs, "researchers", Columns.ResearcherId, text(_, Columns.DisplayName))
      w <- collect(
        ws,
        "works",
        Columns.WorkId,
        row => text(row, Columns.Title).map(t => (t, text(row, Columns.VenueId)))
      )
      v <- collect(vs, "venues", Columns.VenueId, text(_, Columns.VenueName))
    } yield new LabelIndex(r, w, v)
  }

  private def pick[V](byWindow: Option[Map[String, V]], window: String): Option[V] =
    byWindow.flatMap { m =>
      m.get(window).orElse {
        val ranked = m.toVector.flatMap { case (w, v) =>
          TimeWindow.parse(w).toOption.map(tw => (tw, w, v))
        }
        ranked
          .sortBy { case (tw, w, _) => (-(tw.endYear - tw.startYear), tw.startYear, w) }
          .headOption
          .map(_._3)
      }
    }
}
