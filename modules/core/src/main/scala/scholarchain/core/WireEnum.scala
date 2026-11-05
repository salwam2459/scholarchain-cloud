package scholarchain.core

import upickle.default.{readwriter, ReadWriter}

/** A member of a closed vocabulary with a frozen JSON token. */
trait WireToken {

  /** The exact JSON string for this member. Changing it is a wire change (bump schema versions). */
  def wire: String
}

/**
 * Base for the companion of a closed vocabulary (the cross-buildable replacement for an `enum`).
 *
 * Members serialize as their `wire` string, never as a class name, so the JSON does not depend on
 * Scala naming, the Scala version, or uPickle's sealed-trait tagging defaults. An unknown token
 * fails decoding.
 */
abstract class WireEnum[A <: WireToken](val vocabularyName: String) {

  /** Every member, in declaration order. */
  def values: Vector[A]

  final def fromWire(token: String): Option[A] = values.find(_.wire == token)

  final def wireTokens: Vector[String] = values.map(_.wire)

  implicit val readWriter: ReadWriter[A] =
    readwriter[String].bimap[A](
      _.wire,
      token =>
        fromWire(token).getOrElse(
          throw new IllegalArgumentException(s"unknown $vocabularyName token: $token")
        )
    )
}
