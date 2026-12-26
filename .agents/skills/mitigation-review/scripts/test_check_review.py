"""Exercise the public review command with a real verification-gate run."""

import hashlib
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

CHECK = Path(__file__).with_name("check_review.py")
GATE = Path.home() / ".agents/skills/verification-gate/scripts/verification_gate.py"


class MitigationReviewTest(unittest.TestCase):
    def put(self, name, data):
        (self.folder / name).write_text(json.dumps(data), encoding="utf-8")

    def gate(self, command, *args):
        result = subprocess.run(
            [sys.executable, GATE, command, "--repo", self.folder,
             "--spec", self.folder / "spec.json", "--state", self.folder / "state.json", *args],
            text=True, capture_output=True,
        )
        self.assertEqual(0, result.returncode, result.stderr + result.stdout)
        return json.loads(result.stdout)

    def review(self, *args):
        return subprocess.run(
            [sys.executable, CHECK, self.folder, "--repo", self.folder, "--attempt", "demo",
             *args], text=True, capture_output=True,
        )

    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.folder = Path(temp.name)
        (self.folder / "source.kt").write_text("baseline")
        self.proof = self.folder / "proof.txt"
        self.proof.write_text("observed")
        self.candidate = self.folder / "candidate.apk"
        self.candidate.write_bytes(b"fixture")
        self.cases = []
        for role, name in zip(("investigator", "reviewer", "tester"), ("normal", "interrupt", "replay")):
            case = dict(id=name, requirement="preserve data", level="journey", scope=["source.kt"],
                        environment="test", entrypoint="Home", start="legacy database",
                        trigger=name, terminal="data preserved after " + name, requires_artifact=True)
            self.cases.append(case)
            self.put(role + ".json", dict(agent=role, attempt="demo", cases=[case]))

    def observe(self, cases):
        self.put("spec.json", dict(version=1, cases=cases))
        self.gate("plan")
        for case in cases:
            run = self.gate("begin", "--case", case["id"], "--level", case["level"],
                            "--environment", "test", "--entrypoint", "Home", "--artifact", self.candidate)
            self.gate("finish", "--run", run["run_id"], "--result", "passed",
                      "--observation", case["terminal"], "--evidence", self.proof)
        self.assertTrue(self.gate("check")["declared_evidence_gate_passed"])

    def test_missing_independent_case_blocks_even_with_green_evidence(self):
        self.observe([self.cases[0], self.cases[2]])
        result = self.review("--local")
        self.assertNotEqual(0, result.returncode)
        self.assertIn("interrupt", result.stdout)

    def test_changing_the_required_trigger_or_boundary_is_not_coverage(self):
        weaker = dict(self.cases[1], trigger="clean shutdown", level="component")
        self.observe([self.cases[0], weaker, self.cases[2]])
        result = self.review("--local")
        self.assertNotEqual(0, result.returncode)
        self.assertIn("interrupt", result.stdout)

    def test_a_later_change_invalidates_real_evidence(self):
        self.observe(self.cases)
        self.proof.write_text("replaced after observation")
        result = self.review("--local")
        self.assertNotEqual(0, result.returncode)
        self.assertIn("evidence_stale", result.stdout)

    def test_a_different_build_cannot_borrow_passed_cases(self):
        self.observe(self.cases)
        other = self.folder / "other.apk"
        other.write_bytes(b"another candidate")
        result = self.review("--artifact", other)
        self.assertNotEqual(0, result.returncode)
        self.assertIn("candidate", result.stdout)

    def test_signoff_is_independent_and_bound_to_the_reviewed_scope(self):
        result = self.review("--collect")
        self.assertEqual(0, result.returncode, result.stdout)
        self.assertEqual(self.cases, json.loads(result.stdout)["cases"])
        self.observe(self.cases)
        result = self.review("--artifact", self.candidate)
        self.assertNotEqual(0, result.returncode)
        digest = json.loads(result.stdout)["review_sha256"]
        audit = dict(agent="auditor", implementer="author", attempt="demo", decision="pass",
                     open_high=[], review_sha256=digest, reason="Verified original failure and rerun")
        self.put("audit.json", audit)
        result = self.review("--artifact", self.candidate)
        self.assertEqual(0, result.returncode, result.stdout)
        self.assertEqual("reviewed", json.loads(result.stdout)["status"])
        self.assertNotEqual(0, self.review("--local").returncode)

    def test_self_review_and_unresolved_high_risk_cannot_be_approved(self):
        self.observe(self.cases)
        digest = json.loads(self.review("--local").stdout)["review_sha256"]
        audit = dict(agent="auditor", implementer="author", attempt="demo", decision="pass",
                     open_high=[], review_sha256=digest, reason="Review completed")
        for change in [dict(agent="author"), dict(agent="tester"), dict(implementer="reviewer"),
                       dict(open_high=["data loss on replay"]), dict(decision="hold")]:
            with self.subTest(change=change):
                self.put("audit.json", {**audit, **change})
                self.assertNotEqual(0, self.review("--local").returncode)

    def test_supplemental_device_cannot_pass_on_a_different_build(self):
        extra = dict(self.cases[0], id="second-device")
        self.observe([*self.cases, extra])
        other = self.folder / "earlier.apk"
        other.write_bytes(b"previous candidate")
        run = self.gate("begin", "--case", extra["id"], "--level", "journey", "--environment", "test",
                        "--entrypoint", "Home", "--artifact", other)
        self.gate("finish", "--run", run["run_id"], "--result", "passed",
                  "--observation", extra["terminal"], "--evidence", self.proof)
        result = self.review("--artifact", self.candidate)
        self.assertEqual("blocked", json.loads(result.stdout)["status"])
        self.assertIn(extra["id"], result.stdout)

    def test_a_later_blocked_run_overrides_a_pass_and_its_approval(self):
        self.observe(self.cases)
        digest = json.loads(self.review("--local").stdout)["review_sha256"]
        self.put("audit.json", dict(agent="auditor", implementer="author", attempt="demo",
                                    decision="pass", open_high=[], review_sha256=digest,
                                    reason="Inspected each original observation"))
        self.assertEqual(0, self.review("--local").returncode)
        run = self.gate("begin", "--case", "interrupt", "--level", "journey", "--environment", "test",
                        "--entrypoint", "Home", "--artifact", self.candidate)
        self.gate("finish", "--run", run["run_id"], "--result", "blocked",
                  "--observation", "Phone unavailable")
        result = self.review("--local")
        self.assertNotEqual(0, result.returncode)
        self.assertIn("latest_run_blocked", result.stdout)
        self.observe(self.cases)
        result = self.review("--local")
        self.assertNotEqual(0, result.returncode)
        self.assertEqual("audit_required", json.loads(result.stdout)["status"])

    def test_role_submissions_cannot_be_empty_reused_or_mixed_across_attempts(self):
        for change in [dict(agent=" Reviewer "), dict(agent=" "), dict(attempt="old"), dict(cases=[]),
                       dict(cases=[dict(self.cases[1], terminal="ignore discarded data")])]:
            with self.subTest(change=change):
                self.put("tester.json", dict({"agent": "tester", "attempt": "demo",
                                             "cases": [self.cases[2]]}, **change))
                result = self.review("--collect")
                self.assertNotEqual(0, result.returncode)
                self.assertEqual("blocked", json.loads(result.stdout)["status"])

    def test_play_delivery_needs_a_delivery_case_and_the_installed_artifact(self):
        self.observe(self.cases)
        result = self.review("--delivered", self.candidate)
        self.assertEqual("blocked", json.loads(result.stdout)["status"])
        self.assertIn("delivery", result.stdout)
        delivery = dict(self.cases[1], level="delivery")
        self.put("reviewer.json", dict(agent="reviewer", attempt="demo", cases=[delivery]))
        self.put("spec.json", dict(version=1, cases=[self.cases[0], delivery, self.cases[2]]))
        self.gate("plan", "--reason", "Require proof from the installed payload")
        expected = hashlib.sha256(self.candidate.read_bytes()).hexdigest()
        for installed in ["0" * 64, expected]:
            run = self.gate("begin", "--case", delivery["id"], "--level", "delivery",
                            "--environment", "test", "--entrypoint", "Home", "--artifact", self.candidate)
            self.gate("finish", "--run", run["run_id"], "--result", "passed",
                      "--observation", delivery["terminal"], "--evidence", self.proof,
                      "--installed-sha256", installed)
            result = self.review("--delivered", self.candidate)
            if installed != expected:
                self.assertIn("installed_artifact_unverified", result.stdout)
        receipt = json.loads(result.stdout)
        self.assertEqual("audit_required", receipt["status"])
        other = json.loads(self.review("--artifact", self.candidate).stdout)
        self.assertNotEqual(receipt["review_sha256"], other["review_sha256"])

    def test_baseline_collection_is_available_before_testing_but_cannot_approve(self):
        (self.folder / "tester.json").unlink()
        result = self.review("--baseline")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(dict(version=1, cases=self.cases[:2]), json.loads(result.stdout))
        self.assertNotEqual(0, self.review("--collect").returncode)
        self.assertNotEqual(0, self.review("--local").returncode)
