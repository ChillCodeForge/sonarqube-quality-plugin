"""Tests for the backend full-coverage predicate over a JaCoCo XML report."""

from __future__ import annotations

import contextlib
import io
import runpy
import sys
import tempfile
import unittest
from importlib import import_module
from pathlib import Path
from unittest.mock import patch


REPOSITORY = Path(__file__).resolve().parents[2]
CHECKER = REPOSITORY / "scripts" / "check_jacoco_full_coverage.py"
sys.path.insert(0, str(REPOSITORY / "scripts"))
checker = import_module("check_jacoco_full_coverage")

COVERED = '<line nr="7" mi="0" ci="4" mb="0" cb="2"/>'


def report(*lines: str) -> str:
    """A report shaped like jacoco-maven-plugin writes it, DOCTYPE included."""
    return (
        '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        '<!DOCTYPE report PUBLIC "-//JACOCO//DTD Report 1.1//EN" "report.dtd">'
        '<report name="synthetic"><package name="a/b">'
        f'<sourcefile name="C.java">{"".join(lines)}</sourcefile>'
        "</package></report>"
    )


class JacocoFullCoverageTest(unittest.TestCase):
    def run_checker(self, content: str | None) -> tuple[int, str]:
        with tempfile.TemporaryDirectory() as temporary_directory:
            path = Path(temporary_directory) / "jacoco.xml"
            if content is not None:
                path.write_text(content, encoding="utf-8")
            output = io.StringIO()
            with contextlib.redirect_stdout(output), contextlib.redirect_stderr(output):
                status = checker.main([str(path)])
            return status, output.getvalue()

    def test_fully_covered_report_passes(self) -> None:
        status, output = self.run_checker(report(COVERED, '<line nr="8" mi="0" ci="1" mb="0" cb="0"/>'))
        self.assertEqual(0, status, output)

    def test_uncovered_line_fails_and_is_named(self) -> None:
        status, output = self.run_checker(report(COVERED, '<line nr="9" mi="3" ci="0" mb="0" cb="0"/>'))
        self.assertEqual(1, status, output)
        self.assertIn("a/b/C.java:9: uncovered line", output)

    def test_uncovered_branch_fails_and_is_named(self) -> None:
        status, output = self.run_checker(report('<line nr="10" mi="0" ci="5" mb="1" cb="1"/>'))
        self.assertEqual(1, status, output)
        self.assertIn("a/b/C.java:10: uncovered branch", output)

    def test_partly_covered_line_without_missed_branch_passes(self) -> None:
        status, output = self.run_checker(report('<line nr="11" mi="2" ci="3" mb="0" cb="0"/>'))
        self.assertEqual(0, status, output)

    def test_every_gap_is_listed_across_grouped_packages(self) -> None:
        content = (
            '<report name="r"><group name="g"><package name="p">'
            '<sourcefile name="A.java"><line nr="1" mi="1" ci="0" mb="0" cb="0"/></sourcefile>'
            '<sourcefile name="B.java"><line nr="2" mi="1" ci="0" mb="2" cb="0"/></sourcefile>'
            "</package></group></report>"
        )
        status, output = self.run_checker(content)
        self.assertEqual(1, status, output)
        self.assertIn("p/A.java:1: uncovered line", output)
        self.assertIn("p/B.java:2: uncovered line, uncovered branch", output)

    def test_zero_and_instruction_totals_pass(self) -> None:
        totals = (
            '<counter type="INSTRUCTION" missed="2" covered="9"/>'
            '<counter type="LINE" missed="0" covered="1"/>'
            '<counter type="BRANCH" missed="0" covered="2"/>'
        )
        status, output = self.run_checker(report(COVERED).replace("</report>", f"{totals}</report>"))
        self.assertEqual(0, status, output)

    def test_missed_totals_without_a_matching_line_fail(self) -> None:
        for kind in ("LINE", "BRANCH"):
            with self.subTest(kind):
                content = report(COVERED).replace(
                    "</report>", f'<counter type="{kind}" missed="9" covered="1"/></report>'
                )
                status, output = self.run_checker(content)
                self.assertEqual(1, status, output)
                self.assertIn(f"report total: 9 missed {kind}", output)

    def test_unreadable_or_untrustworthy_reports_are_errors_not_results(self) -> None:
        cases = {
            "missing file": None,
            "empty file": "",
            "truncated XML": report(COVERED)[:-20],
            "unknown encoding": '<?xml version="1.0" encoding="bogus"?><report/>',
            "entity declaration": report(COVERED).replace(
                ' "report.dtd">', ' "report.dtd" [<!ENTITY a "b">]>'
            ),
            "not a JaCoCo report": report(COVERED).replace("report", "coverage"),
            "stray line beside valid ones": report(COVERED).replace("</report>", f"{COVERED}</report>"),
            "no line data": report(),
            "line outside a source file": f'<report name="r">{COVERED}</report>',
            "attribute absent": report('<line nr="1" mi="0" ci="1" mb="0"/>'),
            "attribute not a number": report('<line nr="1" mi="x" ci="1" mb="0" cb="0"/>'),
            "negative count": report('<line nr="1" mi="0" ci="1" mb="-1" cb="0"/>'),
            "gap before a broken line": report(
                '<line nr="1" mi="1" ci="0" mb="0" cb="0"/>', '<line nr="2"/>'
            ),
        }
        for name, content in cases.items():
            with self.subTest(name):
                status, output = self.run_checker(content)
                self.assertEqual(2, status, output)
                self.assertIn("error:", output)

    def test_wrong_argument_count_is_a_usage_error(self) -> None:
        for argv in ([], ["a.xml", "b.xml"]):
            with self.subTest(argv=argv), contextlib.redirect_stderr(io.StringIO()):
                self.assertEqual(2, checker.main(argv))

    def test_script_exit_status_is_the_result(self) -> None:
        with (
            patch.object(sys, "argv", [str(CHECKER)]),
            contextlib.redirect_stderr(io.StringIO()),
            self.assertRaises(SystemExit) as raised,
        ):
            runpy.run_path(str(CHECKER), run_name="__main__")
        self.assertEqual(2, raised.exception.code)


if __name__ == "__main__":
    unittest.main()
