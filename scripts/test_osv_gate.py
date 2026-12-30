"""Tests for the dependency-scan gate (scripts/osv_gate.py). Run with:

    python3 -m unittest discover -s scripts -p 'test_osv_gate.py' -v
"""
import contextlib
import datetime as dt
import io
import json
import os
import tempfile
import unittest
from pathlib import Path

import osv_gate

TODAY = dt.date(2026, 12, 30)


def report(*packages, path="/work/build/osv/regulus-ai-policy/gradle.lockfile"):
    return {"results": [{"source": {"path": path, "type": "lockfile"}, "packages": list(packages)}]}


def package(name, version, vuln_id, score="", rating=None, fixed="9.9.9"):
    vuln = {
        "id": vuln_id,
        "affected": [
            {
                "package": {"name": name, "ecosystem": "Maven"},
                "ranges": [{"type": "ECOSYSTEM", "events": [{"introduced": "0"}, {"fixed": fixed}]}],
            }
        ],
    }
    if rating:
        vuln["database_specific"] = {"severity": rating}
    return {
        "package": {"name": name, "version": version, "ecosystem": "Maven"},
        "vulnerabilities": [vuln],
        "groups": [{"ids": [vuln_id], "aliases": [vuln_id, "CVE-0000-0001"], "max_severity": score}],
    }


class GateTest(unittest.TestCase):
    def setUp(self):
        self.dir = Path(tempfile.mkdtemp())
        self.config = self.dir / "osv-scanner.toml"
        self.config.write_text("", encoding="utf-8")

    def run_gate(self, data):
        results = self.dir / "results.json"
        results.write_text(json.dumps(data), encoding="utf-8")
        return self.quiet_main(["--config", str(self.config), "--results", str(results)])

    def quiet_main(self, argv):
        # Keep the gate's ::error:: lines out of the CI log, where GitHub would show them as
        # annotations on a passing job, and keep it from writing to the real job summary.
        summary = os.environ.pop("GITHUB_STEP_SUMMARY", None)
        try:
            with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
                return osv_gate.main(argv)
        finally:
            if summary is not None:
                os.environ["GITHUB_STEP_SUMMARY"] = summary

    def test_high_cvss_fails(self):
        self.assertEqual(self.run_gate(report(package("a:b", "1.0", "GHSA-high", score="7.5"))), 1)

    def test_critical_cvss_fails(self):
        self.assertEqual(self.run_gate(report(package("a:b", "1.0", "GHSA-crit", score="9.8"))), 1)

    def test_medium_and_low_pass(self):
        data = report(package("a:b", "1.0", "GHSA-med", score="5.3"), package("c:d", "2.0", "GHSA-low", score="3.1"))
        self.assertEqual(self.run_gate(data), 0)

    def test_advisory_rating_used_without_cvss(self):
        self.assertEqual(self.run_gate(report(package("a:b", "1.0", "GHSA-x", rating="HIGH"))), 1)
        self.assertEqual(self.run_gate(report(package("a:b", "1.0", "GHSA-y", rating="MODERATE"))), 0)

    def test_clean_report_passes(self):
        self.assertEqual(self.run_gate({"results": []}), 0)

    def test_unreadable_report_is_an_error(self):
        missing = self.dir / "missing.json"
        self.assertEqual(self.quiet_main(["--config", str(self.config), "--results", str(missing)]), 2)

    def test_findings_merge_modules_and_report_fixed_version(self):
        data = report(package("a:b", "1.0", "GHSA-1", score="8.1", fixed="1.0.5"))
        data["results"].append(report(package("a:b", "1.0", "GHSA-1", score="8.1", fixed="1.0.5"),
                                      path="/w/build/osv/regulus-cli/gradle.lockfile")["results"][0])
        [row] = osv_gate.findings(data)
        self.assertEqual(row["modules"], {"regulus-ai-policy", "regulus-cli"})
        self.assertEqual(row["fixed"], ["1.0.5"])
        self.assertEqual(row["aliases"], ["CVE-0000-0001"])
        self.assertEqual(row["level"], "high")


class SuppressionFileTest(unittest.TestCase):
    def check(self, text):
        path = Path(tempfile.mkdtemp()) / "osv-scanner.toml"
        path.write_text(text, encoding="utf-8")
        return osv_gate.check_config(path, TODAY)

    def test_complete_entry_is_accepted(self):
        self.assertEqual(self.check('[[IgnoredVulns]]\nid = "GHSA-1"\neffectiveUntil = 2027-03-01\nreason = "unused"\n'), [])

    def test_entry_without_reason_is_rejected(self):
        [problem] = self.check('[[IgnoredVulns]]\nid = "GHSA-1"\neffectiveUntil = 2027-03-01\n')
        self.assertIn("no reason", problem)

    def test_entry_without_expiry_is_rejected(self):
        [problem] = self.check('[[IgnoredVulns]]\nid = "GHSA-1"\nreason = "unused"\n')
        self.assertIn("no effectiveUntil", problem)

    def test_expired_entry_is_rejected(self):
        [problem] = self.check('[[IgnoredVulns]]\nid = "GHSA-1"\neffectiveUntil = 2026-12-01\nreason = "unused"\n')
        self.assertIn("expired on 2026-12-01", problem)

    def test_other_suppression_mechanisms_are_rejected(self):
        [problem] = self.check('[[PackageOverrides]]\nname = "a:b"\nignore = true\n')
        self.assertIn("PackageOverrides", problem)

    def test_checked_in_file_is_valid(self):
        path = Path(__file__).resolve().parent.parent / "config" / "osv-scanner.toml"
        self.assertEqual(osv_gate.check_config(path, dt.date.today()), [])


if __name__ == "__main__":
    unittest.main()
