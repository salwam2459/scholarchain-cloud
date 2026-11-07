package scholarchain.hadoop.matching

/**
 * Blocking keys (version [[Blocking.Version]]). Pure; every key is computed from one member.
 *
 * Mention family (researcher blocking):
 *   - level 0 `M0|<last name>|<first initial>`
 *   - level 1 fallbacks, each narrower than level 0: `M1|<last>|<fi>|y<year rounded down to 5>`,
 *     `M1|<last>|<fi>|v<venue ID>`, and `M1|<last>|<fi>|c<coauthor last name>` for at most
 *     `maxCoauthorKeys` coauthors (sorted). No coauthor keys for teams above the oversize
 *     threshold.
 *
 * Work family (work blocking):
 *   - level 0 `W0|<first significant title token>|<second>` (significant: at least 4 characters)
 *   - level 1 `W1|<t1>|<t2>|y<year>` and `W1|<t1>|<t2>|a<first author last name>`
 *
 * Oversize policy (J05): every member is emitted under its level-0 key and all its level-1 keys. A
 * key with more members than `scholarchain.hadoop.block.max-size` is not expanded: it is counted
 * (OVERSIZE_BLOCK) and recorded in `oversize-blocks/`, and its members are compared only through
 * their other (narrower) keys. A pair found in several blocks becomes one candidate (J06). A member
 * whose every key is oversize gets no candidate. No reducer ever holds more than the bound.
 */
object Blocking {
  val Version = "hadoop-blocking-v1"

  val MentionFamily = "mention"
  val WorkFamily = "work"

  final case class Key(key: String, level: Int)

  private def tokens(s: String): Vector[String] = s.split(' ').toVector.filter(_.nonEmpty)

  /** (last name, first initial) of a normalized name; None for an empty name. */
  def nameParts(normalizedName: String): Option[(String, String)] = {
    val t = tokens(normalizedName)
    if (t.isEmpty) None
    else if (t.size == 1) Some((t.head, "_"))
    else Some((t.last, t.head.take(1)))
  }

  def lastName(normalizedName: String): Option[String] = tokens(normalizedName).lastOption

  def mentionKeys(m: BlockMember, maxCoauthorKeys: Int, oversizeTeam: Int): Vector[Key] =
    nameParts(m.name).toVector.flatMap { case (last, fi) =>
      val base = s"$last|$fi"
      val coauthorKeys =
        if (m.teamSize > oversizeTeam) Vector.empty
        else
          m.people
            .flatMap(lastName)
            .filter(_ != last)
            .distinct
            .sorted
            .take(maxCoauthorKeys)
            .map(c => Key(s"M1|$base|c$c", 1))
      Vector(Key(s"M0|$base", 0)) ++
        m.year.map(y => Key(s"M1|$base|y${(y / 5) * 5}", 1)).toVector ++
        m.venueId.map(v => Key(s"M1|$base|v$v", 1)).toVector ++
        coauthorKeys
    }.distinct

  def significant(normalizedTitle: String): Vector[String] =
    tokens(normalizedTitle).filter(_.length >= 4)

  def workKeys(m: BlockMember): Vector[Key] = {
    val sig = significant(m.title)
    if (sig.size < 2) Vector.empty
    else {
      val base = s"${sig(0)}|${sig(1)}"
      (Vector(Key(s"W0|$base", 0)) ++
        m.year.map(y => Key(s"W1|$base|y$y", 1)).toVector ++
        m.people.headOption.flatMap(lastName).map(a => Key(s"W1|$base|a$a", 1)).toVector).distinct
    }
  }
}

/**
 * Deterministic candidate features (version [[Features.Version]]). Values are finite Doubles; a
 * missing input gives -1 for a gap and 0 for a flag, and the `*Known` flags say which inputs were
 * present.
 */
object Features {
  val Version = "hadoop-candidate-features-v1"

  private def tokens(s: String): Set[String] = s.split(' ').filter(_.nonEmpty).toSet

  def jaccard(a: Set[String], b: Set[String]): Double =
    if (a.isEmpty && b.isEmpty) 0.0 else (a intersect b).size.toDouble / (a union b).size.toDouble

