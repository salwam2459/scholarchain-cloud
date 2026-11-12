// ScholarChain sbt multi-project build. Owner: build-engineer.
//
// Versions: project/Versions.scala is the single ledger. Never write a version literal here.
// Policy: project/BuildPolicy.scala (run as `buildPolicyCheck`, the first step of `sbt check`).
// Environment: this build reads no environment variables.
// The build contains no secrets, cloud endpoints, registries, or deployment steps.

import com.typesafe.sbt.packager.docker.DockerPlugin
import com.typesafe.sbt.packager.archetypes.JavaAppPackaging

ThisBuild / organization := "edu.uic.cs441.scholarchain"
ThisBuild / version := "0.1.0"
ThisBuild / scalaVersion := Versions.scala
ThisBuild / versionScheme := Some("early-semver")

// ---------------------------------------------------------------------------------------------
// Shared settings

/** ScalaTest tag excluded from every test run in `sbt check`; tests that need AWS carry it. */
val RequiresAwsTag = "scholarchain.tags.RequiresAws"

/** Compiler flags per Scala line. Scala 2.12 uses -Xsource:3 to stay close to Scala 3 syntax. */
def scalacOptionsFor(scalaVersion: String): Seq[String] = {
  val shared =
    Seq(
      "-encoding",
      "utf8",
      "-deprecation",
      "-feature",
      "-unchecked",
      "-release",
      Versions.javaRelease
    )
  CrossVersion.partialVersion(scalaVersion) match {
    case Some((2, 12)) => shared ++ Seq("-Xsource:3", "-Ywarn-unused:imports,privates,locals")
    case _             => shared :+ "-Wunused:all"
  }
}

lazy val commonSettings = Seq(
  scalacOptions ++= scalacOptionsFor(scalaVersion.value),
  // One Scala version per sbt project. core's two builds come from its project matrix.
  crossScalaVersions := Seq(scalaVersion.value),
  javacOptions ++= Seq("--release", Versions.javaRelease),
  libraryDependencies += "org.scalatest" %% "scalatest" % Versions.scalatest % Test,
  Test / testOptions ++= Seq(
    Tests.Argument(TestFrameworks.ScalaTest, "-l", RequiresAwsTag),
    Tests.Argument(TestFrameworks.ScalaTest, "-oD")
  ),
  // Feeds the per-status counts that markTestRun prints (project/TestTally.scala).
  Test / testListeners += TestTally.listener,
  publish / skip := true,
  // No scaladoc. sbt-native-packager's stage collects `packagedArtifacts` of every dependency
  // project, which includes the doc JAR, so scaladoc would run for core, storage, and rag. Nothing
  // is published, so the doc artifact is dropped and doc has no sources if invoked directly.
  Compile / packageDoc / publishArtifact := false,
  Compile / doc / sources := Seq.empty
)

/** JVM flags Spark 3.5 needs on Java 17+ (mirrors Spark's own JavaModuleOptions). */
lazy val sparkJavaModuleOptions = Seq(
  "-XX:+IgnoreUnrecognizedVMOptions",
  "--add-opens=java.base/java.lang=ALL-UNNAMED",
  "--add-opens=java.base/java.lang.invoke=ALL-UNNAMED",
  "--add-opens=java.base/java.lang.reflect=ALL-UNNAMED",
  "--add-opens=java.base/java.io=ALL-UNNAMED",
  "--add-opens=java.base/java.net=ALL-UNNAMED",
  "--add-opens=java.base/java.nio=ALL-UNNAMED",
  "--add-opens=java.base/java.util=ALL-UNNAMED",
  "--add-opens=java.base/java.util.concurrent=ALL-UNNAMED",
  "--add-opens=java.base/java.util.concurrent.atomic=ALL-UNNAMED",
  "--add-opens=java.base/jdk.internal.ref=ALL-UNNAMED",
  "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED",
  "--add-opens=java.base/sun.nio.cs=ALL-UNNAMED",
  "--add-opens=java.base/sun.security.action=ALL-UNNAMED",
  "--add-opens=java.base/sun.util.calendar=ALL-UNNAMED",
  "-Djdk.reflect.useDirectMethodHandle=false"
)

/** Forked, serial tests for modules that start Hadoop or Spark in local mode. */
lazy val platformTestSettings = Seq(
  Test / fork := true,
  Test / parallelExecution := false,
  Test / javaOptions ++= Seq("-Xmx2g") ++ sparkJavaModuleOptions
)

