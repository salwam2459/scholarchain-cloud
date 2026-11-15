package scholarchain.tests.automation

import java.lang.reflect.Modifier
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}

import scala.jdk.CollectionConverters.*

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.services.ingestion.Command
import scholarchain.services.runtime.LoaderCommand

/**
 * Phase 13 static contract checks of the operational automation (owner of the code under test:
 * infra-engineer, the scripts and infra trees; the launcher contract is service-engineer's,
 * WO-13-01). The files are READ only: no script under `scripts/` is executed by this suite
 * (docs/agents.md section 6), nothing calls AWS, and no Terraform command runs.
 *
 * Requirements:
 *   - R-P13-SH-STRICT: every executable top-level `.sh` under `scripts` starts with a bash shebang
 *     and its first command is the repository strict mode `set -euo pipefail` (or
 *     `set -Eeuo pipefail`).
 *   - R-P13-SH-APPLY: `terraform apply` appears as a command only in `deploy.sh` (the approved,
 *     checksum-verified saved plan) and `lib/terraform-cleanup.sh` (the saved destroy plan of the
 *     human-only `cleanup.sh`, after the typed confirmation); both apply a saved plan file only,
 *     never with -auto-approve, -destroy, -target, -replace, or -var. `plan.sh` never applies, and
 *     no script runs `terraform destroy`.
 *   - R-P13-SH-AWS-TIMEOUT: every local `aws` CLI invocation runs under `timeout`.
 *   - R-P13-TF-WORKLOADS: the course and prod workload commands are exactly ["-main", <class>] with
 *     the class each workload must run, every class exists in modules/services with a static main,
 *     the compute module's precondition map agrees, and the Step Functions loader and ingestion
 *     commands build argument lists the entry points accept.
 *   - R-P13-SMOKE-BOUND: the smoke test's query timeout bound fits the template's sync timeout.
 */
class AutomationStaticContractSpec extends AnyFunSuite {

  private val Root: Path = {
    val start = Paths.get("").toAbsolutePath
    Iterator
      .iterate(start)(_.getParent)
      .takeWhile(_ != null)
      .find(p =>
        Files.isRegularFile(p.resolve("build.sbt")) && Files.isDirectory(p.resolve("scripts"))
      )
      .getOrElse(throw new AssertionError(s"repository root not found from $start"))
  }

  private def read(p: Path): String = Files.readString(p, StandardCharsets.UTF_8)
  private def rel(p: Path): String = Root.relativize(p).toString.replace('\\', '/')

  private def shellFiles(dir: Path): Vector[Path] =
    Files
      .list(dir)
      .iterator()
      .asScala
      .filter(p => p.toString.endsWith(".sh"))
      .toVector
      .sortBy(_.toString)

  private val TopLevel: Vector[Path] = shellFiles(Root.resolve("scripts"))
  private val Libraries: Vector[Path] = shellFiles(Root.resolve("scripts").resolve("lib"))
  private val AllShell: Vector[Path] = TopLevel ++ Libraries

  /**
   * True when `text`, scanned as bash, has an unquoted `#` that begins a word, so the rest of the
   * physical line is a comment. Quotes and backslash escapes are honoured, so `"a # b"`, `'#'`,
   * `\#`, `$#`, and `${#arr[@]}` are not comments.
   */
  private def endsInComment(text: String): Boolean = {
    var single = false
    var double = false
    var comment = false
    var i = 0
    while (i < text.length && !comment) {
      val c = text.charAt(i)
      if (single) { if (c == '\'') single = false }
      else if (c == '\\') i += 1 // the next character is escaped (unquoted or in double quotes)
      else if (double) { if (c == '"') double = false }
      else if (c == '\'') single = true
      else if (c == '"') double = true
      else if (c == '#' && (i == 0 || " \t;&|()<>".indexOf(text.charAt(i - 1).toInt) >= 0))
        comment = true
      i += 1
    }
    comment
  }

  /**
   * Physical lines joined across trailing backslashes; (first line number, text).
   *
   * Phase 13 (WO-13-26, code-reviewer WO-13-24 finding 5): a line whose trailing backslash is
   * inside a comment (a whole-line comment, or code followed by an unquoted `#`) is NOT joined. In
   * bash a comment ends at the newline and the backslash is part of the comment, so the next line
   * is a command of its own. Joining it hid that command from every rule below, because `code` then
   * dropped the joined line as a comment.
   */
  private def logicalLines(text: String): Vector[(Int, String)] =
    joined(text, honourComments = true)

