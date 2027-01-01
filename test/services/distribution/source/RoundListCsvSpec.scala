package services
package distribution
package source

import controllers.Csv
import controllers.RoundSourceController
import org.specs2.mutable.Specification

import java.nio.charset.Charset
import java.nio.charset.StandardCharsets

/** An uploaded CSV file as a round's file list (R6a, [[RoundListCsv]]): its rows as the list's lines,
  * numbered as the file's rows, a `file_id` kept with its name; refusals by message key only.
  */
class RoundListCsvSpec extends Specification {
  sequential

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
        Seq((2, "Kyiv, \"old\" town.jpg", Some(Some(1L))), (3, "Two lines.jpg", Some(Some(2L))),
          (4, "C.jpg", Some(Some(3L))))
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

    "read back exactly a name starting with ', '= or = that an export wrote, one guard removed (#258)" in {
      val names = Seq("'@Beach.jpg", "'=x.jpg", "=x.jpg", "'Quoted.jpg", "''.jpg")
      val written = (Seq("filename", "file_id") +: names.zipWithIndex.map { case (n, i) => Seq(n, (i + 1).toString) })
        .map(Csv.uploadRow).mkString
      // the entries export's filename column, then re-uploaded as one
      (written must contain("''@Beach.jpg,1")) and (lines(written).map(_._2) === names) and
        (lines(Csv.uploadRow(Seq("filename")) + names.map(n => Csv.uploadRow(Seq(n))).mkString).map(_._2) === names)
    }

