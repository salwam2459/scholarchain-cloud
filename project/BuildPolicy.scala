import sbt._

/**
 * Executable build policy for ScholarChain (CLAUDE.md, "Module dependency boundaries", and the
 * build-engineer laws). `buildPolicyCheck` runs these rules first in `sbt check`.
 *
 * The rules are pure functions over the declared build so they can be probed with `sbt 'set ...'`
 * without editing files.
 */
object BuildPolicy {

  /** The seven application modules (sbt project ids). */
  val modules: Seq[String] =
    Seq("core", "hadoop", "entityResolution", "sparkAnalytics", "storage", "rag", "services")

  /** Internal classpath dependencies each module may declare directly. */
  val allowedDirect: Map[String, Set[String]] = Map(
    "root" -> Set.empty[String], // the root aggregates; it never has classpath dependencies
    "core" -> Set.empty[String],
    "hadoop" -> Set("core"),
    "entityResolution" -> Set("core"),
    "sparkAnalytics" -> Set("core"),
    "storage" -> Set("core"),
    "rag" -> Set("core", "storage"),
    "services" -> Set("core", "rag", "storage")
  )

  /** Modules that must never be reachable, directly or transitively. */
  val forbiddenReach: Map[String, Set[String]] = Map(
    "core" -> (modules.toSet - "core"),
    "hadoop" -> Set("sparkAnalytics", "storage", "rag", "services"),
    "entityResolution" -> Set("sparkAnalytics", "storage", "rag", "services"),
    "sparkAnalytics" -> Set("hadoop", "storage", "rag", "services"),
    "storage" -> Set("hadoop", "sparkAnalytics", "rag", "services"),
    "rag" -> Set("hadoop", "sparkAnalytics", "services"),
    "services" -> Set("hadoop", "sparkAnalytics", "entityResolution")
  )

  /** Projects that host test suites under the tests directory and may depend on any module. */
  val testSuiteProjects: Set[String] = Set("contractTests", "sparkFixtureTests")

  private val floating = "(?i).*(latest|snapshot|\\+|\\[|\\]|\\(|\\)|,).*"

  private val otherJsonLibraries = Set(
    "circe-core",
    "circe-generic",
    "circe-parser",
    "play-json",
    "json4s-core",
    "json4s-native",
    "json4s-jackson",
    "zio-json",
    "jsoniter-scala-core",
    "jsoniter-scala-macros",
    "spray-json",
    "argonaut",
    "borer-core",
    "jackson-module-scala"
  )

  private val otherTestFrameworks =
    Set("munit", "specs2-core", "utest", "weaver-cats", "zio-test", "minitest")

  private val testOnlyOrgs =
    Set("org.scalatest", "org.scalatestplus", "org.scalacheck", "org.mockito")

  private val loggingBackends =
    Set("logback-classic", "logback-core", "slf4j-simple", "log4j-slf4j2-impl", "slf4j-reload4j")

  private val platformOrgs = Set("org.apache.hadoop", "org.apache.spark")

  private val coreForbiddenOrgPrefixes =
    Seq("software.amazon", "com.amazonaws", "org.apache.hadoop", "org.apache.spark")

  private val coreForbiddenName =
    "(?i).*(aws|http|sttp|requests|netty|okhttp|akka|pekko|tapir|finagle|armeria|jetty|undertow|langchain|openai|anthropic|bedrock).*"

  private def scopeOf(m: ModuleID): String =
    m.configurations.map(_.toLowerCase).getOrElse("compile")

  /**
   * Logical module for each project base directory (relative to the build root, `/`-separated). The
   * core cross-build yields one sbt project per Scala version, all with base `modules/core`.
   */
  val moduleByBase: Map[String, String] = Map(
    "" -> "root",
    "modules/core" -> "core",
    "modules/hadoop" -> "hadoop",
    "modules/entity-resolution" -> "entityResolution",
    "modules/spark" -> "sparkAnalytics",
    "modules/storage" -> "storage",
    "modules/rag" -> "rag",
    "modules/services" -> "services",
    "tests/contracts" -> "contractTests",
    "tests/spark-fixtures" -> "sparkFixtureTests"
  )

  /**
   * Scala versions each logical module must build for. core cross-builds for Scala 3 and the EMR
   * Spark line (Scala 2.12); sparkAnalytics and its fixture suite sparkFixtureTests are Scala 2.12
   * only; every other project is Scala 3 only.
   */
  def requiredScala(module: String): Set[String] = module match {
    case "core"                                 => Set(Versions.scala, Versions.scala212)
    case "sparkAnalytics" | "sparkFixtureTests" => Set(Versions.scala212)
    case _                                      => Set(Versions.scala)
  }

