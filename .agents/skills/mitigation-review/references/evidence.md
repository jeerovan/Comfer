# Evidence procedure

Use the repository's Python 3.12 interpreter and the installed `verification-gate` skill. Read its instructions before testing. Work under an ignored private directory for each attempt, stage and distinct payload. Keep raw secrets, personal data and sensitive captures out of reports. Keep redacted proof and earlier revisions for the next review.

## Independent inputs

Record each role's original findings in its own report. Preserve the original cases separately as `investigator.json`, `reviewer.json` and `tester.json` in the review directory. Each supplies its actual unique agent or session ID, the same stable attempt ID and one or more verification-gate v1 cases. For example, a blind review might submit the following case for an isolated fixture.

```json
{
  "agent": "replace-with-reviewer-session-id",
  "attempt": "example-upgrade",
  "cases": [{
    "id": "interrupt-reopen",
    "requirement": "Existing tasks survive an interrupted upgrade",
    "scope": ["app/src/main/java/com/jeerovan/comfer/tasks/TaskStorage.kt", "path/to/regression.kt"],
    "level": "journey",
    "environment": "isolated upgrade device",
    "entrypoint": "Home",
    "start": "Seeded older installation with known task IDs",
    "trigger": "Stop during export before replacement, then reopen twice through Home",
    "terminal": "Both opens return the original task IDs and contents exactly once",
    "requires_artifact": true
  }]
}
```

Use real paths, including transitive dependencies, flags, tests and helpers that could change the result. Give different outcomes and required devices different IDs. Identical cases may share an ID. Resolve conflicting definitions with the authors, keeping the original reports. Link their fingerprints in the existing plan or issue record before implementation. Never prune a case to obtain a pass.

For example, `R67-QUEUE-04` motivates separate cases for interrupted export, replacement, reopen, retry, reminder replay and lock waits under load. A reminder arriving says nothing about the separate dispatch limit in `R67-QUEUE-01`. These are test design examples. No production cause is established by this example.

## Run the checks

Freeze the first two submissions before editing. Use `--baseline` with those submissions to collect the pre-change cases. Retain baseline results separately. For the candidate keep the two originals, add the tester's challenges, and use `--collect`. Run from the repository root with the real attempt ID and private directory for that stage.

```sh
attempt=example-upgrade
dir="validation-artifacts/$attempt/candidate"
review=.agents/skills/mitigation-review/scripts/check_review.py
gate="$HOME/.agents/skills/verification-gate/scripts/verification_gate.py"
venv/bin/python "$review" "$dir" --attempt "$attempt" --collect
```

Save the successful JSON output as a **new** `spec.json` in that directory. Include additional required cases from earlier attempts and the project release plan. Compare against the original reports. Use a reviewed amendment with `plan --reason` if the spec changes. Keep the previous version. Collection alone has no approval value.

```sh
run_gate() {
  local operation="$1"
  shift
  venv/bin/python "$gate" "$operation" --repo "$PWD" --spec "$dir/spec.json" --state "$dir/state.json" "$@"
}
run_gate plan
run_gate begin --case "$case_id" --level "$level" --environment "$environment" --entrypoint "$entrypoint" --artifact "$apk"
# Exercise the trigger and save redacted proof. Use the run_id returned by begin.
run_gate finish --run "$run_id" --result "$result" --observation "$observed" --evidence "$proof"
venv/bin/python "$review" "$dir" --attempt "$attempt" --artifact "$apk"
```

Use real values per case. Repeat begin and finish for each observation. For Play delivery, use `--delivered "$apk"` instead of `--artifact "$apk"` on the review command. Require a delivery case for each required installation and pass its verified `--installed-sha256` to finish. Record the relationship between split APKs, the signed bundle and the installed app separately. Use a distinct review directory per different payload and reconcile all required devices before a release decision. For local source checks use `--local` in place of `--artifact "$apk"` and omit the artifact from begin when inapplicable. Local review never authorizes a release.

## Independent decision

- On `blocked`, retain the diagnostic and record the hold, missing cases and next action in the plan and issue history. There is no approval digest for this result. Resolve the blocker and rerun. Exit 1 with `audit_required` supplies a digest for the independent auditor to review. Both outcomes withhold approval.
- Only the auditor supplies `audit.json` with `agent` (actual auditor ID), `implementer` (actual author ID), `attempt`, `review_sha256`, `decision` (`hold` or `pass`), `open_high` (array of unresolved high-risk findings) and `reason` (reviewed evidence, counterexample and conclusion). Preserve previous decisions. Rerun the same command. Only exit 0 with `status` equal to `reviewed` passes this step.
- The checker compares all submitted cases, calls the live evidence gate and binds the decision to the submissions, spec, run state and requested artifact. It checks distinct identifiers. It cannot authenticate authors, know which callers were omitted, validate the meaning of observations or enforce Play Console permissions. The independent audit must check those claims and compare original submissions with the saved records. Changes require rechecking and a fresh decision.
