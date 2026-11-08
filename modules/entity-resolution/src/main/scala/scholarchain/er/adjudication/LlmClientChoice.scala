package scholarchain.er.adjudication

/**
 * The adjudication clients a batch run may name with `--llm-client`. There is no default: the run
 * refuses to start without an explicit choice. Phase 5 has only the all-abstain fake (human scope
 * decision 3 and the chunk C2 work order); no live client exists, so no name can select one.
 */
object LlmClientChoice {

  /** [[FakeLlmClient.abstainAll]]: abstains on every pair; model `fake:er-adjudicator-fake-v1`. */
  val FakeAbstainAll = "fake-abstain-all"

  val Supported: Vector[String] = Vector(FakeAbstainAll)

  def resolve(name: String): Either[String, LlmClient] = name match {
    case FakeAbstainAll => Right(FakeLlmClient.abstainAll())
    case other =>
      Left(
        s"--llm-client '$other' is not supported; supported: ${Supported.mkString(", ")} " +
          "(no live client exists in Phase 5)"
      )
  }
}
