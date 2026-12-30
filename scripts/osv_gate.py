#!/usr/bin/env python3
"""Gate for the dependency-scan CI job.

Reads OSV-Scanner's JSON report for the runtime classpaths of the shipped modules
(written by `./gradlew osvLockfile`), prints one row per finding, and exits 1 when a
finding is rated high or critical. It also checks the suppression file: every
`[[IgnoredVulns]]` entry needs an `id`, a `reason` and an `effectiveUntil` date that has
not passed, and nothing else may be suppressed there.

    python3 scripts/osv_gate.py --config config/osv-scanner.toml \
        --results build/osv/results.json --summary build/osv/summary.md

Exit codes: 0 no high or critical finding, 1 a high or critical finding or a bad
suppression entry, 2 the report could not be read.
"""
from __future__ import annotations

import argparse
import datetime as dt
import json
import os
import sys
import tomllib
from pathlib import Path

BLOCKING = ("critical", "high")
# GitHub advisories carry a qualitative rating; GHSA calls medium "MODERATE".
QUALITATIVE = {"CRITICAL": "critical", "HIGH": "high", "MODERATE": "medium", "MEDIUM": "medium", "LOW": "low"}


def check_config(path: Path, today: dt.date) -> list[str]:
    """Returns the problems in the suppression file; an empty list means it is fine."""
    with path.open("rb") as handle:
        config = tomllib.load(handle)
    problems = []
    for key in config:
        if key != "IgnoredVulns":
            problems.append(f"{path}: only [[IgnoredVulns]] entries are allowed here, found '{key}'")
    for index, entry in enumerate(config.get("IgnoredVulns", []), start=1):
        label = entry.get("id") or f"entry {index}"
        if not str(entry.get("id", "")).strip():
            problems.append(f"{path}: entry {index} has no id")
        if not str(entry.get("reason", "")).strip():
            problems.append(f"{path}: {label} has no reason")
        until = entry.get("effectiveUntil")
        if isinstance(until, dt.datetime):
            until = until.date()
        if not isinstance(until, dt.date):
            problems.append(f"{path}: {label} has no effectiveUntil date")
        elif until < today:
            problems.append(f"{path}: {label} expired on {until.isoformat()}; review it again or remove it")
    return problems


def level(score: str, vulns: list[dict]) -> str:
    """Rates a group of aliased advisories from its CVSS score, else the advisory's own rating."""
    try:
        value = float(score)
    except (TypeError, ValueError):
        value = None
    if value is not None:
        if value >= 9.0:
            return "critical"
        if value >= 7.0:
            return "high"
        if value >= 4.0:
            return "medium"
        if value > 0.0:
            return "low"
    ratings = [
        QUALITATIVE.get(str((v.get("database_specific") or {}).get("severity", "")).upper()) for v in vulns
    ]
    for name in ("critical", "high", "medium", "low"):
        if name in ratings:
            return name
    return "unknown"


def fixed_versions(vulns: list[dict], package: str) -> list[str]:
    fixed = set()
    for vuln in vulns:
        for affected in vuln.get("affected", []):
            if (affected.get("package") or {}).get("name") != package:
                continue
            for rng in affected.get("ranges", []):
                for event in rng.get("events", []):
                    if "fixed" in event:
                        fixed.add(event["fixed"])
    return sorted(fixed)


def findings(report: dict) -> list[dict]:
    """One finding per package version and advisory group, with the modules it appears in."""
    merged: dict[tuple, dict] = {}
    for result in report.get("results") or []:
        module = Path((result.get("source") or {}).get("path", "?")).parent.name
        for pkg in result.get("packages") or []:
            name = pkg["package"]["name"]
            version = pkg["package"].get("version", "")
            by_id = {v["id"]: v for v in pkg.get("vulnerabilities") or []}
            for group in pkg.get("groups") or []:
                ids = sorted(group.get("ids") or [])
                vulns = [by_id[i] for i in ids if i in by_id]
                key = (name, version, tuple(ids))
                entry = merged.setdefault(
                    key,
                    {
                        "package": name,
                        "version": version,
                        "ids": ids,
                        "aliases": sorted(set(group.get("aliases") or []) - set(ids)),
                        "score": group.get("max_severity") or "",
                        "level": level(group.get("max_severity"), vulns),
                        "fixed": fixed_versions(vulns, name),
                        "modules": set(),
                    },
                )
                entry["modules"].add(module)
    order = {name: rank for rank, name in enumerate(("critical", "high", "medium", "low", "unknown"))}
    return sorted(merged.values(), key=lambda f: (order[f["level"]], f["package"], f["version"]))


def summary(rows: list[dict], problems: list[str]) -> str:
    lines = ["## Dependency scan (OSV-Scanner)", ""]
    blocking = [r for r in rows if r["level"] in BLOCKING]
    if rows:
        lines += [
            f"{len(rows)} finding(s), {len(blocking)} high or critical.",
            "",
            "| Severity | Package | Version | Advisory | Aliases | Fixed in | Modules |",
            "|---|---|---|---|---|---|---|",
        ]
        for r in rows:
            severity = r["level"] + (f" ({r['score']})" if r["score"] else "")
            lines.append(
                f"| {severity} | `{r['package']}` | {r['version']} | {', '.join(r['ids'])} | "
                f"{', '.join(r['aliases']) or '-'} | {', '.join(r['fixed']) or '-'} | "
                f"{', '.join(sorted(r['modules']))} |"
            )
    else:
        lines.append("No known advisories in the runtime classpath of the shipped modules.")
    if problems:
        lines += ["", "Suppression file problems:", ""] + [f"- {p}" for p in problems]
    return "\n".join(lines) + "\n"


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("--config", type=Path, required=True, help="the reviewed suppression file")
    parser.add_argument("--results", type=Path, required=True, help="OSV-Scanner JSON report")
    parser.add_argument("--summary", type=Path, help="where to write the Markdown summary")
    args = parser.parse_args(argv)

    problems = check_config(args.config, dt.date.today())
    try:
        report = json.loads(args.results.read_text(encoding="utf-8"))
    except (OSError, ValueError) as error:
        print(f"cannot read the OSV-Scanner report {args.results}: {error}", file=sys.stderr)
        return 2
    rows = findings(report)
    text = summary(rows, problems)
    print(text)
    if args.summary:
        args.summary.parent.mkdir(parents=True, exist_ok=True)
        args.summary.write_text(text, encoding="utf-8")
    if os.environ.get("GITHUB_STEP_SUMMARY"):
        with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as handle:
            handle.write(text)

    blocking = [r for r in rows if r["level"] in BLOCKING]
    for r in blocking:
        print(
            f"::error::{r['level']} {', '.join(r['ids'])} in {r['package']} {r['version']}"
            f" (fixed in {', '.join(r['fixed']) or 'no release yet'})"
        )
    for problem in problems:
        print(f"::error::{problem}")
    return 1 if blocking or problems else 0


if __name__ == "__main__":
    sys.exit(main())
