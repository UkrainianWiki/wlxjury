#!/usr/bin/env python3
"""Scan scalac's -Vprint:typer output for varargs lifted with a narrower element type.

Scala 2.13.18 miscompiles a numeric literal widened into varargs when the call's arguments are
lifted into temporary vals (a later list's default used, or named arguments reordered): the lifted
val is declared Seq[Long] but built as Seq.apply[Int](10), and unboxing it throws
ClassCastException at run time (dependencies practices §1.2b). The typer prints every lifted
varargs as

    <artifact> val x$1: Seq[Long] ... = scala.collection.immutable.Seq.apply[Int](10);

and this script reports each one whose built element type is a numeric value type that differs
from the declared one.

The positive control, scripts/testdata/varargs-widening/VarargsWideningControl.scala, is added to
the scan's compile and must be reported: if it is not, the scan is blind (the printer's format
changed, or the option didn't reach the compiler) and the script fails.

Usage (the sbt run's output is saved under target/checks/ by agent-check.py):

    python3 scripts/varargs-widening.py target/checks/<the run's log>

Exit codes: 0 only the control, 1 another mismatch, 2 the control missing or no typer output.
"""
import re
import sys

CONTROL_FILE = "VarargsWideningControl.scala"

NUMERIC = {"Byte", "Short", "Char", "Int", "Long", "Float", "Double"}
# Boxing into these is not a widening: the boxed value is what the element type expects.
TOP = {"Any", "AnyVal"}

_HEADER = re.compile(r"^\s*(?:\[\[syntax trees at end of\s+typer\]\])?\s*// (\S+\.(?:scala|java))\s*$")
_LIFTED = re.compile(r"<artifact> val x\$\d+: (?:[\w.]*\.)?Seq\[")
_APPLY = re.compile(r"= (?:[\w.]*\.)?Seq\.apply\[")
_ANSI = re.compile(r"\x1b\[[0-9;]*m")


def _bracketed(text, start):
    """The text from start up to the ']' that closes the '[' just before start, else None."""
    depth = 1
    for i in range(start, len(text)):
        if text[i] == "[":
            depth += 1
        elif text[i] == "]":
            depth -= 1
            if depth == 0:
                return text[start:i]
    return None


def _simple(type_name):
    name = type_name.strip()
    return name[len("scala."):] if name.startswith("scala.") else name


def lifted_varargs(line):
    """(declared, built) element types of a lifted varargs val on this line, else None."""
    lifted = _LIFTED.search(line)
    if not lifted:
        return None
    declared = _bracketed(line, lifted.end())
    apply = _APPLY.search(line, lifted.end())
    if declared is None or not apply:
        return None
    built = _bracketed(line, apply.end())
    if built is None:
        return None
    return _simple(declared), _simple(built)


def is_mismatch(declared, built):
    return built in NUMERIC and declared != built and declared not in TOP


def scan(lines):
    """Returns (count of lifted varargs, [(file, line number, declared, built)] mismatches)."""
    current = "?"
    count = 0
    mismatches = []
    for number, raw in enumerate(lines, 1):
        line = _ANSI.sub("", raw.rstrip("\n"))
        header = _HEADER.match(line)
        if header:
            current = header.group(1)
            continue
        found = lifted_varargs(line)
        if found is None:
            continue
        count += 1
        if is_mismatch(*found):
            mismatches.append((current, number) + found)
    return count, mismatches


def main(argv):
    if len(argv) < 2:
        print(__doc__.strip().splitlines()[0])
        print("usage: varargs-widening.py <typer output>...")
        return 2
    count = 0
    mismatches = []
    for path in argv[1:]:
        with open(path, encoding="utf-8", errors="replace") as f:
            c, m = scan(f)
        count += c
        mismatches += [(path,) + hit for hit in m]
    control = [hit for hit in mismatches if hit[1] == CONTROL_FILE]
    others = [hit for hit in mismatches if hit[1] != CONTROL_FILE]
    print("lifted varargs: %d, mismatched outside the control: %d, control found: %s"
          % (count, len(others), "yes" if control else "no"))
    for path, source, number, declared, built in others:
        print("%s:%d (%s): Seq[%s] built as Seq.apply[%s]" % (path, number, source, declared, built))
    if others:
        return 1
    if not control:
        print("The control was not reported: the scan is blind (was -Vprint:typer on, and the control "
              "source in the compile?).")
        return 2
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