  /**
   * The joiner before WO-13-26 (every trailing backslash joins, comments included). It is kept ONLY
   * as the in-test mutation control of the scanner self-tests, which assert that each rule misses
   * the hidden line under it and flags the line under [[logicalLines]]. No rule over the real
   * scripts uses it.
   */
  private def legacyLogicalLines(text: String): Vector[(Int, String)] =
    joined(text, honourComments = false)

  private def joined(text: String, honourComments: Boolean): Vector[(Int, String)] = {
    val out = Vector.newBuilder[(Int, String)]
    var buf = new StringBuilder
    var start = 0
    text.split("\n", -1).iterator.zipWithIndex.foreach { case (raw, i) =>
      val l = raw.stripSuffix("\r")
      if (buf.isEmpty) start = i + 1
      val continues =
        l.endsWith("\\") && !(honourComments && endsInComment(buf.toString + l))
      if (continues) buf ++= l.dropRight(1) + " "
      else { buf ++= l; out += ((start, buf.toString)); buf = new StringBuilder }
    }
    if (buf.nonEmpty) out += ((start, buf.toString))
    out.result()
  }

  private type Lines = String => Vector[(Int, String)]

  /** Drops blank logical lines and whole-line comments. */
  private def commentFree(lines: Vector[(Int, String)]): Vector[(Int, String)] =
    lines.filter { case (_, l) => l.trim.nonEmpty && !l.trim.startsWith("#") }

  /** Lines that are code: not blank, not a whole-line comment. */
  private def code(text: String): Vector[(Int, String)] = commentFree(logicalLines(text))

  /** `code` under the pre-WO-13-26 joiner: the mutation control of the scanner self-tests. */
  private val LegacyCode: Lines = t => commentFree(legacyLogicalLines(t))

  /** (repository-relative name, text) of each file. */
  private def named(ps: Vector[Path]): Vector[(String, String)] = ps.map(p => rel(p) -> read(p))

  // ------------------------------------------------------------------ strict mode

  test("R-P13-SH-STRICT: every executable script starts in strict mode") {
    assert(TopLevel.size >= 10, s"expected the Phase 13 script set, found ${TopLevel.map(rel)}")
    val strict = "^set -E?euo pipefail\\s*$".r
    val problems = TopLevel.flatMap { p =>
      val text = read(p)
      val shebang = text.linesIterator.nextOption().getOrElse("")
      val first = code(text).headOption
      Vector(
        Option.when(!shebang.matches("#!\\s*/usr/bin/env bash\\s*|#!\\s*/bin/bash\\s*"))(
          s"${rel(p)}: shebang '$shebang' is not bash"
        ),
        Option.when(!first.exists { case (_, l) => strict.matches(l.trim) })(
          s"${rel(p)}: first command is '${first.map(_._2.trim).getOrElse("<none>")}' (line ${first.map(_._1).getOrElse(0)}), not 'set -euo pipefail'"
        )
      ).flatten
    }
    assert(problems.isEmpty, problems.mkString("\n"))
  }

  /**
   * R-P13-SH-STRICT: 'set +e' never undone, or nounset or pipefail disabled; one line per finding.
   */
  private def strictOffProblems(files: Vector[(String, String)], codeOf: Lines): Vector[String] =
    files.flatMap { case (name, text) =>
      val lines = codeOf(text).map(_._2.trim)
      lines.zipWithIndex.collect {
        case (l, _) if l.matches("set \\+[a-zA-Z]*u.*|set \\+o pipefail.*") =>
          s"$name: '$l' disables nounset or pipefail"
        case (l, i)
            if l.matches("set \\+e\\s*") && !lines
              .drop(i + 1)
              .exists(_.matches("set -e\\s*|.*\\bset -e\\b.*")) =>
          s"$name: 'set +e' at statement $i is never undone"
      }
    }

  test("R-P13-SH-STRICT: no script or library turns strict mode off for good") {
    // A deliberate 'set +e' to capture an exit code is allowed only when 'set -e' follows it.
    val problems = strictOffProblems(named(AllShell), code)
    assert(problems.isEmpty, problems.mkString("\n"))
  }

  // ------------------------------------------------------------------ terraform apply

