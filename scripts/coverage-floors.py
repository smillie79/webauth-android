#!/usr/bin/env python3
"""Check the D-42 component coverage floors against a JaCoCo XML report.

Usage: coverage-floors.py app/build/reports/jacoco/jacocoTestReport/jacocoTestReport.xml
"""
import fnmatch
import sys
import xml.etree.ElementTree as ET

# Patterns are exact class names unless they contain a shell wildcard; `*`
# includes generated DAO lambdas or screen helper classes split out of a
# screen component.
FLOORS = [
    ("VaultRepository", ["au/com/webauth/data/VaultRepository"], 90.0),
    (
        "Deletion journal / operation store",
        [
            "au/com/webauth/data/DeletionOperationDao_Impl*",
            "au/com/webauth/data/DeletionOperationEntity",
            "au/com/webauth/data/SigningOperationDao_Impl*",
            "au/com/webauth/data/SigningOperationEntity",
            "au/com/webauth/consistency/DeletionStateMachine",
            "au/com/webauth/data/DeletionFailurePolicy",
        ],
        95.0,
    ),
    (
        "Atomic file replacement",
        ["au/com/webauth/io/AtomicFiles", "au/com/webauth/DocumentFileStore"],
        95.0,
    ),
    (
        "Signing operation coordinator",
        [
            "au/com/webauth/data/SigningOperationDao_Impl*",
            "au/com/webauth/data/SigningOperationEntity",
            "au/com/webauth/consistency/SigningStateMachine",
            "au/com/webauth/data/SignResponse",
            "au/com/webauth/data/PriorSigning",
            "au/com/webauth/data/SigningOutcomeMessages",
            "au/com/webauth/data/SigningFailurePolicy",
        ],
        90.0,
    ),
    (
        "Error classification",
        [
            "au/com/webauth/consistency/TransportErrorClassifier",
            "au/com/webauth/data/DeletionFailurePolicy",
            "au/com/webauth/data/SigningFailurePolicy",
        ],
        95.0,
    ),
    (
        "Synchronisation controller",
        [
            "au/com/webauth/VaultSyncPolicy",
            "au/com/webauth/consistency/SyncScreenPolicy",
            "au/com/webauth/data/LegacyBookkeeping",
            "au/com/webauth/data/RoomBookkeeping*",
        ],
        90.0,
    ),
    (
        "DocumentsActivity (+ extracted text)",
        ["au/com/webauth/DocumentsActivity", "au/com/webauth/ui/DocumentScreenText"],
        60.0,
    ),
    (
        "VaultFragment (+ extracted views)",
        [
            "au/com/webauth/ui/VaultFragment",
            "au/com/webauth/ui/VaultAuthScreens",
            "au/com/webauth/ui/VaultLobbyScreen",
            "au/com/webauth/ui/VaultStatusScreens",
        ],
        70.0,
    ),
]


def main() -> int:
    if len(sys.argv) != 2:
        print("usage: coverage-floors.py <jacoco.xml>", file=sys.stderr)
        return 2
    root = ET.parse(sys.argv[1]).getroot()
    classes = {}
    aggregate_covered = 0
    aggregate_total = 0
    for pkg in root.findall("package"):
        for cls in pkg.findall("class"):
            name = cls.get("name")
            counters = {
                c.get("type"): (int(c.get("covered", 0)), int(c.get("missed", 0)))
                for c in cls.findall("counter")
            }
            line_covered, line_missed = counters.get("LINE", (0, 0))
            classes[name] = (line_covered, line_covered + line_missed)
            aggregate_covered += line_covered
            aggregate_total += line_covered + line_missed

    failed = False
    print("D-42 coverage floors (line coverage)")
    for label, prefixes, floor in FLOORS:
        covered = 0
        total = 0
        selected = []
        for name, (c, t) in classes.items():
            if any(fnmatch.fnmatchcase(name, pattern) for pattern in prefixes):
                covered += c
                total += t
                selected.append(name)
        pct = (100.0 * covered / total) if total else 0.0
        status = "PASS" if pct >= floor else "FAIL"
        if pct < floor:
            failed = True
        print(f"  {status:4s} {label:38s} {pct:5.1f}% ({covered}/{total}) floor {floor:.0f}%")
        if not selected:
            print(f"       (no classes matched {prefixes})")
            failed = True

    aggregate_pct = (100.0 * aggregate_covered / aggregate_total) if aggregate_total else 0.0
    status = "PASS" if aggregate_pct >= 35.0 else "FAIL"
    if aggregate_pct < 35.0:
        failed = True
    print(f"  {status:4s} {'Application aggregate':38s} {aggregate_pct:5.1f}% ({aggregate_covered}/{aggregate_total}) floor 35%")
    return 1 if failed else 0


if __name__ == "__main__":
    raise SystemExit(main())
