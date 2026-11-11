package scholarchain.storage.fakes

import java.nio.charset.StandardCharsets

import scala.collection.mutable

import scholarchain.core._
import scholarchain.storage.config.JsonLinesSettings
import scholarchain.storage.ports._
import scholarchain.storage.retry.RetryAttempt
import scholarchain.storage.rows.JsonLinesRowSource

/**
 * Writes JSON Lines copies the way Spark job 11 does (core `JsonLinesCopy`): one object per row,
 * one member per declared column in column order, explicit nulls, nested objects for structs, `\n`
 * after every line, files under `<copy path>/<partition column>=<window>/`.
 */
object JsonLinesFixtures {

  /** Small bounds so tests cross read-buffer boundaries inside lines. */
  val Settings: JsonLinesSettings = JsonLinesSettings(readBufferBytes = 7, maxLineBytes = 4096)

  def copyPath(table: String): String = s"jsonl/$table"

  def json(c: CellValue): String = c match {
    case CellValue.Null        => "null"
    case CellValue.Text(s)     => ujson.write(ujson.Str(s))
    case CellValue.Integral(n) => n.toString
    case CellValue.Decimal(d)  => java.lang.Double.toString(d)
    case CellValue.Bool(b)     => b.toString
    case CellValue.Items(vs)   => vs.map(json).mkString("[", ",", "]")
    case CellValue.Struct(fs) =>
      fs.toVector
        .map { case (k, v) => ujson.write(ujson.Str(k)) + ":" + json(v) }
        .mkString("{", ",", "}")
  }

  /** One line (without its `\n`): every declared column, a missing cell as null. */
  def line(row: ExportRow, columns: Vector[ExportColumn]): String =
    columns
      .map(c =>
        ujson.write(ujson.Str(c.name)) + ":" + json(row.cells.getOrElse(c.name, CellValue.Null))
      )
      .mkString("{", ",", "}")

  def body(rows: Vector[ExportRow], columns: Vector[ExportColumn]): Array[Byte] =
    rows.map(line(_, columns) + "\n").mkString.getBytes(StandardCharsets.UTF_8)

  /**
   * `t` with a JSON Lines copy of `rows` (by (table, window)): one file per window with rows, put
   * into `files`. The copy's counts equal the table's.
   */
  def withCopy(
      t: ExportTable,
      rows: Map[(String, String), Vector[ExportRow]],
      files: mutable.Map[String, Array[Byte]]
  ): ExportTable = {
    val exportFiles = t.rowsByWindow.toVector.sortBy(_._1).collect {
      case (w, n) if n > 0 =>
        val b = body(rows.getOrElse((t.table, w), Vector.empty), t.columns)
        val p = s"${copyPath(t.table)}/${t.partitionColumn}=$w/part-00000-synthetic-c000.json"
        files(p) = b
        ExportFile(p, b.length.toLong, TestSupport.sha(b))
    }
    t.copy(jsonLines =
      Some(JsonLinesCopy.of(copyPath(t.table), t.rows, t.rowsByWindow, exportFiles.sortBy(_.path)))
    )
  }

  /** A reader with [[Settings]], the test retrier, and a recorded retry log. */
  final class Reader(
      settings: JsonLinesSettings = Settings,
      sleeper: RecordingSleeper = new RecordingSleeper
  ) {
    val retries: mutable.Buffer[RetryAttempt] = mutable.Buffer.empty
    val source: JsonLinesRowSource =
      new JsonLinesRowSource(
        settings,
        TestSupport.retrier(TestSupport.settings().retry, sleeper),
        a => retries += a
      )
  }
}