  private val TfCommand = "(^|[\\s;&|(])(terraform|dc_tf)\\s".r
  private def tfVerbLines(
      verb: String,
      files: Vector[(String, String)] = named(AllShell),
      codeOf: Lines = code
  ): Vector[(String, Int, String)] =
    files.flatMap { case (name, text) =>
      codeOf(text).collect {
        case (n, l)
            if TfCommand.findFirstIn(l).nonEmpty && l.matches(s".*\\s$verb(\\s.*|$$)") &&
              !l.trim.matches("(sc_note|sc_warn|sc_die|dc_fail|dc_ok|dc_step|printf|echo)\\b.*") =>
          (name, n, l)
      }
    }

  test(
    "R-P13-SH-APPLY: terraform apply runs only in deploy.sh and the human-only cleanup library"
  ) {
    val applies = tfVerbLines("apply")
    val files = applies.map { case (f, _, _) => f }.distinct.sorted
    assert(
      files == Vector("scripts/deploy.sh", "scripts/lib/terraform-cleanup.sh"),
      "apply found in: " + applies
        .map { case (f, n, l) => s"$f:$n ${l.trim}" }
        .mkString("; ")
    )
    applies.foreach { case (f, n, l) =>
      assert(
        "apply\\s+(-input=false\\s+|-no-color\\s+|-lock-timeout=[0-9]+s\\s+)*\"\\$plan_file\"".r
          .findFirstIn(l)
          .nonEmpty,
        s"$f:$n applies something other than a saved plan file: ${l.trim}"
      )
      Vector("-auto-approve", "-destroy", "-target", "-replace", "-var", "-refresh-only").foreach {
        flag =>
          assert(!l.contains(flag), s"$f:$n uses $flag: ${l.trim}")
      }
    }
    assert(tfVerbLines("destroy").isEmpty, tfVerbLines("destroy").map(_._3).mkString("\n"))
    AllShell.foreach(p =>
      assert(!read(p).contains("-auto-approve"), s"${rel(p)} mentions -auto-approve")
    )
  }

  test("R-P13-SH-APPLY: plan.sh never applies; it saves the plan and prints applied=no") {
    val plan = read(Root.resolve("scripts/plan.sh"))
    val applyLines = code(plan).filter { case (_, l) => "\\bapply\\b".r.findFirstIn(l).nonEmpty }
    assert(
      applyLines.forall { case (_, l) => !l.contains("terraform") && !l.contains("dc_tf") },
      applyLines.mkString("\n")
    )
    assert(
      code(plan).exists { case (_, l) => l.contains("plan") && l.contains("-out") },
      "no plan -out"
    )
    assert(plan.contains("applied=no"), "plan.sh does not state applied=no in its DONE line")
  }

  test(
    "R-P13-SH-APPLY: deploy.sh applies only after the clean-tree, checksum, and approval gates"
  ) {
    val lines = code(read(Root.resolve("scripts/deploy.sh")))
    def first(re: String): Int =
      lines
        .collectFirst { case (n, l) if l.matches(re) => n }
        .getOrElse(fail(s"deploy.sh: no line matching $re"))
    val apply = first(".*dc_tf .* apply .*\"\\$plan_file\".*")
    val gates = Vector(
      "clean tree" -> first("\\s*dc_require_clean_tree\\s*"),
      "checksum" -> first(".*\\$actual_sha\" = \"\\$approved_sha\".*sc_die.*"),
      "human approval" -> first("\\s*dc_plan_approval .*"),
      "account identity" -> first(".*sts get-caller-identity.*")
    )
    gates.foreach { case (what, n) =>
      assert(n < apply, s"deploy.sh: the $what gate (line $n) is after APPLY (line $apply)")
    }
    // the verified copy is what is applied: plan_file is assigned once, before the checksum
    val assigns = lines.filter { case (_, l) => l.trim.startsWith("plan_file=") }
    assert(assigns.size == 1 && assigns.head._1 < gates(1)._2, assigns)
  }

  test("R-P13-SH-APPLY: the cleanup destroy applies only after the typed confirmation") {
    val lines = code(read(Root.resolve("scripts/lib/terraform-cleanup.sh")))
    val apply = lines.collectFirst {
      case (n, l) if l.contains("dc_tf") && l.contains(" apply ") => n
    }.get
    val confirm = lines.collectFirst { case (n, l) if l.contains("\"$answer\" = \"$phrase\"") => n }
    assert(confirm.exists(_ < apply), s"confirmation $confirm, apply $apply")
    val sourcedBy = TopLevel.filter(p => read(p).contains("lib/terraform-cleanup.sh")).map(rel)
    assert(
      sourcedBy == Vector("scripts/cleanup.sh"),
      s"terraform-cleanup.sh is sourced by $sourcedBy"
    )
    val executors = read(Root.resolve("docs/agents.md")).linesIterator
      .find(_.startsWith("| `scripts/cleanup.sh`"))
      .getOrElse(fail("docs/agents.md has no cleanup.sh executor row"))
    assert(executors.contains("`human`") && executors.contains("deny"), executors)
  }

