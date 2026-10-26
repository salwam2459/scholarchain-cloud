This file is the orchestrator's relay of the Phase 2 work order as given in this session, not verbatim agent output.

# Phase 2 work order (human to orchestrator)

Use the build-engineer agent to create the ScholarChain sbt multi-project build and repository skeleton from scratch. The only specification is docs/course/spec.md. Do not read any file outside this repository.

Required projects:
- core
- hadoop
- entityResolution
- sparkAnalytics
- storage
- rag
- services

Required principles:
- Scala 3 everywhere.
- Use Hadoop and Spark Java or DataFrame APIs where that avoids unsupported Scala binary assumptions.
- Pin every dependency and plugin version in a single version ledger.
- No floating or latest versions.
- Select one JSON library for the entire Scala codebase. Prefer uPickle unless a documented compatibility problem requires another choice.
- Select ScalaTest or MUnit and use it consistently.
- Keep Hadoop and Spark dependencies Provided when the runtime supplies them.
- Keep test-only libraries in Test scope.
- Keep logging implementation in Runtime scope.
- Use scalafmt with the Scala 3 dialect.
- Create a markTestRun task that updates .claude/.last-test-run only after tests pass.
- Define aliases: fmt, check, packageJobs, and dockerLocal.
- check must run format checking, compilation, tests, contract tests that do not need AWS, and markTestRun.
- Container images must use a pinned Java runtime, a non-root user, and percentage-based memory limits.
- Build behavior may depend only on explicitly documented environment variables.
- No secrets, cloud endpoints, or deployment procedures in the build definition.

Create:
- build.sbt
- project/build.properties
- project/plugins.sbt
- .scalafmt.conf
- .gitignore
- local compose file for emulators or test dependencies only when justified
- empty module source roots
- empty required top-level directories from the approved ownership map

Human decisions for this phase:
- JSON library: uPickle.
- Test framework: ScalaTest.
- The installed sbt launcher is version 2.0.11, and the machine has Java 21. Pin an sbt version explicitly in project/build.properties. If a required plugin does not support the pinned sbt version, say so in the report instead of switching silently.
- Also create .gitattributes so that shell scripts under .claude/hooks keep LF line endings (*.sh text eol=lf), because the hook scripts break with Windows line endings. This was open issue 2 in the Phase 1 human gate.
- Report whether Java 21 is compatible with the chosen Hadoop and Spark versions and with EMR. If not, name the Java version to use.

Verify on a clean repository state with sbt Test/compile and then sbt check once the marker test exists.
Report the complete version ledger, module dependency graph, environment input surface, packaging choices, and any compatibility risk involving Scala 3, Hadoop, or Spark. Stop for human ratification.