/**
 * Package prefix for third-party code relocated inside job JARs. EMR puts its own Hadoop and Spark
 * classpath (and any jars those bring) ahead of or beside ours; relocation keeps our copy separate.
 */
val shadedPrefix = "scholarchain.shaded"

/**
 * Fat JAR for EMR or batch submission. Provided dependencies are excluded by sbt-assembly.
 *
 * Typesafe Config is relocated to `scholarchain.shaded.typesafe.config` in every job JAR (rewriting
 * our bytecode references too), so a different Typesafe Config on the EMR classpath cannot shadow
 * or be shadowed by ours. Resources such as `scholarchain-defaults.conf` keep their names.
 */
lazy val jobAssemblySettings = Seq(
  assembly / assemblyJarName := s"scholarchain-${name.value}-${version.value}.jar",
  assembly / assemblyShadeRules := Seq(
    ShadeRule.rename("com.typesafe.config.**" -> s"$shadedPrefix.typesafe.config.@1").inAll
  ),
  assembly / assemblyMergeStrategy := {
    case "module-info.class"                   => MergeStrategy.discard
    case x if x.endsWith("/module-info.class") => MergeStrategy.discard
    case x =>
      val fallback = (assembly / assemblyMergeStrategy).value
      fallback(x)
  }
)

lazy val slf4jApi = "org.slf4j" % "slf4j-api" % Versions.slf4j
lazy val logbackRuntime = "ch.qos.logback" % "logback-classic" % Versions.logback % Runtime

// ---------------------------------------------------------------------------------------------
// Modules (dependency boundaries: CLAUDE.md; enforced by buildPolicyCheck)

// core cross-builds: Scala 3 for every Scala 3 module, Scala 2.12 for sparkAnalytics (EMR Spark).
// Shared sources must compile on both: no enums, given/using, opaque types, or other Scala 3-only
// syntax in modules/core/src/*/scala. Version-specific code may go in src/*/scala-3 or scala-2.12.
lazy val core = (projectMatrix in file("modules/core"))
  .settings(commonSettings)
  .settings(
    name := "core",
    libraryDependencies ++= Seq(
      "com.lihaoyi" %% "upickle" % Versions.upickle,
      "com.typesafe" % "config" % Versions.typesafeConfig
    )
  )
  .jvmPlatform(scalaVersions = Seq(Versions.scala, Versions.scala212))

/**
 * The core build for the given Scala version (a def, so sbt does not register a second project).
 */
def coreFor(scalaVersion: String): Project = core.jvm(scalaVersion)

lazy val hadoop = (project in file("modules/hadoop"))
  .dependsOn(coreFor(Versions.scala))
  .settings(commonSettings, platformTestSettings, jobAssemblySettings)
  .settings(
    name := "hadoop",
    libraryDependencies ++= Seq(
      "org.apache.hadoop" % "hadoop-client-api" % Versions.hadoop % Provided,
      "org.apache.hadoop" % "hadoop-client-runtime" % Versions.hadoop % Provided,
      // Shaded companion of the two client JARs: MiniDFSCluster and MiniYARNCluster for local
      // integration tests. Test scope only, so it never reaches Compile or the job JAR. The
      // unshaded hadoop-minicluster would add a second, unshaded Hadoop (Guava, Jackson, Jetty).
      "org.apache.hadoop" % "hadoop-client-minicluster" % Versions.hadoop % Test
    )
  )

lazy val entityResolution = (project in file("modules/entity-resolution"))
  .dependsOn(coreFor(Versions.scala))
  .settings(commonSettings, jobAssemblySettings)
  .settings(
    name := "entity-resolution",
    libraryDependencies ++= Seq(slf4jApi, logbackRuntime)
  )

/**
 * Spark SQL as the EMR runtime supplies it (Provided). Shared by every Scala 2.12 Spark project.
 */
lazy val sparkSqlProvided = "org.apache.spark" %% "spark-sql" % Versions.spark % Provided

// sparkAnalytics is the one Scala 2.12 module: EMR 7.x runs Spark 3.5.x on Scala 2.12.
lazy val sparkAnalytics = (project in file("modules/spark"))
  .dependsOn(coreFor(Versions.scala212))
  .settings(commonSettings, platformTestSettings, jobAssemblySettings)
  .settings(
    name := "spark-analytics",
    scalaVersion := Versions.scala212,
    libraryDependencies += sparkSqlProvided,
    // EMR's Spark supplies the Scala 2.12 library; the job JAR must not bundle a second copy.
    assemblyPackageScala / assembleArtifact := false
  )