  // ------------------------------------------------------------------ aws timeouts

  /** Lines whose first word only prints or reports text (a quoted 'aws ...' there is a message). */
  private val Reporters =
    "(sc_note|sc_warn|sc_die|sc_step|dc_fail|dc_ok|dc_step|printf|echo|problem|refuse|check_fail|fail_line)"

  private val AwsCall = "(^|[\\s;&|(`$\"])aws\\s+(--[a-z]|[a-z0-9])".r

  /** R-P13-SH-AWS-TIMEOUT: (offenders, EMR step definitions holding on-cluster aws calls). */
  private def awsOffenders(
      files: Vector[(String, String)],
      codeOf: Lines
  ): (Vector[String], Vector[String]) = {
    val remoteSteps = Vector.newBuilder[String]
    val offenders = files.flatMap { case (name, text) =>
      codeOf(text).flatMap { case (n, l) =>
        val t = l.trim
        AwsCall.findAllMatchIn(l).toVector.flatMap { m =>
          val at = m.start + m.group(1).length
          val before = l.substring(0, at)
          val after = l.substring(at)
          if (after.matches("aws\\s+--version.*")) None // local, no network
          else if (t.matches(s"$Reporters\\b.*") && !before.contains("$(")) None
          else if (t.matches("(for \\w+ in|dc_require_tools|command -v)\\b.*")) None
          else if (t.startsWith("step_json ")) { remoteSteps += s"$name:$n"; None }
          else if ("\\btimeout\\b".r.findFirstIn(before).nonEmpty) None
          else Some(s"$name:$n ${t.take(160)}")
        }
      }
    }
    (offenders, remoteSteps.result())
  }

  test("R-P13-SH-AWS-TIMEOUT: every local aws CLI invocation runs under timeout") {
    val (offenders, remoteSteps) = awsOffenders(named(AllShell), code)
    assert(offenders.isEmpty, "aws without timeout:\n" + offenders.mkString("\n"))
    // Sanity: the wrappers exist and are used, so the scan is looking at real calls.
    val calls = AllShell.map(p => AwsCall.findAllIn(read(p)).size).sum
    assert(calls >= 10, s"only $calls aws invocations found; the scan is broken")
    info(
      s"EMR step definitions holding on-cluster 'aws s3 cp' (not local calls): ${remoteSteps.mkString(", ")}"
    )
  }

  // ------------------------------------------------------------------ scanner self-tests

  /**
   * In-memory fixtures of the code-reviewer WO-13-24 finding 5 trick: a comment whose physical line
   * ends in a backslash, then on line 4 the forbidden command, which bash really runs.
   */
  private val Trailing = "fixture/trailing-comment.sh"
  private def hidden(forbidden: String): Vector[(String, String)] = {
    val head = "#!/usr/bin/env bash\nset -euo pipefail\n"
    Vector(
      "fixture/whole-line-comment.sh" -> s"$head# apply the saved plan \\\n$forbidden\n",
      "fixture/indented-comment.sh" -> s"$head  # see the note \\\n$forbidden\n",
      "fixture/crlf-comment.sh" ->
        s"#!/usr/bin/env bash\r\nset -euo pipefail\r\n# see the note \\\r\n$forbidden\r\n",
      Trailing -> s"${head}x=1 # see \\\n$forbidden\n"
    )
  }

  test(
    "R-P13-SH-APPLY (scanner self-test): an apply hidden after a comment ending in \\ is flagged"
  ) {
    val forbidden = "terraform apply -auto-approve tfplan"
    val files = hidden(forbidden)
    val expected = files.map { case (f, _) => (f, 4, forbidden) }
    assert(tfVerbLines("apply", files, code) == expected)
    // Mutation control: the pre-WO-13-26 joiner misses every whole-line case (and misattributes
    // the trailing case to the comment line), so this test fails against the old behaviour.
    val legacy = tfVerbLines("apply", files, LegacyCode)
    assert(legacy != expected && legacy.forall(_._1 == Trailing), legacy)
  }

