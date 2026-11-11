package scholarchain.storage.graph

import org.scalatest.funsuite.AnyFunSuite

/**
 * The guard's lexing follows the openCypher grammar and refuses text whose token boundaries lexers
 * could disagree on (repair-01, defect D1 and the related gaps).
 */
class CypherGuardLexingSpec extends AnyFunSuite {
  private def refused(q: String): Boolean = CypherGuard.readOnly(q).isLeft
  private def accepted(q: String): Boolean = CypherGuard.readOnly(q) == Right(())

  test("a line comment ends at a bare CR, so a write after it is seen") {
    assert(refused("MATCH (n) RETURN n // note\rCREATE (m)"))
    assert(refused("MATCH (n) RETURN n // note\r\nDETACH DELETE n"))
    // The CR really ends the comment: the read after it is still accepted.
    assert(accepted("MATCH (n) // CREATE in a comment\rRETURN n"))
    assert(accepted("MATCH (n) // CREATE in a comment\r\nRETURN n"))
  }

  test("a line comment ended by CR cannot make a later quote look like a literal opener") {
    // If the guard ran the comment to LF, the quote after the CR would be inside the comment for
    // the guard but code for the database.
    assert(refused("MATCH (n) RETURN n // x\r, 'a' AS a CREATE (m) // '"))
  }

  test("other line terminators and control characters are refused anywhere") {
    Vector('\u2028', '\u2029', '\u0085', '\u000b', '\u000c', '\u0000', '\u001b', '\u007f').foreach {
      c =>
        val inComment = s"MATCH (n) RETURN n // note${c}CREATE (m)"
        val inLiteral = s"MATCH (n) WHERE n.name = 'a${c}b' RETURN n"
        val inCode = s"MATCH (n)${c}RETURN n"
        Vector(inComment, inLiteral, inCode).foreach { q =>
          val r = CypherGuard.readOnly(q)
          assert(r.left.exists(_.contains("ambiguous character")), s"U+${c.toInt.toHexString}: $r")
        }
    }
    // Tab, LF, and CR are ordinary whitespace.
    assert(accepted("MATCH (n)\tWHERE n.x = 1\r\nRETURN n"))
  }

  test("a line terminator that some lexers honour cannot hide or unhide a literal") {
    // U+2028 ending the comment for one lexer but not the other changes where the literal is.
    assert(refused("MATCH (n) RETURN n // x\u2028 'a' \nCREATE (m) //'"))
  }

  test("block comments: unterminated and nested ones are refused, plain ones are blanked") {
    assert(refused("MATCH (n) RETURN n /* open"))
    assert(refused("MATCH (n) RETURN n /* open *"))
    assert(refused("MATCH (n) /* outer /* inner */ RETURN n"))
    assert(refused("MATCH (n) /* a /* b */ CREATE (m) */ RETURN n"))
    assert(accepted("MATCH (n) /**/ RETURN n"))
    assert(accepted("MATCH (n) /* CREATE // DELETE */ RETURN n"))
    assert(accepted("MATCH (n) /* multi\r\nline SET */ RETURN n"))
  }

  test("string escapes: only grammar escapes are accepted, others are refused") {
    Vector(
      "MATCH (n) WHERE n.x = 'a\\'b' RETURN n",
      "MATCH (n) WHERE n.x = \"a\\\"b\" RETURN n",
      "MATCH (n) WHERE n.x = 'back\\\\' RETURN n",
      "MATCH (n) WHERE n.x = 'tab\\tnl\\nb\\bf\\fcr\\r' RETURN n",
      "MATCH (n) WHERE n.x = 'q\\\"' RETURN n",
      "MATCH (n) WHERE n.x = '\\u0041' RETURN n",
      "MATCH (n) WHERE n.x = '\\U0001F600' RETURN n"
    ).foreach(q => assert(accepted(q), q))
    Vector(
      "MATCH (n) WHERE n.x = 'a\\x' RETURN n",
      "MATCH (n) WHERE n.x = '\\u00' RETURN n",
      "MATCH (n) WHERE n.x = '\\u00zz' RETURN n",
      "MATCH (n) WHERE n.x = '\\U0041' RETURN n",
      "MATCH (n) WHERE n.x = 'ends in backslash\\",
      "MATCH (n) WHERE n.x = '\\u\uff10\uff10\uff14\uff11' RETURN n"
    ).foreach(q => assert(refused(q), q))
  }

  test("a doubled quote is refused, so no lexer reading of it can hide a write") {
    Vector(
      "MATCH (n) WHERE n.x = 'it''s' RETURN n",
      "MATCH (n) WHERE n.x = 'a'' CREATE (m) //' RETURN n",
      "MATCH (n) WHERE n.x = \"a\"\" SET n.y = 1 //\" RETURN n",
      "MATCH (n) WHERE n.x = '''' RETURN n"
    ).foreach(q => assert(refused(q), q))
    // The empty literal is not a doubled quote.
    assert(accepted("MATCH (n) WHERE n.x = '' RETURN n"))
    assert(accepted("MATCH (n) WHERE n.x = \"\" RETURN n"))
  }

  test("backtick names: doubled backticks escape, backslash is ordinary, unterminated refused") {
    assert(accepted("MATCH (n:`a``CREATE``b`) RETURN n"))
    assert(accepted("MATCH (n:`a\\`) RETURN n"))
    assert(refused("MATCH (n:`a\\`) CREATE (m)"))
    assert(refused("MATCH (n:`open) RETURN n"))
    assert(refused("MATCH (n:`a``) RETURN n"))
  }

  test("non-ASCII outside literals is refused; inside literals and comments it is data") {
    // U+017F (long s) upper-cases to S, so it could spell SET under Unicode case folding.
    assert(refused("MATCH (n) \u017fET n.x = 1 RETURN n"))
    assert(refused("MATCH (n) RETURN n\u3000"))
    assert(refused("\ufeffMATCH (n) RETURN n"))
    assert(accepted("MATCH (n) WHERE n.name = '研究者 \ud83d\ude00' RETURN n // 名前"))
    assert(accepted("MATCH (n:`研究者`) /* 名前 */ RETURN n"))
  }

  test("every allowlisted template still passes the stricter lexing") {
    ReadTemplates.templates(4).foreach(t => assert(accepted(t.text), t.id))
  }
}
