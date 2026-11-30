package services.distribution

import controllers.Csv
import org.specs2.mutable.Specification

import java.nio.charset.StandardCharsets

/** An uploaded CSV file as a round's file list (R6a, [[RoundListCsv]]): its rows as the list's lines,
  * numbered as the file's rows, a `file_id` kept with its name; refusals by message key only.
  */
class RoundListCsvSpec extends Specification {

  private def utf8(text: String) = text.getBytes(StandardCharsets.UTF_8)

  private val Bom = new String(Character.toChars(0xfeff))

  /** The list's non-empty lines: (line number, file name, given page id cell as parsed). */
  private def lines(text: String): Seq[(Int, String, Option[Option[Long]])] =
    RoundListCsv.toList(utf8(text)).toOption.get.split("\n", -1).toSeq.zipWithIndex.collect {
      case (line, i) if line.trim.nonEmpty =>
        (i + 1, RoundSourceSnapshot.nameOf(line), RoundSourceSnapshot.givenId(line))
    }

  private def refused(bytes: Array[Byte]): Option[String] = RoundListCsv.toList(bytes).left.toOption.map(_.key)

  "an uploaded CSV with a header" should {

    "give each row's filename and file_id, numbered as the file's rows [A-35]" in {
      lines("filename,file_id,author\nA.jpg,101,X\nFile:B b.jpg,,Y\n\nC.jpg,103,Z\n") ===
        Seq((2, "A.jpg", Some(Some(101L))), (3, "File:B b.jpg", None), (5, "C.jpg", Some(Some(103L))))
    }

    "read a semicolon or tab separated file, a BOM, CRLF and the header in any case" in {
      (lines(Bom + "FileName;File_ID\r\nA.jpg;101\r\nB.jpg;102\r\n") ===
        Seq((2, "A.jpg", Some(Some(101L))), (3, "B.jpg", Some(Some(102L))))) and
        (lines("other\tfilename\nx\tA.jpg\n") === Seq((2, "A.jpg", None)))
    }

    "take img_name when there is no filename column" in {
      lines("img_name,file_id\nA.jpg,7\n") === Seq((2, "A.jpg", Some(Some(7L))))
    }

    "keep a quoted name with a comma, a quote and a line break, numbering rows as records" in {
      lines("filename,file_id\n\"Kyiv, \"\"old\"\" town.jpg\",1\n\"Two\nlines.jpg\",2\nC.jpg,3\n") ===
        Seq((2, "Kyiv, \"old\" town.jpg", Some(Some(1L))), (3, "Two lines.jpg", Some(Some(2L))), (4, "C.jpg", Some(Some(3L))))
    }

    "read a one-column file whole per line, an unquoted comma kept" in {
      lines("filename\nKyiv, old town.jpg\n\"B.jpg\"\n") === Seq((2, "Kyiv, old town.jpg", None), (3, "B.jpg", None))
    }

    "keep a file_id that is no page id, so that its line is unreadable" in {
      val list = RoundListCsv.toList(utf8("filename,file_id\nA.jpg,1.49673E+08\nB.jpg,-5\n")).toOption.get
      (RoundSourceSnapshot.parse(list).map(l => l._1 -> l._3) === Seq(2 -> "unreadable", 3 -> "unreadable")) and
        (lines("filename,file_id\nA.jpg,1.49673E+08\n") === Seq((2, "A.jpg", Some(None))))
    }

    "make a row with a file_id and no name unreadable" in {
      val list = RoundListCsv.toList(utf8("filename,file_id\n,101\nA.jpg,102\n")).toOption.get
      RoundSourceSnapshot.parse(list).map(l => l._1 -> l._3) === Seq(2 -> "unreadable", 3 -> "pending")
    }

    "remove the formula guard of a download, so that it reads back unchanged" in {
      val names = Seq("=SUM.jpg", "+plus.jpg", "-minus.jpg", "@at.jpg", "'s-Hertogenbosch.jpg", "Plain.jpg")
      val written = (Seq("filename", "file_id") +: names.zipWithIndex.map { case (n, i) => Seq(n, (i + 1).toString) })
        .map(Csv.writeRow).mkString
      lines(written).map(_._2) === names
    }

    "refuse a header with only file_id, and a first row of columns without filename" in {
      (refused(utf8("file_id\n101\n")) must beSome(RoundListCsv.NoNameKey)) and
        (refused(utf8("title,author\nA.jpg,X\n")) must beSome(RoundListCsv.NoColumnKey)) and
        (refused(utf8("title;author\nA.jpg;X\n")) must beSome(RoundListCsv.NoColumnKey))
    }

    "refuse quotes that don't close, by its key and never the parser's text" in {
      RoundListCsv.toList(utf8("filename,file_id\n\"A.jpg,1\nB.jpg,2\n")) must beLeft(RoundListCsv.Refused(RoundListCsv.UnreadableKey))
    }
  }