  /** What `buildPolicyCheck` collects from every sbt project. */
  final case class ProjectInfo(
      id: String,
      base: String,
      scalaVersion: String,
      crossScalaVersions: Seq[String],
      libraries: Seq[ModuleID]
  )

  private def scalaBinary(v: String): String =
    if (v.startsWith("3.")) "3" else v.split('.').take(2).mkString(".")

  /**
   * Returns every policy violation; an empty result means the build conforms.
   *
   * @param edges
   *   internal classpath dependencies by sbt project id
   */
  def violations(
      projects: Seq[ProjectInfo],
      edges: Map[String, Seq[String]],
      buildPropertiesSbt: Option[String],
      scalafmtConfVersion: Option[String]
  ): Seq[String] = {
    // The root project is policed like every other project (it maps to logical module "root").
    val unknown = projects
      .filterNot(p => moduleByBase.contains(p.base))
      .map(p =>
        s"project '${p.id}' at '${p.base}' is not a known module; add it to BuildPolicy first"
      )
    val known = projects.filter(p => moduleByBase.contains(p.base))
    val moduleOf: Map[String, String] = known.map(p => p.id -> moduleByBase(p.base)).toMap
    val byId: Map[String, ProjectInfo] = projects.map(p => p.id -> p).toMap

    val logicalEdges: Map[String, Seq[String]] =
      known
        .map(p => moduleOf(p.id))
        .distinct
        .map { m =>
          val ids = known.filter(p => moduleOf(p.id) == m).map(_.id)
          m -> ids.flatMap(i => edges.getOrElse(i, Nil)).flatMap(moduleOf.get).distinct
        }
        .toMap

    val scala = scalaViolations(known, moduleOf)
    val binary = for {
      (from, tos) <- edges.toSeq.sortBy(_._1)
      to <- tos
      f <- byId.get(from).toSeq
      t <- byId.get(to).toSeq
      if scalaBinary(f.scalaVersion) != scalaBinary(t.scalaVersion)
    } yield s"'$from' (Scala ${f.scalaVersion}) depends on '$to' (Scala ${t.scalaVersion}); " +
      "depend on the build of that module for the same Scala binary version"
    val graph = graphViolations(logicalEdges)
    val libs = known.flatMap(p => p.libraries.flatMap(m => libraryViolations(moduleOf(p.id), m)))
    val rootLibs = known.filter(p => moduleOf(p.id) == "root").flatMap { p =>
      p.libraries.filterNot(isAutoScalaLibrary).map { m =>
        s"root project '${p.id}' declares ${m.organization}:${m.name}:${m.revision}; " +
          "the root only aggregates and must declare no library dependencies"
      }
    }
    val mirrors = Seq(
      mirror("project/build.properties sbt.version", buildPropertiesSbt, Versions.sbt),
      mirror(".scalafmt.conf version", scalafmtConfVersion, Versions.scalafmt)
    ).flatten
    unknown ++ scala ++ binary ++ graph ++ libs ++ rootLibs ++ mirrors
  }

  /** The Scala library that sbt adds to every project from `scalaVersion`. */
  private def isAutoScalaLibrary(m: ModuleID): Boolean =
    m.organization == "org.scala-lang" &&
      Set("scala-library", "scala3-library").contains(m.name.replaceAll("_3$", "")) &&
      (m.revision == Versions.scala || m.revision == Versions.scala212)

  private def scalaViolations(
      known: Seq[ProjectInfo],
      moduleOf: Map[String, String]
  ): Seq[String] =
    known.groupBy(p => moduleOf(p.id)).toSeq.sortBy(_._1).flatMap { case (m, ps) =>
      val built = ps.flatMap(p => p.scalaVersion +: p.crossScalaVersions).toSet
      val required = requiredScala(m)
      val versions =
        if (built == required) Nil
        else
          Seq(
            s"'$m' must build for Scala ${required.toSeq.sorted.mkString(" and ")} only " +
              s"(found ${built.toSeq.sorted.mkString(", ")})"
          )
      val crossInOne = ps.filter(_.crossScalaVersions.distinct.size > 1).map { p =>
        s"'${p.id}' sets crossScalaVersions ${p.crossScalaVersions.mkString(", ")}; only core may " +
          "cross-build, and only through its project matrix"
      }
      val matrix =
        if (m != "core" && ps.size > 1)
          Seq(
            s"'$m' is built by ${ps.size} projects (${ps.map(_.id).mkString(", ")}); only core may be cross-built"
          )
        else Nil
      versions ++ crossInOne ++ matrix
    }