/**
 * AWS SDK for Java v2 service clients for the storage adapters (Compile scope), including
 * bedrockruntime for the Titan Embed Text v2 embedding adapter (InvokeModel). Every service module
 * inherits apache5-client and netty-nio-client (runtime scope) from the SDK `services` parent POM.
 * They are excluded so that the only HTTP client on the classpath is the synchronous
 * url-connection-client (JDK HttpURLConnection, no extra transitive libraries). Credentials come
 * from the SDK default provider chain at run time; the build sets none.
 */
lazy val awsSdkHttpClientExclusions = Seq(
  ExclusionRule("software.amazon.awssdk", "apache5-client"),
  ExclusionRule("software.amazon.awssdk", "apache-client"),
  ExclusionRule("software.amazon.awssdk", "netty-nio-client")
)

lazy val awsSdkStorage: Seq[ModuleID] =
  Seq("s3", "dynamodb", "neptunedata", "s3vectors", "bedrockruntime").map { service =>
    ("software.amazon.awssdk" % service % Versions.awsSdkV2)
      .excludeAll(awsSdkHttpClientExclusions: _*)
  } :+ ("software.amazon.awssdk" % "url-connection-client" % Versions.awsSdkV2)

lazy val storage = (project in file("modules/storage"))
  .dependsOn(coreFor(Versions.scala))
  .settings(commonSettings)
  .settings(
    name := "storage",
    libraryDependencies ++= slf4jApi +: awsSdkStorage
  )

lazy val rag = (project in file("modules/rag"))
  .dependsOn(coreFor(Versions.scala), storage)
  .settings(commonSettings)
  .settings(
    name := "rag",
    libraryDependencies += slf4jApi
  )

lazy val services = (project in file("modules/services"))
  .dependsOn(coreFor(Versions.scala), rag, storage)
  .enablePlugins(JavaAppPackaging, DockerPlugin)
  .settings(commonSettings)
  .settings(
    name := "services",
    libraryDependencies ++= Seq(slf4jApi, logbackRuntime),
    // Container image: pinned JRE, non-root user, percentage-based heap. No registry is set here;
    // tagging and pushing to ECR belong to the source-controlled scripts (infra-engineer).
    dockerBaseImage := Versions.javaRuntimeImage,
    Docker / packageName := "scholarchain-services",
    Docker / daemonUser := "scholarchain",
    Docker / daemonUserUid := Some("10001"),
    Docker / daemonGroup := "scholarchain",
    Docker / daemonGroupGid := Some("10001"),
    dockerUpdateLatest := false,
    Universal / javaOptions ++= Seq(
      "-J-XX:InitialRAMPercentage=50.0",
      "-J-XX:MaxRAMPercentage=75.0",
      "-J-XX:+ExitOnOutOfMemoryError"
    )
  )

// ---------------------------------------------------------------------------------------------
// Cross-module test suites (tests/**, owned by test-engineer). Nothing depends on them.

// Scala 3 suite: it cannot put the Scala 2.12 sparkAnalytics on its classpath. Spark outputs are
// checked through the versioned file contracts in core.
lazy val contractTests = (project in file("tests/contracts"))
  .dependsOn(coreFor(Versions.scala), hadoop, entityResolution, storage, rag, services)
  .settings(commonSettings)
  .settings(name := "contract-tests")

// Scala 2.12 suite: hand-checkable Spark fixture tests against sparkAnalytics (and through it the
// Scala 2.12 build of core). Same Spark dependency and forked, serial Spark test JVM as the module.
lazy val sparkFixtureTests = (project in file("tests/spark-fixtures"))
  .dependsOn(sparkAnalytics)
  .settings(commonSettings, platformTestSettings)
  .settings(
    name := "spark-fixture-tests",
    scalaVersion := Versions.scala212,
    libraryDependencies += sparkSqlProvided
  )

/** The cross-module suites run by `awsFreeContractTests` and `markTestRun`. */
lazy val testSuiteProjects: Seq[ProjectReference] =
  Seq[ProjectReference](contractTests, sparkFixtureTests)

// ---------------------------------------------------------------------------------------------
// Root, policy, and the definition of done

lazy val moduleProjects: Seq[ProjectReference] =
  core.projectRefs ++ Seq[ProjectReference](
    hadoop,
    entityResolution,
    sparkAnalytics,
    storage,
    rag,
    services
  )

lazy val buildPolicyCheck =
  taskKey[Unit]("Checks module boundaries, dependency scopes, pinning, and ledger mirrors.")
lazy val moduleTests =
  taskKey[Unit]("Runs the tests of the seven application modules (both core builds).")
