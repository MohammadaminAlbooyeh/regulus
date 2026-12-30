#!/usr/bin/env python3
"""Run the three voicegate cases against a local regulus-server (stdlib only, offline).

Start the server first (see README.md). Optional environment variables:
  REGULUS_SERVER_URL    default http://127.0.0.1:8787
  REGULUS_SERVER_TOKEN  bearer token if the server was started with --token
  REGULUS_AUDIT_FILE    if set, assert one new audit line per check
"""
import json
import os
import urllib.request

URL = os.environ.get("REGULUS_SERVER_URL", "http://127.0.0.1:8787").rstrip("/")
TOKEN = os.environ.get("REGULUS_SERVER_TOKEN", "")
AUDIT_FILE = os.environ.get("REGULUS_AUDIT_FILE")

BASE_CONTEXT = {
    "app_name": "voicegate",
    "agent_name": "service",
    "tenant_id": "acme-uk",
    "user_id": "desk-operator",
    "session_id": "voicegate-req-1",
    "invocation_id": "voicegate-inv-1",
    "purpose_code": "COMPLAINT_INVESTIGATION",
    "region": "europe-west2",
}

CASES = [
    (
        "voicegate.delete_job",
        {},
        "require_confirmation",
        "voicegate_delete_job_confirmation",
        "voicegate.retention.control.3",
    ),
    (
        "voicegate.read_transcript",
        {},
        "allow",
        None,
        None,
    ),
    (
        "voicegate.export_bundle",
        {},
        "block",
        "reviewer_required",
        "FCA SYSC 3.2.6R",
    ),
]


def audit_lines():
    if not AUDIT_FILE:
        return None
    with open(AUDIT_FILE, encoding="utf-8") as f:
        return sum(1 for line in f if line.strip())


def check(target, attributes, decision, code, clause):
    body = {
        "phase": "tool",
        "context": {**BASE_CONTEXT, "attributes": attributes},
        "target": target,
    }
    headers = {"Content-Type": "application/json"}
    if TOKEN:
        headers["Authorization"] = "Bearer " + TOKEN
    req = urllib.request.Request(
        URL + "/v1/check", data=json.dumps(body).encode(), headers=headers, method="POST"
    )
    with urllib.request.urlopen(req, timeout=10) as resp:
        result = json.load(resp)
    expected = {"decision": decision, "code": code, "clause": clause}
    actual = {k: result.get(k) for k in expected}
    if actual != expected:
        raise AssertionError(f"{target}: expected {expected}, got {actual}")
    if not result.get("audit") or "event_hash" not in result["audit"]:
        raise AssertionError(f"{target}: missing audit ref")
    print(f"PASS  {target}: {decision} / {code or '-'} / {clause or '-'}")


def main():
    before = audit_lines()
    for target, attributes, decision, code, clause in CASES:
        check(target, attributes, decision, code, clause)
    after = audit_lines()
    if before is not None and after - before != len(CASES):
        raise AssertionError(f"expected {len(CASES)} audit events, got {after - before}")
    print("voicegate non-ADK service checks: 3 passed")


if __name__ == "__main__":
    main()
