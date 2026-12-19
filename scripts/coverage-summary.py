#!/usr/bin/env python3
"""Print a compact JaCoCo coverage summary from the XML report."""

from __future__ import annotations

import sys
import xml.etree.ElementTree as ET


def main() -> int:
    if len(sys.argv) != 2:
        print("usage: coverage-summary.py <jacoco-report.xml>", file=sys.stderr)
        return 2
    root = ET.parse(sys.argv[1]).getroot()
    print("JaCoCo coverage summary")
    for counter in root.findall("counter"):
        kind = counter.attrib["type"]
        covered = int(counter.attrib["covered"])
        missed = int(counter.attrib["missed"])
        total = covered + missed
        pct = (100.0 * covered / total) if total else 0.0
        print(f"  {kind:12s} {covered:5d}/{total:<5d} ({pct:5.1f}%)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
