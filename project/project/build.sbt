// Meta-meta-build: compile the version ledger here as well so that project/plugins.sbt can pin
// every plugin version from project/Versions.scala (the single ledger) instead of inline literals.
Compile / unmanagedSources += baseDirectory.value.getParentFile / "Versions.scala"