    "refuse a header with only file_id, and columns none of which holds file names" in {
      (refused(utf8("file_id\n101\n")) must beSome(RoundListCsv.NoNameKey)) and
        (refused(utf8("title,author\nCastle,X\nTower,Y\n")) must beSome(RoundListCsv.NoColumnKey)) and
        (refused(utf8("title;author\nCastle;X\n")) must beSome(RoundListCsv.NoColumnKey)) and
        // file_id named, but no column of names: the names are not guessed from the ids
        (refused(utf8("file_id,author\n101,X\n")) must beSome(RoundListCsv.NoNameKey))
    }
  }

  "an uploaded CSV whose columns are named otherwise, or not at all [2026-12-02]" should {

    "find the column of file names by what it holds, the header row skipped, numbered as the file's rows" in {
      (lines("title,author\nA.jpg,X\nFile:B b.jpg,Y\n") === Seq((2, "A.jpg", None), (3, "File:B b.jpg", None))) and
        (lines("author;Image\nX;A.jpg\n\nY;C.png\n") === Seq((2, "A.jpg", None), (4, "C.png", None))) and
        // a link to the file's page or to the file itself (full size, a thumbnail), and wiki markup, count too
        (lines("n,link\n1,https://commons.wikimedia.org/wiki/File:A.jpg\n" +
          "2,https://upload.wikimedia.org/wikipedia/commons/thumb/a/ab/B.jpg/800px-B.jpg\n" +
          "3,https://upload.wikimedia.org/wikipedia/commons/c/cd/C.jpg\n4,[[File:D.jpg|thumb]]\n")
          .map(_._1) === Seq(2, 3, 4, 5))
    }

    "find a column of names with a localised namespace, or none" in {
      lines("назва,автор\nФайл:Замок.jpg,X\nВежа.jpg,Y\n").map(_._2) === Seq("Файл:Замок.jpg", "Вежа.jpg")
    }

    "read a file without a header row: its first row is a file, not a header" in {
      lines("A.jpg,X,2024\nB.jpg,Y,2025\n") === Seq((1, "A.jpg", None), (2, "B.jpg", None))
    }

    "keep a file_id column the header names, and a column most of whose cells are files" in {
      (lines("photo,file_id\nA.jpg,101\nB.jpg,102\n") === Seq((2, "A.jpg", Some(Some(101L))),
        (3, "B.jpg", Some(Some(102L))))) and
        // a column of notes with one file name in it loses to the column of files
        (lines("note,photo\nsee A.jpg,A.jpg\nok,B.jpg\nok,C.jpg\n").map(_._2) === Seq("A.jpg", "B.jpg", "C.jpg"))
    }

    "still read one name per line as a list: a name with a comma stays whole" in {
      lines("File:Kyiv, Ukraine.jpg\nFile:Lviv, Ukraine.jpg\n").map(_._2) === Seq("File:Kyiv, Ukraine.jpg",
        "File:Lviv, Ukraine.jpg")
    }

    "refuse a quote that doesn't close, naming its row, never with the parser's text" in {
      RoundListCsv.toList(utf8("filename,file_id\nA.jpg,1\n\"B.jpg,2\nC.jpg,3\n")) must
        beLeft(RoundListCsv.Refused(RoundListCsv.UnclosedKey, Seq(3)))
    }

    "refuse an open quote at a cell's start before 10 MB of short lines quickly, naming its row (#258)" in {
      // about 5M lines in 10 MB: the record is never parsed again and again from its start
      val tenMegabytes = "filename,x\nA.jpg,1\n\"\n" + "a\n" * (5 * 1024 * 1024)
      val started = System.nanoTime()
      val refused = RoundListCsv.toList(utf8(tenMegabytes))
      val millis = (System.nanoTime() - started) / 1000000
      (refused must beLeft(RoundListCsv.Refused(RoundListCsv.UnclosedKey, Seq(3)))) and (millis must be_<(3000L))
    }

    "take a row whose other cell spans 200 lines, escaped quotes and CRLF" in {
      val description = (1 to 200).map(i => s"line $i").mkString("\r\n")
      (lines("filename,description,file_id\r\nA.jpg,\"" + description + "\",1\r\nC.jpg,,2\r\n") ===
        Seq((2, "A.jpg", Some(Some(1L))), (3, "C.jpg", Some(Some(2L))))) and
        (lines("filename,file_id\n\"A\n\n\nB.jpg\",1\n") === Seq((2, "A B.jpg", Some(Some(1L))))) and
        (lines("filename,file_id\n\"File:A \"\"b\"\".jpg\",1\n") === Seq((2, "File:A \"b\".jpg", Some(Some(1L)))))
    }

    "read a quote inside a cell as text, and text after a closing quote leniently (FastCSV's value, pinned)" in {
      (lines("filename,file_id\nFile:A \"b\".jpg,1\n") === Seq((2, "File:A \"b\".jpg", Some(Some(1L))))) and
        (lines("filename,file_id\n\"Hello\" bar.jpg,2\n") === Seq((2, "Hello bar.jpg", Some(Some(2L)))))
    }

    "end a row only at CR or LF: U+2028 is cell text" in {
      val separator = new String(Character.toChars(0x2028))
      lines(s"filename,file_id\nA${separator}B.jpg,1\nC.jpg,2\n") ===
        Seq((2, s"A${separator}B.jpg", Some(Some(1L))), (3, "C.jpg", Some(Some(2L))))
    }

    "refuse more rows naming a file than a list takes, with the list's limits" in {
      val rows = "filename\n" + (1 to RoundSourceSnapshot.MaxLines + 1).map(i => s"F$i.jpg").mkString("\n")
      val headerless = (1 to RoundSourceSnapshot.MaxLines + 1).map(i => s"F$i.jpg").mkString("\n")
      val columns = "filename,file_id\n" + (1 to RoundSourceSnapshot.MaxLines + 1).map(i => s"F$i.jpg,$i").mkString("\n")
      val tooLong =
        RoundListCsv.Refused(RoundListCsv.TooLongKey, Seq(RoundSourceSnapshot.MaxLines, RoundSourceSnapshot.MaxChars))
      (RoundListCsv.toList(utf8(rows)) must beLeft(tooLong)) and
        (RoundListCsv.toList(utf8(headerless)) must beLeft(tooLong)) and
        (RoundListCsv.toList(utf8(columns)) must beLeft(tooLong)) and
        (RoundListCsv.toList(utf8(columns.split("\n").dropRight(1).mkString("\n"))) must beRight) and
        (RoundSourceSnapshot.MaxLines === 100000)
    }

    "read a header with stray empty columns as columns, not as one (#258)" in {
      lines("filename,,,\nA.jpg,,,\nB.jpg,,,\n") === Seq((2, "A.jpg", None), (3, "B.jpg", None))
    }

    "take only an entries export's rows with status in, the others lines not taken, with their status (Q8)" in {
      val `export` = RoundSourceController.EntriesHeader.mkString(",") + "\n" +
        "A.jpg,101,File:A.jpg,in,fill,,,,,,,,\nB.jpg,102,File:B.jpg,dq,fill,,,,,,,coi,\n" +
        "C.jpg,103,File:C.jpg,deleted,fill,,,,,,,,\nD.jpg,104,File:D.jpg,odd,fill,,,,,,,,\n"
      val list = RoundListCsv.toList(utf8(`export`)).toOption.get
      val parsed = RoundSourceSnapshot.parse(list)
      def line(n: Int) = RoundSourceSnapshot.Line(n, parsed.find(_._1 == n).get._2, parsed.find(_._1 == n).get._3, None)
      // a file's own status column, not an export's (no added_how): read as any other column, ignored
      val own = RoundListCsv.toList(utf8("filename,status\nE.jpg,dq\n")).toOption.get
      (parsed.map(l => l._1 -> l._3) === Seq(2 -> "pending", 3 -> "unreadable", 4 -> "unreadable",
        5 -> "unreadable")) and
        (Seq(3, 4, 5).map(line(_).shownOutcome) === Seq("skipped_dq", "skipped_deleted", "skipped_other")) and
        (line(3).name === "B.jpg") and (line(3).givenPageId must beSome(102L)) and
        (line(3).statusKey === "round.source.outcome.skipped_dq") and
        (RoundSourceSnapshot.parse(own).map(_._3) === Seq("pending"))
    }

    "read the marker as it is written, case and all: another case is no marker (#269)" in {
      val upper = RoundSourceSnapshot.Line(1, "A.jpg\tROUND_STATUS=dq", "pending", None)
      (RoundSourceSnapshot.skippedStatus(upper.submitted) must beNone) and
        (RoundSourceSnapshot.titleOf(upper.submitted) must
          beSome) and (upper.shownOutcome === "pending")
    }

    "show a hand-typed status marker as other; a file that is no export never carries the marker (#269)" in {
      val forged = RoundSourceSnapshot.Line(1, "A.jpg" + RoundSourceSnapshot.SkippedMarker + "xyz", "unreadable", None)
      // a quoted cell of a file that is no export, holding the marker's text with a tab: an ordinary line, named A.jpg
      val quoted = RoundListCsv.toList(utf8("filename\n\"A.jpg\tround_status=dq\"\n")).toOption.get.split("\n").last
      // a headerless line with it: its tab kept, so its name is still the text before it (review of #269)
      val headerless = RoundListCsv.toList(utf8("A.jpg\tround_status=dq\n")).toOption.get.split("\n").last
      (forged.shownOutcome === "skipped_other") and (forged.statusKey === "round.source.outcome.skipped_other") and
        (Seq(quoted, headerless).map(RoundSourceSnapshot.skippedStatus) === Seq(None, None)) and
        (Seq(quoted, headerless).map(RoundSourceSnapshot.titleOf) === Seq(Some("File:A.jpg"), Some("File:A.jpg"))) and
        (RoundSourceSnapshot.parse(headerless).map(_._3) === Seq("pending"))
    }

    "not make a later line naming the same file a duplicate when an earlier one gives a file_id (#258)" in {
      val list = RoundListCsv.toList(utf8("filename,file_id\nA.jpg,999\nA.jpg,101\nB.jpg,\nB.jpg,\n")).toOption.get
      RoundSourceSnapshot.parse(list).map(l => l._1 -> l._3) === Seq(2 -> "pending", 3 -> "pending", 4 -> "pending",
        5 -> "duplicate")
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

    "refuse a line that opens a quote and never closes it, naming its row; a quote inside a name kept (#258)" in {
      (RoundListCsv.toList(utf8("File:A.jpg\n\n\"File:Broken.jpg\nC.jpg\n")) must
        beLeft(RoundListCsv.Refused(RoundListCsv.UnclosedKey, Seq(3)))) and
        (RoundListCsv.toList(utf8("\"File:Broken.jpg\n")) must beLeft(
          RoundListCsv.Refused(RoundListCsv.UnclosedKey, Seq(1)))) and
        // a file headed by only filename alike
        (RoundListCsv.toList(utf8("filename\nA.jpg\n\"Broken.jpg\n")) must
          beLeft(RoundListCsv.Refused(RoundListCsv.UnclosedKey, Seq(3)))) and
        (lines("File:The \"Best\".jpg\n\"Kyiv, old town.jpg\"\n\"A.jpg\",x\n") ===
          Seq((1, "File:The \"Best\".jpg", None), (2, "Kyiv, old town.jpg", None), (3, "\"A.jpg\",x", None))) and
        (lines("filename\nFile:The \"Best\".jpg\n\"Kyiv, old town.jpg\"\n") ===
          Seq((2, "File:The \"Best\".jpg", None), (3, "Kyiv, old town.jpg", None)))
    }
  }

  "the uploaded bytes" should {

    "be UTF-8, or UTF-16 by its BOM" in {
      val utf16 = Array(0xff.toByte, 0xfe.toByte) ++ "filename\nКиїв.jpg\n".getBytes(StandardCharsets.UTF_16LE)
      RoundListCsv.toList(utf16).map(_.split("\n").toSeq.filter(_.nonEmpty)) must beRight(Seq("Київ.jpg"))
    }

    "refuse anything else, and an empty file, by key" in {
      (refused("filename\nKöln.jpg\n".getBytes(StandardCharsets.ISO_8859_1)) must beSome(RoundListCsv.EncodingKey)) and
        // a Cyrillic file Excel saved as plain CSV in Windows-1251
        (refused("filename\nКиїв, Софія.jpg\n".getBytes(Charset.forName("windows-1251"))) must
          beSome(RoundListCsv.EncodingKey)) and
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
      val mismatch =
        RoundSourceSnapshot.Line(2, "A.jpg" + RoundSourceSnapshot.GivenIdMarker + "5", "unresolved", None, Some(6L))
      val unresolved = RoundSourceSnapshot.Line(3, "B.jpg", "unresolved", None, None)
      val badId = RoundSourceSnapshot.Line(4, "C.jpg" + RoundSourceSnapshot.GivenIdMarker + "x", "unreadable", None)
      (mismatch.statusKey === "round.source.outcome.mismatch") and (mismatch.status === RoundSourceSnapshot.Mismatch) and
        (unresolved.statusKey === "round.source.outcome.unresolved") and
        (badId.statusKey === "round.source.outcome.badid") and (mismatch.name === "A.jpg") and
        (mismatch.givenPageId must beSome(5L))
    }
  }
}
