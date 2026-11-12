/**
 * ScholarChain version ledger: the single place where every dependency, plugin, tool, and runtime
 * image version is pinned.
 *
 * Ownership (docs/agents.md section 4): build-engineer owns the structure (adds and removes
 * entries); dependency-updater may change only the string literal of an existing entry.
 *
 * This file is compiled twice: by the meta-build (visible to build.sbt) and by the meta-meta-build
 * through project/project/build.sbt (visible to project/plugins.sbt). It must therefore stay plain
 * Scala 2.12 source with no imports.
 *
 * Mirrors that cannot read this file are checked against it by `buildPolicyCheck`:
 * project/build.properties (sbt.version) and .scalafmt.conf (version).
 */
object Versions {

  // ---- Toolchain
  val sbt = "1.11.7"
  val scala = "3.3.6" // Scala 3 LTS line: every module except sparkAnalytics
  val scala212 = "2.12.18" // EMR 7.x Spark runtime line: sparkAnalytics and core's second build
  val javaRelease = "17" // bytecode target; EMR 7.x runs Amazon Corretto 17
  val scalafmt = "3.9.4"

  // ---- sbt plugins
  val sbtScalafmt = "2.5.5"
  val sbtAssembly = "2.3.1"
  val sbtNativePackager = "1.11.1"
  val sbtProjectMatrix = "0.11.0" // cross-builds core for Scala 3 and Scala 2.12

  // ---- Libraries (project-wide)
  val upickle = "4.1.0" // the one JSON library; published for Scala 2.12 and Scala 3
  val scalatest = "3.2.19" // the one test framework
  val slf4j = "2.0.17" // logging API
  val logback = "1.5.18" // logging backend, Runtime scope only
  val typesafeConfig = "1.4.3" // HOCON configuration loader (plain Java); core, both Scala builds

  // ---- AWS SDK for Java v2 (storage only). One release for every software.amazon.awssdk artifact
  // (s3, dynamodb, neptunedata, s3vectors, bedrockruntime, url-connection-client); they must stay
  // identical.
  val awsSdkV2 = "2.57.11"

  // ---- Runtime-supplied platforms (Provided scope)
  // One Hadoop release for every Hadoop artifact: hadoop-client-api and hadoop-client-runtime
  // (Provided) and hadoop-client-minicluster (Test, MiniDFSCluster and MiniYARNCluster/MiniMRYarn
  // Cluster). The three shaded artifacts are built to be used together and must stay identical.
  val hadoop = "3.4.1"
  val spark = "3.5.6" // Scala 2.12 artifacts, matching the EMR 7.x Spark 3.5.x runtime

  // ---- Container runtime image for services (pinned JRE tag, never "latest")
  val javaRuntimeImage = "eclipse-temurin:21.0.8_9-jre-noble"

  /**
   * Every pinned value, by name. `buildPolicyCheck` rejects any library dependency whose revision
   * is not one of these values.
   */
  val ledger: Map[String, String] = Map(
    "sbt" -> sbt,
    "scala" -> scala,
    "scala212" -> scala212,
    "javaRelease" -> javaRelease,
    "scalafmt" -> scalafmt,
    "sbtScalafmt" -> sbtScalafmt,
    "sbtAssembly" -> sbtAssembly,
    "sbtNativePackager" -> sbtNativePackager,
    "sbtProjectMatrix" -> sbtProjectMatrix,
    "upickle" -> upickle,
    "scalatest" -> scalatest,
    "slf4j" -> slf4j,
    "logback" -> logback,
    "typesafeConfig" -> typesafeConfig,
    "awsSdkV2" -> awsSdkV2,
    "hadoop" -> hadoop,
    "spark" -> spark,
    "javaRuntimeImage" -> javaRuntimeImage
  )
}
