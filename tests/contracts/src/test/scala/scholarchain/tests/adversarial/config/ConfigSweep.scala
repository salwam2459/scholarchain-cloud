package scholarchain.tests.adversarial.config

import scala.jdk.CollectionConverters.*
import scala.util.Try

import com.typesafe.config.{Config, ConfigFactory, ConfigValueFactory}

/**
 * A key-by-key omission sweep over a configuration section (owner: test-engineer). For every leaf
 * path under `root` of a configuration the loader accepts, three hostile edits are tried in turn:
 * the key removed, set to a blank string, and set to the `__UNSET__` placeholder. A loader that
 * fails closed refuses every edit with an error that names the edited key. Anything else is a
 * violation: the edit was accepted (a silent default), the loader threw, or the refusal did not
 * name the key.
 */
object ConfigSweep {

  sealed abstract class Edit(val label: String) {
    def apply(c: Config, path: String): Config
  }
  case object Removed extends Edit("removed") {
    def apply(c: Config, path: String): Config = c.withoutPath(path)
  }
  case object Blank extends Edit("blank") {
    def apply(c: Config, path: String): Config =
      c.withValue(path, ConfigValueFactory.fromAnyRef(""))
  }
  case object Whitespace extends Edit("whitespace") {
    def apply(c: Config, path: String): Config =
      c.withValue(path, ConfigValueFactory.fromAnyRef("   "))
  }
  case object Placeholder extends Edit("__UNSET__") {
    def apply(c: Config, path: String): Config =
      c.withValue(path, ConfigValueFactory.fromAnyRef("__UNSET__"))
  }

  val AllEdits: Vector[Edit] = Vector(Removed, Blank, Whitespace, Placeholder)

  final case class Violation(path: String, edit: String, what: String) {
    override def toString: String = s"$path [$edit]: $what"
  }

  def parse(text: String): Config = ConfigFactory.parseString(text).resolve()

  /** Every leaf path under `root` (lists are one leaf), sorted. */
  def leaves(c: Config, root: String): Vector[String] =
    c.getConfig(root).entrySet().asScala.map(e => s"$root.${e.getKey}").toVector.sorted

  /**
   * Runs the sweep. `names(path)` lists the strings any one of which an error must contain to count
   * as naming the key (by default the full path).
   */
  def sweep(
      base: Config,
      root: String,
      edits: Vector[Edit] = AllEdits,
      names: String => Vector[String] = p => Vector(p)
  )(load: Config => Either[Vector[String], Any]): (Int, Vector[Violation]) = {
    val paths = leaves(base, root)
    val violations = for {
      p <- paths
      e <- edits
      v <- Try(load(e(base, p))).toEither match {
        case Left(t)         => Vector(Violation(p, e.label, s"threw ${t.getClass.getSimpleName}"))
        case Right(Right(_)) => Vector(Violation(p, e.label, "accepted (silent default)"))
        case Right(Left(errs)) if !errs.exists(m => names(p).exists(m.contains)) =>
          Vector(
            Violation(
              p,
              e.label,
              s"refused without naming the key: ${errs.take(2).mkString(" | ")}"
            )
          )
        case Right(Left(_)) => Vector.empty
      }
    } yield v
    (paths.size, violations)
  }
}
