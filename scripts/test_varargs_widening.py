"""Tests of scripts/varargs-widening.py on lines scalac 2.13.18's -Vprint:typer printed."""
import importlib.util
import io
import os
import tempfile
import unittest
from contextlib import redirect_stdout

_path = os.path.join(os.path.dirname(os.path.abspath(__file__)), "varargs-widening.py")
_spec = importlib.util.spec_from_file_location("varargs_widening", _path)
vw = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(vw)

ANNOT = " @scala.reflect.internal.annotations.uncheckedBounds"
# create(10) with create(ids: Long*)(implicit s: S = AutoS): the miscompiled shape
WIDENED = "  <artifact> val x$1: Seq[Long]" + ANNOT + " = scala.collection.immutable.Seq.apply[Int](10);"
# create(10L), and a tuple element type with nested brackets
SAME = "  <artifact> val x$1: Seq[Long]" + ANNOT + " = scala.collection.immutable.Seq.apply[Long](10L);"
NESTED = ("  <artifact> val x$5: Seq[(Int, scala.collection.immutable.Map[String,Long])]" + ANNOT
          + " = scala.collection.immutable.Seq.apply[(Int, scala.collection.immutable.Map[String,Long])]"
          + "(scala.Tuple2.apply[Int, scala.collection.immutable.Map[String,Long]](1, m));")
NOT_VARARGS = "  <artifact> val x$9: Int(1) = 1;"


def control(*lines):
    return ["[[syntax trees at end of                     typer]] // VarargsWideningControl.scala",
            WIDENED, " // Other.scala"] + list(lines)


class ScanTest(unittest.TestCase):
    def test_a_literal_built_narrower_than_declared_is_a_mismatch(self):
        count, hits = vw.scan([" // R.scala", WIDENED])
        self.assertEqual(1, count)
        self.assertEqual([("R.scala", 2, "Long", "Int")], hits)

    def test_same_type_and_nested_brackets_are_counted_not_reported(self):
        count, hits = vw.scan([SAME, NESTED, NOT_VARARGS])
        self.assertEqual(2, count)
        self.assertEqual([], hits)

    def test_boxing_into_any_is_not_a_widening(self):
        line = "val x$1: Seq[Any]" + ANNOT + " = scala.collection.immutable.Seq.apply[Int](1);"
        self.assertEqual([], vw.scan(["<artifact> " + line])[1])

    def test_sbt_colours_are_ignored(self):
        self.assertEqual(1, len(vw.scan(["\x1b[0m" + WIDENED + "\x1b[0m"])[1]))


class MainTest(unittest.TestCase):
    def run_main(self, lines):
        with tempfile.TemporaryDirectory() as d:
            path = os.path.join(d, "typer.log")
            with open(path, "w", encoding="utf-8") as f:
                f.write("\n".join(lines) + "\n")
            out = io.StringIO()
            with redirect_stdout(out):
                code = vw.main(["varargs-widening.py", path])
            return code, out.getvalue()

    def test_only_the_control_passes(self):
        code, out = self.run_main(control(SAME, NESTED))
        self.assertEqual(0, code, out)
        self.assertIn("lifted varargs: 3, mismatched outside the control: 0, control found: yes", out)

    def test_a_mismatch_outside_the_control_fails(self):
        code, out = self.run_main(control(SAME, WIDENED))
        self.assertEqual(1, code, out)
        self.assertIn("(Other.scala): Seq[Long] built as Seq.apply[Int]", out)

    def test_a_scan_without_the_control_is_blind(self):
        code, out = self.run_main([" // Other.scala", SAME])
        self.assertEqual(2, code, out)
        self.assertIn("blind", out)


if __name__ == "__main__":
    unittest.main()
