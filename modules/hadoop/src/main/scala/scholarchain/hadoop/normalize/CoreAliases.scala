package scholarchain.hadoop.normalize

/*
 * Compatibility aliases only; no normalization code lives here. Phase 5 moved TextNormalization and
 * Identifiers into core (`scholarchain.core.normalization`) and the Hadoop module uses core's
 * objects directly. These two names keep the test-engineer suites under `tests/contracts` that
 * still import `scholarchain.hadoop.normalize` compiling until test-engineer moves those imports
 * to core; then this file is deleted. Hadoop main code must not use them.
 */

/** Alias of [[scholarchain.core.normalization.TextNormalization]]. */
val TextNormalization: scholarchain.core.normalization.TextNormalization.type =
  scholarchain.core.normalization.TextNormalization

/** Alias of [[scholarchain.core.normalization.Identifiers]]. */
val Identifiers: scholarchain.core.normalization.Identifiers.type =
  scholarchain.core.normalization.Identifiers