  private def mirror(what: String, found: Option[String], expected: String): Option[String] =
    if (found.contains(expected)) None
    else Some(s"$what is ${found.getOrElse("missing")}, but project/Versions.scala pins $expected")

  private def graphViolations(internal: Map[String, Seq[String]]): Seq[String] = {
    def reach(from: String, seen: Set[String]): Set[String] =
      internal.getOrElse(from, Nil).foldLeft(seen) { (acc, d) =>
        if (acc(d)) acc else reach(d, acc + d)
      }
    val missing = modules.filterNot(internal.contains).map(m => s"module '$m' is not defined")
    val direct = internal.toSeq.sortBy(_._1).flatMap { case (p, deps) =>
      if (testSuiteProjects(p)) Nil
      else
        allowedDirect.get(p) match {
          case None => Seq(s"project '$p' is not a known module; add it to BuildPolicy first")
          case Some(ok) =>
            deps
              .filterNot(ok)
              .map { d =>
                val allowed = if (ok.isEmpty) "none" else ok.toSeq.sorted.mkString(", ")
                s"'$p' must not depend on '$d' (allowed: $allowed)"
              }
        }
    }
    val transitive = internal.keys.toSeq.sorted.flatMap { p =>
      val r = reach(p, Set.empty)
      val cyc = if (r(p)) Seq(s"dependency cycle through '$p'") else Nil
      val bad = r.intersect(forbiddenReach.getOrElse(p, Set.empty)).toSeq.sorted
      cyc ++ bad.map(b => s"'$p' transitively reaches forbidden module '$b'") ++
        r.intersect(testSuiteProjects).toSeq.map(t => s"'$p' must not depend on test suite '$t'")
    }
    missing ++ direct ++ transitive
  }

  private def libraryViolations(project: String, m: ModuleID): Seq[String] = {
    val id = s"$project: ${m.organization}:${m.name}:${m.revision}"
    val scope = scopeOf(m)
    Seq(
      if (m.revision.matches(floating)) Some(s"$id uses a floating, ranged, or snapshot version")
      else None,
      if (!Versions.ledger.values.toSet.contains(m.revision))
        Some(s"$id has a version that is not pinned in project/Versions.scala")
      else None,
      if (otherJsonLibraries(m.name)) Some(s"$id is a second JSON library; uPickle is the only one")
      else None,
      if (otherTestFrameworks(m.name))
        Some(s"$id is a second test framework; ScalaTest is the only one")
      else None,
      if (testOnlyOrgs(m.organization) && scope != "test")
        Some(s"$id is a test library and must be in Test scope (found $scope)")
      else None,
      if (loggingBackends(m.name) && scope != "runtime" && scope != "test")
        Some(s"$id is a logging backend and must be in Runtime scope (found $scope)")
      else None,
      if (platformOrgs(m.organization) && scope != "provided" && scope != "test")
        Some(s"$id is supplied by the EMR runtime and must be Provided (found $scope)")
      else None,
      if (
        project == "core" &&
        (coreForbiddenOrgPrefixes
          .exists(m.organization.startsWith) || m.name.matches(coreForbiddenName))
      ) Some(s"$id is forbidden in core (no AWS SDK, Hadoop, Spark, HTTP, or LLM client)")
      else None
    ).flatten
  }

  /** Reads `key=value` from a properties-style file. */
  def readProperty(file: File, key: String): Option[String] =
    if (!file.exists) None
    else
      IO.readLines(file)
        .map(_.trim)
        .collectFirst {
          case l if l.startsWith(key) && l.drop(key.length).trim.startsWith("=") =>
            l.drop(key.length).trim.drop(1).trim.stripPrefix("\"").stripSuffix("\"")
        }

  /**
   * Writes the repository test marker. Called by markTestRun only after buildPolicyCheck, the
   * format checks, Test/compile, module tests, and contract tests all passed in the same task.
   */
  def writeMarker(base: File): File = {
    val marker = base / ".claude" / ".last-test-run"
    IO.write(
      marker,
      s"policy, format, compile, module tests, and contract tests passed at ${java.time.Instant.now()}\n"
    )
    marker
  }
}
