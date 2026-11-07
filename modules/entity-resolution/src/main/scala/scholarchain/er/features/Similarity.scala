package scholarchain.er.features

/**
 * String and set similarity measures used by the feature functions. Pure and deterministic.
 *
 *   - [[jaro]] and [[jaroWinkler]]: the standard Jaro similarity (match window
 *     `max(|a|,|b|)/2 - 1`) and the Winkler prefix boost (prefix up to 4 characters, scaling factor
 *     0.1). Two empty strings give 1.0; one empty string gives 0.0.
 *   - [[jaccard]]: |A ∩ B| / |A ∪ B|; None when both sets are empty.
 */
object Similarity {
  private val WinklerPrefix = 4
  private val WinklerScale = 0.1

  def jaro(a: String, b: String): Double =
    if (a.isEmpty && b.isEmpty) 1.0
    else if (a.isEmpty || b.isEmpty) 0.0
    else {
      val window = math.max(0, math.max(a.length, b.length) / 2 - 1)
      val aMatched = new Array[Boolean](a.length)
      val bMatched = new Array[Boolean](b.length)
      var matches = 0
      var i = 0
      while (i < a.length) {
        val lo = math.max(0, i - window)
        val hi = math.min(b.length - 1, i + window)
        var j = lo
        var found = false
        while (!found && j <= hi) {
          if (!bMatched(j) && a.charAt(i) == b.charAt(j)) {
            aMatched(i) = true
            bMatched(j) = true
            matches += 1
            found = true
          }
          j += 1
        }
        i += 1
      }
      if (matches == 0) 0.0
      else {
        var transpositions = 0
        var k = 0
        i = 0
        while (i < a.length) {
          if (aMatched(i)) {
            while (!bMatched(k)) k += 1
            if (a.charAt(i) != b.charAt(k)) transpositions += 1
            k += 1
          }
          i += 1
        }
        val m = matches.toDouble
        (m / a.length + m / b.length + (m - transpositions / 2.0) / m) / 3.0
      }
    }

  def jaroWinkler(a: String, b: String): Double = {
    val j = jaro(a, b)
    val prefix = a.iterator
      .zip(b.iterator)
      .take(WinklerPrefix)
      .takeWhile { case (x, y) => x == y }
      .size
    j + prefix * WinklerScale * (1.0 - j)
  }

  def jaccard[A](a: Set[A], b: Set[A]): Option[Double] = {
    val union = a.union(b).size
    if (union == 0) None else Some(a.intersect(b).size.toDouble / union)
  }
}
