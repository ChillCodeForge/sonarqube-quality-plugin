#!/usr/bin/env python3
"""Fail when a JaCoCo XML report has an uncovered line or branch.

A line is uncovered when ``mi > 0 and ci == 0``; a branch is uncovered when
``mb > 0``. Exit status: 0 fully covered, 1 gaps found, 2 no usable report.
"""

from __future__ import annotations

import sys
from pathlib import Path

from defusedxml import ElementTree as ET

COUNTERS = ("nr", "mi", "ci", "mb", "cb")


def find_gaps(path: Path) -> list[str]:
    """Return one message per gap line and missed total; raise on an unusable report."""
    root = ET.parse(path).getroot()
    if root.tag != "report":
        raise ValueError(f"root element is <{root.tag}>, not a JaCoCo <report>")
    gaps: list[str] = []
    checked = 0
    for package in root.iter("package"):
        for source in package.findall("sourcefile"):
            name = f"{package.get('name')}/{source.get('name')}"
            for line in source.findall("line"):
                values = [line.get(counter, "") for counter in COUNTERS]
                if not all(value.isdecimal() for value in values):
                    raise ValueError(f"{name}: <line> needs non-negative integers {', '.join(COUNTERS)}")
                number, missed, covered, missed_branches, _ = map(int, values)
                checked += 1
                kinds = []
                if missed > 0 and covered == 0:
                    kinds.append("uncovered line")
                if missed_branches > 0:
                    kinds.append("uncovered branch")
                if kinds:
                    gaps.append(f"{name}:{number}: {', '.join(kinds)}")
    # A report without line data proves nothing, so it must not pass.
    if not checked or checked != sum(1 for _ in root.iter("line")):
        raise ValueError("report has no line data, or <line> elements outside a package source file")
    # The totals also cover classes JaCoCo could not attribute to a source line.
    for counter in root.findall("counter"):
        kind, missed_total = counter.get("type"), counter.get("missed")
        if kind in ("LINE", "BRANCH") and missed_total != "0":
            gaps.append(f"report total: {missed_total} missed {kind}")
    return gaps


def main(argv: list[str]) -> int:
    if len(argv) != 1:
        print("usage: check_jacoco_full_coverage.py <jacoco.xml>", file=sys.stderr)
        return 2
    try:
        gaps = find_gaps(Path(argv[0]))
    except (OSError, LookupError, ET.ParseError, ValueError) as problem:
        print(f"error: cannot check {argv[0]}: {problem}", file=sys.stderr)
        return 2
    for gap in gaps:
        print(gap)
    if gaps:
        print(f"{len(gaps)} coverage gap(s)")
        return 1
    print("every line and branch is covered")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