  test(
    "R-P13-SH-AWS-TIMEOUT (scanner self-test): an aws call hidden after a comment ending in \\"
  ) {
    val forbidden = "aws s3 ls s3://fixture-bucket"
    val files = hidden(forbidden)
    val expected = files.map { case (f, _) => s"$f:4 $forbidden" }
    assert(awsOffenders(files, code)._1 == expected)
    val legacy = awsOffenders(files, LegacyCode)._1
    assert(legacy != expected && legacy.forall(_.startsWith(Trailing + ":")), legacy)
    // No false positive: the same call under timeout is accepted.
    assert(awsOffenders(hidden("timeout 30 " + forbidden), code)._1.isEmpty)
  }

  test("R-P13-SH-STRICT (scanner self-test): a set +e hidden after a comment ending in \\") {
    val files = hidden("set +e")
    val flagged = strictOffProblems(files, code)
    assert(flagged.map(_.takeWhile(_ != ':')) == files.map(_._1), flagged)
    assert(flagged.forall(_.contains("'set +e' at statement")), flagged)
    assert(strictOffProblems(files, LegacyCode).isEmpty, "control: the old joiner hides set +e")
    // No false positive: a set +e that is undone is accepted.
    assert(strictOffProblems(hidden("set +e\nrc=$?\nset -e"), code).isEmpty)
  }

  test("R-P13-SH (scanner self-test): real continuations stay joined; quoted hashes are code") {
    def norm(t: String): Vector[(Int, String)] =
      code(t).map { case (n, l) => (n, l.trim.split("\\s+").mkString(" ")) }
    assert(norm("foo \\\n  --bar\n") == Vector(1 -> "foo --bar"))
    assert(norm("foo \\\r\n  --bar\r\n") == Vector(1 -> "foo --bar"))
    assert(norm("echo \"a # b\" \\\n  --x\n") == Vector(1 -> "echo \"a # b\" --x"))
    assert(norm("echo 'a # b' \\\n  --x\n") == Vector(1 -> "echo 'a # b' --x"))
    assert(norm("echo \\# \\\n  --x\n") == Vector(1 -> "echo \\# --x"))
    assert(norm("n=${#arr[@]} \\\n  --x\n") == Vector(1 -> "n=${#arr[@]} --x"))
    assert(norm("echo $# \\\n  --x\n") == Vector(1 -> "echo $# --x"))
    // A comment that starts on a continued line ends the statement at its own newline.
    assert(norm("a=1 \\\n  b=2 # note \\\nc=3\n") == Vector(1 -> "a=1 b=2 # note \\", 3 -> "c=3"))
    // A real continuation of a forbidden command is still seen by the rule.
    val split = Vector(
      "fixture/split.sh" -> "#!/bin/bash\nset -euo pipefail\nterraform \\\n  apply -auto-approve tfplan\n"
    )
    assert(
      tfVerbLines("apply", split, code).map(t => (t._1, t._2)) == Vector("fixture/split.sh" -> 3)
    )
  }

  // ------------------------------------------------------------------ terraform workloads

  private val MainClass: Map[String, String] = Map(
    "api" -> "scholarchain.services.runtime.ApiServerMain",
    "loader" -> "scholarchain.services.runtime.LoaderMain",
    "ingestion" -> "scholarchain.services.ingestion.EmbeddingIngestionMain"
  )

  private def workloads(tfvars: Path): Map[String, Vector[String]] = {
    val re = "(?m)^\\s*(api|ingestion|loader)\\s*=\\s*\\{[^}\\n]*?command\\s*=\\s*\\[([^\\]]*)\\]".r
    re.findAllMatchIn(read(tfvars))
      .map(m => m.group(1) -> "\"([^\"]*)\"".r.findAllMatchIn(m.group(2)).map(_.group(1)).toVector)
      .toMap
  }

  test("R-P13-TF-WORKLOADS: course and prod commands are exactly -main <the workload's class>") {
    Vector("course/course.tfvars", "prod/prod.tfvars").foreach { f =>
      val w = workloads(Root.resolve("infra/terraform/environments").resolve(f))
      assert(w.keySet == MainClass.keySet, s"$f workloads ${w.keySet}")
      w.foreach { case (k, cmd) =>
        assert(cmd == Vector("-main", MainClass(k)), s"$f $k command $cmd")
      }
    }
  }