  /** Jaro-Winkler similarity (prefix scale 0.1, at most 4 prefix characters). */
  def jaroWinkler(s1: String, s2: String): Double =
    if (s1.isEmpty && s2.isEmpty) 1.0
    else if (s1.isEmpty || s2.isEmpty) 0.0
    else {
      val window = math.max(0, math.max(s1.length, s2.length) / 2 - 1)
      val m1 = new Array[Boolean](s1.length)
      val m2 = new Array[Boolean](s2.length)
      var matches = 0
      for (i <- s1.indices) {
        val lo = math.max(0, i - window)
        val hi = math.min(s2.length - 1, i + window)
        var j = lo
        var found = false
        while (!found && j <= hi) {
          if (!m2(j) && s1(i) == s2(j)) { m1(i) = true; m2(j) = true; matches += 1; found = true }
          j += 1
        }
      }
      if (matches == 0) 0.0
      else {
        var k = 0
        var transpositions = 0
        for (i <- s1.indices if m1(i)) {
          while (!m2(k)) k += 1
          if (s1(i) != s2(k)) transpositions += 1
          k += 1
        }
        val m = matches.toDouble
        val jaro = (m / s1.length + m / s2.length + (m - transpositions / 2.0) / m) / 3.0
        val prefix = s1.zip(s2).take(4).takeWhile { case (a, b) => a == b }.size
        jaro + prefix * 0.1 * (1.0 - jaro)
      }
    }

  private def flag(b: Boolean): Double = if (b) 1.0 else 0.0

  private def gap(a: Option[Int], b: Option[Int]): Double =
    (for { x <- a; y <- b } yield math.abs(x - y).toDouble).getOrElse(-1.0)

  private def round(d: Double): Double = math.rint(d * 1e6) / 1e6

  private def common(a: BlockMember, b: BlockMember, blockCount: Int): Vector[(String, Double)] =
    Vector(
      "blockCount" -> blockCount.toDouble,
      "sameSource" -> flag(a.source == b.source),
      "yearKnown" -> flag(a.year.isDefined && b.year.isDefined),
      "yearGap" -> gap(a.year, b.year),
      "venueKnown" -> flag(a.venueId.isDefined && b.venueId.isDefined),
      "sameVenue" -> flag(a.venueId.isDefined && a.venueId == b.venueId)
    )

  def mention(a: BlockMember, b: BlockMember, blockCount: Int): Vector[(String, Double)] = {
    val pa = Blocking.nameParts(a.name)
    val pb = Blocking.nameParts(b.name)
    val coA = a.people.flatMap(Blocking.lastName).toSet
    val coB = b.people.flatMap(Blocking.lastName).toSet
    (common(a, b, blockCount) ++ Vector(
      "nameExact" -> flag(a.name == b.name),
      "lastNameEqual" -> flag(pa.map(_._1) == pb.map(_._1) && pa.isDefined),
      "firstInitialEqual" -> flag(pa.map(_._2) == pb.map(_._2) && pa.isDefined),
      "firstTokenEqual" -> flag(a.name.split(' ').headOption == b.name.split(' ').headOption),
      "nameTokenJaccard" -> jaccard(tokens(a.name), tokens(b.name)),
      "nameJaroWinkler" -> jaroWinkler(a.name, b.name),
      "coauthorOverlap" -> (coA intersect coB).size.toDouble,
      "coauthorJaccard" -> jaccard(coA, coB),
      "titleTokenJaccard" -> jaccard(tokens(a.title), tokens(b.title)),
      "orcidBothKnown" -> flag(a.orcid.isDefined && b.orcid.isDefined),
      "orcidEqual" -> flag(a.orcid.isDefined && a.orcid == b.orcid)
    )).map { case (k, v) => k -> round(v) }.sortBy(_._1)
  }

  def work(a: BlockMember, b: BlockMember, blockCount: Int): Vector[(String, Double)] = {
    val la = a.people.flatMap(Blocking.lastName).toSet
    val lb = b.people.flatMap(Blocking.lastName).toSet
    (common(a, b, blockCount) ++ Vector(
      "titleExact" -> flag(a.title == b.title),
      "titleTokenJaccard" -> jaccard(tokens(a.title), tokens(b.title)),
      "titleJaroWinkler" -> jaroWinkler(a.title, b.title),
      "authorCountGap" -> math.abs(a.teamSize - b.teamSize).toDouble,
      "authorLastNameJaccard" -> jaccard(la, lb),
      "doiBothKnown" -> flag(a.doi.isDefined && b.doi.isDefined),
      "doiEqual" -> flag(a.doi.isDefined && a.doi == b.doi)
    )).map { case (k, v) => k -> round(v) }.sortBy(_._1)
  }
}
