"""Compare independently declared cases with live verification-gate evidence."""

import argparse
import hashlib
import json
from pathlib import Path
import subprocess
import sys

GATE = Path.home() / ".agents/skills/verification-gate/scripts/verification_gate.py"
ROLES = ("investigator", "reviewer", "tester")


def read(path):
    return json.loads(path.read_text(encoding="utf-8"))


def require(ok, message):
    if not ok:
        raise ValueError(message)


def distinct_agents(*names):
    require(all(isinstance(n, str) and n.strip() for n in names), "Missing agent identity")
    require(len({n.strip().casefold() for n in names}) == len(names), "Review roles must be independent")


def check(args):
    require(args.attempt.strip(), "Missing attempt ID")
    roles = ROLES[:2] if args.baseline else ROLES
    records = [read(args.directory / f"{role}.json") for role in roles]
    authors = [record["agent"] for record in records]
    distinct_agents(*authors)
    required = {}
    for role, record in zip(roles, records):
        require(record["attempt"] == args.attempt, f"Wrong attempt for {role}")
        require(isinstance(record["cases"], list) and record["cases"], f"No cases from {role}")
        for case in record["cases"]:
            key = case["id"]
            require(key not in required or required[key] == case, f"Conflicting case: {key}")
            required[key] = case
    if args.baseline or args.collect:
        return dict(version=1, cases=list(required.values()))

    spec_path = args.directory / "spec.json"
    spec = read(spec_path)
    actual = {case["id"]: case for case in spec["cases"]}
    missing = [key for key in required if key not in actual]
    require(not missing, f"Missing cases: {', '.join(missing)}")
    changed = [key for key, case in required.items() if actual[key] != case]
    require(not changed, f"Changed cases: {', '.join(changed)}")

    state_path = args.directory / "state.json"
    state = read(state_path)
    require(GATE.is_file(), "The verification-gate skill is unavailable")
    check_run = subprocess.run(
        [sys.executable, GATE, "check", "--repo", args.repo, "--spec", spec_path, "--state", state_path],
        text=True, capture_output=True,
    )
    result = json.loads(check_run.stdout or check_run.stderr)
    if check_run.returncode or not result.get("declared_evidence_gate_passed"):
        failures = {row["id"]: row["issues"] for row in result.get("cases", []) if row["issues"]}
        raise ValueError(result.get("error") or f"Verification failed: {failures}")
    require(spec == read(spec_path) and state == read(state_path), "Evidence changed during review")

    latest = {run["case"]: run for run in state["runs"]}
    candidate = None
    payload = args.artifact or args.delivered
    stage = "delivery" if args.delivered else "candidate" if args.artifact else "local"
    if payload:
        if args.delivered:
            require(any(case["level"] == "delivery" for case in required.values()),
                    "Missing required delivery case for this payload")
        require(payload.is_file() and payload.stat().st_size, "Missing or empty candidate")
        with payload.open("rb") as handle:
            candidate = hashlib.file_digest(handle, "sha256").hexdigest()
        journeys = {key for key, case in actual.items() if case["level"] in ("journey", "delivery")}
        require(journeys.intersection(required), "Missing required journey or delivery for this candidate")
        for key in journeys:
            artifact = latest[key].get("artifact") or {}
            require(artifact.get("sha256") == candidate, f"Wrong or missing candidate for {key}")

    # Approval applies to these submissions, tests, run history and artifact only.
    data = json.dumps([records, spec, state, stage, candidate], sort_keys=True).encode()
    digest = hashlib.sha256(data).hexdigest()
    proof = {"review_sha256": digest, "candidate_sha256": candidate, "attempt": args.attempt, "stage": stage}
    audit_path = args.directory / "audit.json"
    audit = read(audit_path) if audit_path.exists() else {}
    if audit.get("review_sha256") != digest:
        return dict(proof, status="audit_required")
    require(audit["attempt"] == args.attempt, "Audit is for another attempt")
    distinct_agents(*authors, audit["agent"], audit["implementer"])
    require(audit["open_high"] == [], "Unresolved high-risk findings")
    require(audit["decision"] == "pass" and audit["reason"].strip(), "Auditor did not approve")
    return dict(proof, status="reviewed")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    parser.add_argument("--repo", type=Path, default=Path.cwd())
    parser.add_argument("--attempt", required=True)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--baseline", action="store_true", help="Collect both pre-change submissions")
    mode.add_argument("--collect", action="store_true", help="Collect all required cases for planning")
    mode.add_argument("--local", action="store_true", help="Check local evidence only")
    mode.add_argument("--artifact", type=Path, help="Check a candidate payload")
    mode.add_argument("--delivered", type=Path, help="Require installed delivery evidence")
    try:
        result = check(parser.parse_args())
        print(json.dumps(result, indent=2))
        return 1 if result.get("status") == "audit_required" else 0
    except (OSError, ValueError, TypeError, KeyError, AttributeError) as exc:
        print(json.dumps({"status": "blocked", "reason": str(exc)}))
        return 1


if __name__ == "__main__":
    sys.exit(main())
