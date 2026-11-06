package scholarchain.hadoop.dblp

import java.io.StringReader
import javax.xml.stream.{XMLInputFactory, XMLStreamConstants, XMLStreamException, XMLStreamReader}

/** One `<author>` element: its text and its optional `orcid` attribute, both as written. */
final case class DblpAuthor(name: String, orcidAttribute: Option[String])

/**
 * The fields extracted from one DBLP record, before normalization. Text is the concatenated text of
 * the element and its inline markup (`<i>`, `<sub>`, `<sup>`, `<tt>`, `<ref>`), not yet collapsed.
 * Repeated fields keep document order.
 */
final case class DblpRecord(
    element: String,
    key: Option[String],
    mdate: Option[String],
    publtype: Option[String],
    authors: Vector[DblpAuthor],
    titles: Vector[String],
    years: Vector[String],
    journals: Vector[String],
    booktitles: Vector[String],
    ees: Vector[String],
    urls: Vector[String]
)

/**
 * Parses the text of one record (as found by [[DblpRecordScanner]]) after entity substitution.
 *
 * The JDK's built-in StAX implementation is used explicitly (`XMLInputFactory.newDefaultFactory`):
 * the Hadoop client runtime registers a shaded Woodstox as the service default, and the parser must
 * behave the same everywhere. DTD processing and external entities are off, so a record can never
 * make the parser fetch or expand anything; dblp.dtd entities are substituted beforehand by
 * [[DblpEntities]]. One instance per task; it holds no shared state.
 */
final class DblpRecordParser(entities: DblpEntities) {

  private val factory: XMLInputFactory = {
    val f = XMLInputFactory.newDefaultFactory()
    f.setProperty(XMLInputFactory.SUPPORT_DTD, java.lang.Boolean.FALSE)
    f.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, java.lang.Boolean.FALSE)
    f.setProperty(XMLInputFactory.IS_NAMESPACE_AWARE, java.lang.Boolean.FALSE)
    f.setProperty(XMLInputFactory.IS_COALESCING, java.lang.Boolean.TRUE)
    f
  }

  /** The parsed record, or a reason prefixed by the failure class (see [[DblpParseFailure]]). */
  def parse(recordText: String): Either[DblpParseFailure, DblpRecord] =
    entities.substitute(recordText) match {
      case Left(reason) => Left(DblpParseFailure.UndeclaredEntity(reason))
      case Right(text) =>
        var reader: XMLStreamReader = null
        try {
          reader = factory.createXMLStreamReader(new StringReader(text))
          Right(read(reader))
        } catch {
          case e @ (_: XMLStreamException | _: IllegalStateException |
              _: java.util.NoSuchElementException) =>
            Left(DblpParseFailure.MalformedXml(Option(e.getMessage).getOrElse(e.toString)))
        } finally {
          if (reader != null) reader.close()
        }
    }

  private def attribute(r: XMLStreamReader, name: String): Option[String] =
    (0 until r.getAttributeCount)
      .find(i => r.getAttributeLocalName(i) == name)
      .map(r.getAttributeValue)

  /** Text of the current element's subtree; leaves the reader on its END_ELEMENT. */
  private def subtreeText(r: XMLStreamReader): String = {
    val sb = new java.lang.StringBuilder
    var depth = 1
    while (depth > 0) {
      r.next() match {
        case XMLStreamConstants.START_ELEMENT => depth += 1
        case XMLStreamConstants.END_ELEMENT   => depth -= 1
        case XMLStreamConstants.CHARACTERS | XMLStreamConstants.CDATA | XMLStreamConstants.SPACE =>
          sb.append(r.getText)
        case _ => ()
      }
    }
    sb.toString
  }

  private def read(r: XMLStreamReader): DblpRecord = {
    var seekingRoot = true
    while (seekingRoot && r.hasNext) {
      r.next() match {
        case XMLStreamConstants.START_ELEMENT => seekingRoot = false
        case XMLStreamConstants.DTD =>
          throw new XMLStreamException("a DOCTYPE inside a record is not allowed")
        case _ => ()
      }
    }
    if (!r.isStartElement) throw new XMLStreamException("record has no element")
    val element = r.getLocalName
    val key = attribute(r, "key")
    val mdate = attribute(r, "mdate")
    val publtype = attribute(r, "publtype")
    val authors = Vector.newBuilder[DblpAuthor]
    val titles = Vector.newBuilder[String]
    val years = Vector.newBuilder[String]
    val journals = Vector.newBuilder[String]
    val booktitles = Vector.newBuilder[String]
    val ees = Vector.newBuilder[String]
    val urls = Vector.newBuilder[String]
    var open = true
    while (open) {
      r.next() match {
        case XMLStreamConstants.START_ELEMENT =>
          val field = r.getLocalName
          val orcid = if (field == "author") attribute(r, "orcid") else None
          val text = subtreeText(r)
          field match {
            case "author"    => authors += DblpAuthor(text, orcid)
            case "title"     => titles += text
            case "year"      => years += text
            case "journal"   => journals += text
            case "booktitle" => booktitles += text
            case "ee"        => ees += text
            case "url"       => urls += text
            case _           => ()
          }
        case XMLStreamConstants.END_ELEMENT => open = false
        case XMLStreamConstants.END_DOCUMENT =>
          throw new XMLStreamException("record ended before its closing tag")
        case _ => ()
      }
    }
    // Anything after the record's closing tag other than whitespace or comments is malformed.
    while (r.hasNext) {
      r.next() match {
        case XMLStreamConstants.START_ELEMENT | XMLStreamConstants.CHARACTERS
            if !(r.isCharacters && r.isWhiteSpace) =>
          throw new XMLStreamException("content after the record's closing tag")
        case _ => ()
      }
    }
    DblpRecord(
      element,
      key,
      mdate,
      publtype,
      authors.result(),
      titles.result(),
      years.result(),
      journals.result(),
      booktitles.result(),
      ees.result(),
      urls.result()
    )
  }
}

/** Why a record could not be parsed. */
sealed abstract class DblpParseFailure(val code: String, val message: String)
object DblpParseFailure {
  final case class UndeclaredEntity(reason: String)
      extends DblpParseFailure("UNDECLARED_ENTITY", reason)
  final case class MalformedXml(reason: String) extends DblpParseFailure("MALFORMED_XML", reason)
}