  test("R-P13-TF-WORKLOADS: every workload class exists in modules/services with a static main") {
    MainClass.values.foreach { c =>
      val cls = Class.forName(c)
      val m = cls.getMethod("main", classOf[Array[String]])
      assert(Modifier.isStatic(m.getModifiers) && Modifier.isPublic(m.getModifiers), c)
      assert(m.getReturnType == java.lang.Void.TYPE, c)
    }
  }

  test("R-P13-TF-WORKLOADS: the compute precondition map names the same classes; no entryPoint") {
    val compute = read(Root.resolve("infra/terraform/modules/compute/main.tf"))
    MainClass.foreach { case (k, c) =>
      assert(
        s"(?m)^\\s*$k\\s*=\\s*\"\\Q$c\\E\"".r.findFirstIn(compute).nonEmpty,
        s"compute: $k -> $c"
      )
    }
    assert(!compute.contains("entryPoint"), "an entryPoint override would break the -main launcher")
    assert(
      compute.contains("command   = each.value.command") || compute.contains(
        "command = each.value.command"
      )
    )
  }

  test("R-P13-TF-WORKLOADS: the Step Functions loader command is accepted by LoaderMain") {
    val wf = read(Root.resolve("infra/terraform/modules/workflow/main.tf"))
    assert(
      wf.contains(
        "States.Array(${local.loader_prefix_args}, $.target, '--manifest', $.manifest, '--run-id', $.runId)"
      ),
      "the loader command shape changed"
    )
    val targets = "loader_targets\\s*=\\s*\\[([^\\]]*)\\]".r
      .findFirstMatchIn(wf)
      .map(m => "\"([^\"]*)\"".r.findAllMatchIn(m.group(1)).map(_.group(1)).toVector)
      .getOrElse(fail("no loader_targets"))
    assert(
      targets.sorted == LoaderCommand.Targets.sorted,
      s"workflow $targets vs LoaderMain ${LoaderCommand.Targets}"
    )
    val run = "run:v1:" + ("ab" * 32)
    targets.foreach { t =>
      val file = if (t == "neptune") "neptune" else "dynamodb"
      val m = s"s3://p13-curated/scholarchain/course/spark/run=x/_reports/load-manifests/$file.json"
      // bin/services consumes "-main <class>"; the class receives the rest.
      val args = Vector(t, "--manifest", m, "--run-id", run)
      assert(LoaderCommand.parse(args).isRight, s"$t: ${LoaderCommand.parse(args)}")
    }
    // An item the Choice state admits but whose manifest is of another target is refused by
    // LoaderMain itself (USAGE) before anything is read.
    val crossed =
      Vector(
        "dynamodb",
        "--manifest",
        "s3://b-p13/x/_reports/load-manifests/neptune.json",
        "--run-id",
        run
      )
    assert(LoaderCommand.parse(crossed).isLeft)
  }

  test(
    "R-P13-TF-WORKLOADS: the Step Functions ingestion commands are accepted by the ingestion CLI"
  ) {
    val wf = read(Root.resolve("infra/terraform/modules/workflow/main.tf"))
    assert(
      wf.contains(
        "States.Array(${local.ingestion_prefix_args}, 'ingest', '--execute', '--run-dir', $.runDir)"
      )
    )
    assert(wf.contains("States.Array(${local.ingestion_prefix_args}, 'smoke', '--execute')"))
    assert(Command.parse(Vector("ingest", "--execute", "--run-dir", "s3://p13-curated/x")).isRight)
    assert(Command.parse(Vector("smoke", "--execute")).isRight)
  }

  // ------------------------------------------------------------------ smoke bound

  test("R-P13-SMOKE-BOUND: smoke-test.sh's query timeout bound fits the template sync timeout") {
    val smoke = read(Root.resolve("scripts/smoke-test.sh"))
    val bound = "sc_uint --query-timeout-ms \"\\$query_timeout_ms\" ([0-9]+) ([0-9]+)".r
      .findFirstMatchIn(smoke)
      .map(_.group(2).toLong)
      .getOrElse(fail("smoke-test.sh: no --query-timeout-ms bound"))
    val default =
      "(?m)^query_timeout_ms=([0-9]+)".r.findFirstMatchIn(smoke).map(_.group(1).toLong).get
    val template = read(Root.resolve("modules/services/src/universal/conf/scholarchain.conf"))
    val sync =
      "sync-timeout-millis\\s*=\\s*([0-9]+)".r.findFirstMatchIn(template).map(_.group(1).toLong).get
    assert(default <= bound && bound <= sync, s"default $default, bound $bound, template $sync")
  }
}
