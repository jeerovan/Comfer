---
name: mitigation-review
description: Independently challenge Comfer crash, ANR, data loss and regression mitigations before coding, after implementation and before recommending a release that carries them. Use on new attempts, recurrences, resumed work and earlier fixes awaiting release. Skip telemetry counts, ordinary questions and unrelated features.
---

# Mitigation review

Protect against a test plan that repeats the implementer's assumptions. Require separate people or fresh agents for investigation, blind review, implementation, adversarial testing and final audit. **If assigned one role, perform only that role.** Never delegate recursively or fill in another role's decision.

## Set the boundary

1. Identify the exact worktree, affected versions, event IDs, existing attempt ID, visible failure, safety invariant and decision requested. Use the active Markdown plan and linked history in `play_reporting.db`. Read source and tests for both the affected version and current candidate. Keep observations, hypotheses and unknowns separate.
2. The coordinator may implement. Start a fresh investigator and blind reviewer independently, in parallel when possible. Use `fork_turns="none"` for each independent role. Give both the same redacted original evidence, acceptance constraints, historical attempts, pre-change source and applicable project instructions. Withhold the proposed fix, current diff, the other analysis and leading questions. If work already exists, isolate its base revision first. Record any unavoidable exposure and obtain a fresh review before approval.
3. Keep each original submission, its author/session ID, source revision and evidence links. Follow [the evidence procedure](references/evidence.md). Use separate runs for baseline, candidate and delivered builds. If an independent role is unavailable, record the gap and continue authorized investigation or reproduction. Do not certify the missing step.

## Before changing product code

- **Investigator** traces the real entry points, indirect callers, stored state, guards, scheduling, contention and completion. Identify the first failing boundary, contradicting evidence and the smallest falsifiable explanation. Include previous fixes and how to distinguish recurrence from a similar stack.
- **Blind reviewer** independently works out how this could fail. Trace at least one alternate caller or state transition. Describe a counterexample where the expected happy path passes while a user still suffers the failure. Propose the test that would expose it.
- **Coordinator** compares the two original reports after both arrive. Map each credible failure to a stable case ID, trigger, observable terminal condition, severity, required environment and source/test dependencies. Keep their union, preserve disputes and carry forward earlier failures and pending device checks. Require a specific rationale and independent agreement for inapplicable cases. Resolve safety-critical design disputes before editing.
- For every material side effect consider interruption immediately before and after it, competing work, repeated triggers, partial progress, retries and recovery. Include relevant cold/warm starts, supported upgrades that skip releases, stale or invalid input, permissions, resource limits and fallback paths. Separate data correctness from responsiveness and timing. State what would disprove the hypothesis and set thresholds before observing results.
- Reproduce the failure on the affected baseline when feasible. Preserve the failing assertion or trace and a control. If unreachable, document why, use a representative fault injection, and limit the claim to the boundary exercised. Keep a high-impact untested path open.

## Implement and challenge

1. **Implementer** makes the smallest safe change. Add a lasting regression for each escaped gap, run it against the baseline and the change, and exercise the real trigger and adjacent unaffected paths. Preserve errors, data and existing limits. Record rollback or recovery for persistent changes.
2. **Adversarial tester** starts fresh with the original symptom, source, diff and candidate identity. First derive a way to break the change independently. Then compare against both earlier submissions, add missing cases and actually exercise the highest-risk challenges within authorization. Check that a fixture cannot skip the transition under test. A failure returns to the implementer. Preserve it and rerun the affected cases after changes.
3. Run the checker in [the evidence procedure](references/evidence.md). Missing, weakened, stale, failed, pending or blocked required checks hold that decision. A green declared test suite alone cannot authorize handoff.

## Audit the requested decision

A fresh **auditor** reviews the actual diff, prior incidents, original submissions, full claimed scope and raw results. Independently look for a missed path in callers, state transitions, dependencies and upgrade cases. Inspect what the tests assert and confirm the result on the intended artifact. Trace each open finding to a tested case or retain it explicitly. Return new gaps to the appropriate role. Re-run the live checker after the auditor's decision and immediately before recommending release.

Hold a recommendation for missing independence, evidence or coverage, unresolved serious risks such as data loss, duplicate side effects, crash, stall or missed deadlines, and any unsatisfied project release checks. Record lesser residual risks, owner, monitoring signal and follow-up. Distinguish local behavior, candidate packaging, Play delivery and production effectiveness. Only recommend the stage actually supported. Keep the owner's release decision separate.

Update the same plan and append issue history using `scripts/issue_history.py` and `scripts/README-play-reporting.md`. Link the stable cases, roles, attempts, dependencies, build identities, review digest, objections, receipts, decision and remaining risks. On resumption recheck these records against current inputs. A new escape reopens the relevant attempt and becomes a permanent regression for future candidates.