lazy val awsFreeContractTests =
  taskKey[Unit](
    s"Runs tests/contracts and tests/spark-fixtures, excluding tests tagged $RequiresAwsTag."
  )
lazy val markTestRun = taskKey[Unit](
  "Runs policy, format checks, Test/compile, module and contract tests; then writes .claude/.last-test-run."
)

/** Every project in the build, including the root and both core builds. */
lazy val everyProject = ScopeFilter(inAnyProject)

lazy val root = (project in file("."))
  .aggregate((moduleProjects ++ testSuiteProjects): _*)
  .settings(
    name := "scholarchain",
    publish / skip := true,
    buildPolicyCheck := {
      val log = streams.value.log
      val base = (ThisBuild / baseDirectory).value
      val edges = buildDependencies.value.classpath.toSeq.map { case (ref, deps) =>
        ref.project -> deps.map(_.project.project)
      }.toMap
      val projects = Def
        .task {
          BuildPolicy.ProjectInfo(
            thisProject.value.id,
            // Location = parent of src/. sbt-projectmatrix gives each core build a synthetic
            // baseDirectory under .sbt/matrix but points src/ at modules/core/src.
            IO.relativize((ThisBuild / baseDirectory).value, sourceDirectory.value.getParentFile)
              .getOrElse(sourceDirectory.value.getParent)
              .replace('\\', '/'),
            scalaVersion.value,
            crossScalaVersions.value,
            libraryDependencies.value
          )
        }
        .all(ScopeFilter(inAnyProject))
        .value
      val found = BuildPolicy.violations(
        projects,
        edges,
        BuildPolicy.readProperty(base / "project" / "build.properties", "sbt.version"),
        BuildPolicy.readProperty(base / ".scalafmt.conf", "version")
      )
      found.foreach(v => log.error(s"build policy: $v"))
      if (found.nonEmpty) sys.error(s"buildPolicyCheck failed with ${found.size} violation(s)")
      log.info("build policy: OK")
    },
    moduleTests := (Test / test).all(ScopeFilter(inProjects(moduleProjects: _*))).value,
    awsFreeContractTests :=
      (Test / test).all(ScopeFilter(inProjects(testSuiteProjects: _*))).value,
    // markTestRun runs every step of `check` itself, in order, and writes the marker only when all
    // of them pass. So `sbt markTestRun` on its own cannot write the marker for a build with a
    // policy violation, misformatted sources, compile errors, or failing tests. The tests are
    // invoked directly (not through moduleTests or awsFreeContractTests), so overriding those keys
    // does not skip them.
    // What it does NOT protect against: a deliberate in-session override of the tasks it calls
    // (for example `set markTestRun := ...`, or redefining test/scalafmtCheckAll with `set`), or
    // `eval`/consoleProject. Those are build edits; the hooks and code review are the fence there.
    markTestRun := Def
      .sequential(
        buildPolicyCheck,
        Def.task((Compile / scalafmtSbtCheck).all(everyProject).value),
        Def.task(scalafmtCheckAll.all(everyProject).value),
        Def.task((Test / compile).all(everyProject).value),
        Def.task(TestTally.reset()),
        Def.task((Test / test).all(ScopeFilter(inProjects(moduleProjects: _*))).value),
        Def.task((Test / test).all(ScopeFilter(inProjects(testSuiteProjects: _*))).value),
        Def.task {
          val log = streams.value.log
          val tagged = (Test / unmanagedSources)
            .all(everyProject)
            .value
            .flatten
            .distinct
            .count(f => IO.read(f).contains(RequiresAwsTag.split('.').last))
          log.info(TestTally.summary)
          log.info(
            s"excluded by tag $RequiresAwsTag: not counted (ScalaTest drops them before running); " +
              s"$tagged test source file(s) reference ${RequiresAwsTag.split('.').last}"
          )
          val marker = BuildPolicy.writeMarker((ThisBuild / baseDirectory).value)
          log.info(s"all check steps passed; updated $marker")
        }
      )
      .value
  )

// ---------------------------------------------------------------------------------------------
// Aliases

addCommandAlias("fmt", "; scalafmtSbt; scalafmtAll")
addCommandAlias(
  "check",
  "; buildPolicyCheck; scalafmtSbtCheck; scalafmtCheckAll; Test/compile; markTestRun"
)
addCommandAlias(
  "packageJobs",
  "; hadoop/assembly; entityResolution/assembly; sparkAnalytics/assembly"
)
addCommandAlias("dockerLocal", "; services/Docker/publishLocal")
