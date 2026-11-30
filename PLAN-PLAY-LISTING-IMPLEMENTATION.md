# Google Play listing implementation

[Listing requirements](PRD-PLAY-LISTING.md). PL-01 through PL-05 retain their original acceptance evidence. The active follow-up is PL-06.

| ID | PRD | Work and completion evidence | Status |
| --- | --- | --- | --- |
| PL-01 | Baseline | `play_listing.db`: v001 observed en-US listing, release 58 identity, 26 original assets with bytes/hashes, 104 report generations and raw rows. Integrity, foreign keys and all stored payload hashes verified. | completed |
| PL-02 | Research | Current primary Google guidance, actual Search queries, free-source research and claim review saved in database. Latest complete acquisition context is September 18–October 15; current CTR/benchmark/exposure exports remain uncollected. | completed |
| PL-03 | Candidate | v002: title 24 / short 74 / full 1,889 characters; one feature graphic and 15 genuine phone/tablet screenshots. All 16 upload images validated and visually inspected; editable SVG/font/captures and verified ZIP retained. Existing icon/video retained. | completed |
| PL-04 | Iteration | Live `sync --days 90` succeeded without remote commit; baseline identity preserved. 13 database tests plus 8 existing stats and 3 review tests pass. Unknown activation, incomplete windows and later exposures remain inconclusive. Matching an observed candidate preserves its revision and inherited icon. | completed |
| PL-05 | Skill | Installed `~/.codex/skills/play-store-assets`; skill validation and 6 media-validator regressions pass. Actual v002 manifest passes. Portable skill ZIP retained. | completed |
| PL-06 | Follow-up | Reconcile connected privacy/Data safety disclosures, then review publication scope. Record actual activation/exposure only after verified publication. Evaluate complete 28-day windows; do not attribute the whole refresh to a single element. | in progress |

Validation: 3 successful capture sequences on Pixel_10 (API 37), with phone
1080×1920/420 dpi, portrait tablet 1080×1920/280 dpi and landscape tablet
1920×1080/220 dpi; all English/LTR. An additional successful run asserts restored
settings/task content. Original emulator display/hint settings were restored,
the test app exposes neither HOME nor LAUNCHER, and task-owned emulators stopped.
Production app data, connected Samsung and existing reporting databases were
preserved. No RTL media or physical-tablet QA is claimed.

At the v002 preparation checkpoint, only the local candidate was verified. The privacy
policy/Data safety statements conflicted with the Firebase setup and required review;
exact runtime data payloads and the Console declaration form were not inspected.
No live listing changes, experiment or recurring schedule were committed. The
database retains detailed evidence/limitations and a verified recovery backup.
Review: `store-listing/private/review.html`; package:
`store-listing/comfer-listing-v002.zip`. Refresh/evaluate with
`venv/bin/python scripts/play_listing.py sync --days 90` and
`venv/bin/python scripts/play_listing.py compare --version 2 --days 28`.

## PL-06 follow-up

| Step | Requirement | Dependency and acceptance | Status |
| --- | --- | --- | --- |
| PL-06-REVIEW | PL-REQ-06-REVIEW | Compare version-matched SDK behavior, runtime data, retention/deletion policy and the actual Console Data safety form. Record unresolved disclosures under PL-RISK-DISCLOSURES. | in progress |
| PL-06-PUBLISH | PL-REQ-06-PUBLISH | After disclosure review and owner authorization, verify the published listing against the approved candidate and record observed exposure. The owner reported uploading assets; their identity and activation date still need reconciliation. | pending |
| PL-06-EVALUATE | PL-REQ-06-EVALUATE | After verified exposure, compare complete 28-day windows excluding the transition day. | pending |

The mobile v003 sample is under `store-listing/v003-phone-sample/`. Its preparation alone does not establish which assets users saw.
