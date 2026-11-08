package scholarchain.er.adjudication

import scala.collection.immutable.TreeMap
import scala.collection.mutable

import scholarchain.core.config.EntityResolutionSettings

/**
 * [[BandSelection]] for a stream of items, used by the batch runner so that it need not hold every
 * decided candidate in memory.
 *
 * Each offered item is checked with [[BandSelection.eligibility]] and ranked with
 * [[BandSelection.rank]], the same functions [[BandSelection.select]] uses. Only the eligible
 * entries (key, score, rank) and the `maxAdjudicationsPerRun` best-ranked items are kept. The
 * result equals `BandSelection.select` on the same items (a feature test checks this), together
 * with the selected items in selection order. A candidate key offered twice fails the result, as in
 * `BandSelection.select`.
 */
final class StreamingBandSelection(s: EntityResolutionSettings) {
  private val seen = mutable.HashSet.empty[String]
  private val duplicates = mutable.LinkedHashSet.empty[String]
  private val band = mutable.ArrayBuffer.empty[BandEntry]
  private val excluded = mutable.Map.empty[String, Int]
  private var best = TreeMap.empty[(String, String), AdjudicationItem]
  private var offeredCount = 0L

  /** Number of items offered so far. */
  def offered: Long = offeredCount

  def offer(item: AdjudicationItem): Unit = {
    offeredCount += 1
    val k = item.candidate.candidateKey
    if (!seen.add(k)) duplicates += k
    BandSelection.eligibility(item, s) match {
      case Left(reason) => excluded.update(reason, excluded.getOrElse(reason, 0) + 1)
      case Right(score) =>
        val e = BandEntry(k, score, BandSelection.rank(k))
        band += e
        if (s.maxAdjudicationsPerRun >= 1) {
          best = best.updated((e.rank, k), item)
          if (best.size > s.maxAdjudicationsPerRun) best = best - best.lastKey
        }
    }
  }

  /** The selection and the selected items, in selection order. */
  def result: Either[Vector[String], (Selection, Vector[AdjudicationItem])] =
    if (s.maxAdjudicationsPerRun < 1) Left(Vector("max-adjudications-per-run must be >= 1"))
    else if (duplicates.nonEmpty)
      Left(duplicates.toVector.map(k => s"candidate $k offered more than once"))
    else {
      val sorted = band.toVector.sortBy(e => (e.rank, e.candidateKey))
      val (sel, over) = sorted.splitAt(s.maxAdjudicationsPerRun)
      val items = best.values.toVector
      if (items.map(_.candidate.candidateKey) != sel.map(_.candidateKey))
        Left(Vector("streaming selection kept items that differ from the ranked selection"))
      else
        Right(
          Selection(
            BandSelection.Version,
            s.maxAdjudicationsPerRun,
            sel,
            over,
            excluded.toVector.sortBy(_._1)
          ) -> items
        )
    }
}
