#!/usr/bin/env python3
"""Fail when a JaCoCo XML report has an uncovered line or branch.

A line is uncovered when ``mi > 0 and ci == 0``; a branch is uncovered when
``mb > 0``. Exit status: 0 fully covered, 1 gaps found, 2 no usable report.
"""

from __future__ import annotations

import sys
from pathlib import Path
from typing import Any

from defusedxml import ElementTree as ET

COUNTERS = ("nr", "mi", "ci", "mb", "cb")


def gap_kinds(line: Any, name: str) -> tuple[str, list[str]]:
    """Return the line number and what is uncovered on it."""
    values = [line.get(counter, "") for counter in COUNTERS]
    if not all(value.isdecimal() for value in values):
        raise ValueError(f"{name}: <line> needs non-negative integers {', '.join(COUNTERS)}")
    number, missed, covered, missed_branches, _ = map(int, values)
    kinds = []
    if missed > 0 and covered == 0:
        kinds.append("uncovered line")
    if missed_branches > 0:
        kinds.append("uncovered branch")
    return str(number), kinds


def line_gaps(root: Any) -> list[str]:
    """Check every source line; a report without line data proves nothing."""
    lines = [
        (f"{package.get('name')}/{source.get('name')}", line)
        for package in root.iter("package")
        for source in package.findall("sourcefile")
        for line in source.findall("line")
    ]
    if not lines or len(lines) != sum(1 for _ in root.iter("line")):
        raise ValueError("report has no line data, or <line> elements outside a package source file")
    gaps = []
    for name, line in lines:
        number, kinds = gap_kinds(line, name)
        if kinds:
            gaps.append(f"{name}:{number}: {', '.join(kinds)}")
    return gaps


def total_gaps(root: Any) -> list[str]:
    """The totals also cover classes JaCoCo could not attribute to a source line."""
    return [
        f"report total: {counter.get('missed')} missed {counter.get('type')}"
        for counter in root.findall("counter")
        if counter.get("type") in ("LINE", "BRANCH") and counter.get("missed") != "0"
    ]


def find_gaps(path: Path) -> list[str]:
    """Return one message per gap line and missed total; raise on an unusable report."""
    root = ET.parse(path).getroot()
    if root.tag != "report":
        raise ValueError(f"root element is <{root.tag}>, not a JaCoCo <report>")
    return line_gaps(root) + total_gaps(root)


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
