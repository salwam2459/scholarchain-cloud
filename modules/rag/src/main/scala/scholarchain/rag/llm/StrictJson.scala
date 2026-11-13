package scholarchain.rag.llm

import scala.collection.mutable
import scala.util.{Failure, Success, Try}

import upickle.core.{ArrVisitor, ObjVisitor, Visitor}

/**
 * Strict JSON reading for model output: the text (after leading and trailing whitespace) must be
 * exactly one JSON object, no longer than a bound, with no member name repeated at any depth (uJson
 * would otherwise keep the last value silently). Prose, code fences, and trailing text are refused.
 */
object StrictJson {

  /** Why a text is not one strict JSON object. */
  sealed abstract class Problem(val code: String)

  object Problem {
    case object TooLong extends Problem("RESPONSE_TOO_LONG")
    case object NotJson extends Problem("RESPONSE_NOT_JSON")
    case object NotObject extends Problem("RESPONSE_NOT_OBJECT")
    case object DuplicateMember extends Problem("RESPONSE_DUPLICATE_MEMBER")
  }

  final private class DuplicateKey extends RuntimeException("duplicate member")

  /** Builds a uJson value and fails on a repeated member name in any object. */
  private object NoDuplicates extends Visitor.Delegate[ujson.Value, ujson.Value](ujson.Value) {
    override def visitObject(
        length: Int,
        jsonableKeys: Boolean,
        index: Int
    ): ObjVisitor[ujson.Value, ujson.Value] = {
      val inner = ujson.Value.visitObject(length, jsonableKeys, index)
      new ObjVisitor[ujson.Value, ujson.Value] {
        private val seen = mutable.HashSet.empty[String]
        def visitKey(index: Int): Visitor[?, ?] = inner.visitKey(index)
        def visitKeyValue(v: Any): Unit = {
          if (!seen.add(v.toString)) throw new DuplicateKey
          inner.visitKeyValue(v)
        }
        def subVisitor: Visitor[?, ?] = NoDuplicates
        def visitValue(v: ujson.Value, index: Int): Unit = inner.visitValue(v, index)
        def visitEnd(index: Int): ujson.Value = inner.visitEnd(index)
      }
    }

    override def visitArray(length: Int, index: Int): ArrVisitor[ujson.Value, ujson.Value] = {
      val inner = ujson.Value.visitArray(length, index)
      new ArrVisitor[ujson.Value, ujson.Value] {
        def subVisitor: Visitor[?, ?] = NoDuplicates
        def visitValue(v: ujson.Value, index: Int): Unit = inner.visitValue(v, index)
        def visitEnd(index: Int): ujson.Value = inner.visitEnd(index)
      }
    }
  }

  /** The members of the one JSON object in `text`, in order, or why the text is refused. */
  def obj(text: String, maxChars: Int): Either[Problem, Vector[(String, ujson.Value)]] =
    if (text == null) Left(Problem.NotJson)
    else if (text.length > maxChars) Left(Problem.TooLong)
    else
      Try(ujson.Readable.fromString(text.trim).transform(NoDuplicates)) match {
        case Failure(_: DuplicateKey) => Left(Problem.DuplicateMember)
        case Failure(_)               => Left(Problem.NotJson)
        case Success(o: ujson.Obj)    => Right(o.value.toVector)
        case Success(_)               => Left(Problem.NotObject)
      }

  /**
   * Writes a JSON value for a prompt's data section: uJson escapes quotes, backslashes, and control
   * characters, and every `<`, `>`, and `&` is additionally written as a `\u` escape (they can
   * occur only inside JSON strings), so data can never produce a section delimiter.
   */
  def forPrompt(value: ujson.Value): String =
    ujson
      .write(value)
      .replace("<", "\\u003c")
      .replace(">", "\\u003e")
      .replace("&", "\\u0026")
}