  "an uploaded file without a header" should {

    "be a list of names and Commons links, as pasted, numbered by line" in {
      lines("File:A.jpg\n\nhttps://commons.wikimedia.org/wiki/File:B.jpg\n\"Kyiv, old town.jpg\"\nC.jpg\tcaption\n") ===
        Seq((1, "File:A.jpg", None), (3, "https://commons.wikimedia.org/wiki/File:B.jpg", None),
          (4, "Kyiv, old town.jpg", None), (5, "C.jpg\tcaption", None))
    }

    "take a first line with commas that ends in a file extension" in {
      lines("File:Kyiv, old town.jpg\nB.jpg") === Seq((1, "File:Kyiv, old town.jpg", None), (2, "B.jpg", None))
    }
  }

  "the uploaded bytes" should {

    "be UTF-8, or UTF-16 by its BOM" in {
      val utf16 = Array(0xff.toByte, 0xfe.toByte) ++ "filename\nКиїв.jpg\n".getBytes(StandardCharsets.UTF_16LE)
      RoundListCsv.toList(utf16).map(_.split("\n").toSeq.filter(_.nonEmpty)) must beRight(Seq("Київ.jpg"))
    }

    "refuse anything else, and an empty file, by key" in {
      (refused("filename\nKöln.jpg\n".getBytes(StandardCharsets.ISO_8859_1)) must beSome(RoundListCsv.EncodingKey)) and
        (refused(Array.emptyByteArray) must beSome(RoundListCsv.EmptyKey)) and
        (refused(utf8(Bom + "\r\n  \n")) must beSome(RoundListCsv.EmptyKey))
    }
  }

  "a line giving a page id" should {

    "be read by its name, its page id apart" in {
      val line = "File:A.jpg" + RoundSourceSnapshot.GivenIdMarker + "101"
      (RoundSourceSnapshot.titleOf(line) must beSome("File:A.jpg")) and
        (RoundSourceSnapshot.givenId(line) must beSome(Some(101L))) and
        (RoundSourceSnapshot.titleOf("File:A.jpg") must beSome("File:A.jpg")) and
        (RoundSourceSnapshot.givenId("File:A.jpg\tcaption") must beNone)
    }

    "show a file_id Commons disagrees with as a mismatch, and one that is no page id as such" in {
      val mismatch = RoundSourceSnapshot.Line(2, "A.jpg" + RoundSourceSnapshot.GivenIdMarker + "5", "unresolved", None, Some(6L))
      val unresolved = RoundSourceSnapshot.Line(3, "B.jpg", "unresolved", None, None)
      val badId = RoundSourceSnapshot.Line(4, "C.jpg" + RoundSourceSnapshot.GivenIdMarker + "x", "unreadable", None)
      (mismatch.statusKey === "round.source.outcome.mismatch") and (mismatch.status === RoundSourceSnapshot.Mismatch) and
        (unresolved.statusKey === "round.source.outcome.unresolved") and
        (badId.statusKey === "round.source.outcome.badid") and (mismatch.name === "A.jpg") and (mismatch.givenPageId must beSome(5L))
    }
  }
}
