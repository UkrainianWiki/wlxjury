package controllers
package contest

import db.scalikejdbc.{Round, User}
import org.specs2.mutable.Specification
import ua.org.wikimedia.wlx.jury.{Image, ImageWithRating, Vote}

import java.io.StringWriter

/** The exports' exact bytes as written today (#258): pinned before the CSV library is chosen, so that a switch
  * of the writer is checked against them. Quoting is minimal: a cell is quoted only when it holds a comma, a
  * quote, a CR or an LF (a quote doubled inside), never for an empty cell, a leading or trailing space, or a
  * leading `#`; every row ends with CRLF; cells pass the formula guard ([[Csv.text]]) first; the header's first
  * cell carries the BOM ([[Csv.addBom]]).
  */
class CsvFormatSpec extends Specification {
  sequential

  private val binaryRound = Round(None, 1, Some("br"), 0, rates = Round.binaryRound)

  private val Bom = new String(Character.toChars(0xfeff))

  "a row as written" should {

    "quote only cells with a comma, a quote, a CR or an LF, a quote doubled" in {
      Csv.writeRow(Seq("plain", "a,b", "say \"hi\"", "two\nlines", "cr\rhere", "tab\there")) ===
        "plain,\"a,b\",\"say \"\"hi\"\"\",\"two\nlines\",\"cr\rhere\",tab\there\r\n"
    }

    "write empty cells, spaces, a leading # and a semicolon as they are" in {
      Csv.writeRow(Seq("", " lead", "trail ", "#hash", "a;b", "")) === ", lead,trail ,#hash,a;b,\r\n"
    }

    "write numbers and other values as their text, a number-like string unguarded" in {
      Csv.writeRow(Seq(1, 2L, BigDecimal("2.50"), "-1", "2.5", "-x")) === "1,2,2.50,-1,2.5,'-x\r\n"
    }

    "guard a formula, also one after white space, and keep Unicode" in {
      Csv.writeRow(Seq("=SUM(A1)", "+1a", "@x", " =x", "\tx", "Київ — фото")) ===
        "'=SUM(A1),'+1a,'@x,' =x,'\tx,Київ — фото\r\n"
    }

    "write a text starting with ' as it is, as before; only an export for upload guards it (#258)" in {
      (Csv.writeRow(Seq("'Name", "'=x", "''", "'s-Hertogenbosch.jpg")) === "'Name,'=x,'','s-Hertogenbosch.jpg\r\n") and
        (Csv.uploadRow(Seq("'Name", "'=x", "=x")) === "''Name,''=x,'=x\r\n")
    }

    "write a guarded cell that also needs quotes with the guard inside the quotes" in {
      Csv.writeRow(Seq("=a,b", "-\"q\"")) === "\"'=a,b\",\"'-\"\"q\"\"\"\r\n"
    }
  }

  "a whole export as written" should {

    "be the rows, CRLF each, the header's first cell with the BOM" in {
      val jurors = Seq(User("Juror, One", "", Some(1L)), User("=Two", "", Some(2L)))
      val file = ImageWithRating(Image(0, "File:A \"b\", c.jpg"), Seq(Vote(0, 1, 0, rate = 1), Vote(0, 2, 0, rate = -1)))
      val writer = new StringWriter()
      Csv.write(Csv.addBom(Csv.exportRates(Seq(file), jurors, binaryRound)), writer)
      writer.toString === Bom + "Rank,File,Overall,\"Juror, One\",'=Two\r\n" +
        "1,\"File:A \"\"b\"\", c.jpg\",1,1,-1\r\n" +
        ",\"Overall: approvals. Jurors: 1 selected, -1 rejected, 0 not voted yet, empty not assigned\"\r\n"
    }
  }
}
